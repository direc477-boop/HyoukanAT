#!/usr/bin/env python3
"""Convert cszn/KAIR ffdnet_color.pth to:
1. Dynamic-shape ONNX FP16 (`ffdnet_fp16.onnx`) with FP32 I/O (`input` NCHW [1, 3, H, W])
   matching `FfdnetDenoiserEngine.kt`.
2. Generic static-shape LiteRT FP16 (`ffdnet_512_fp16.tflite`, NHWC [1, 512, 512, 3],
   FP32 I/O, pure TFLite builtin ops: SPACE_TO_DEPTH, CONCATENATION, CONV_2D, DEPTH_TO_SPACE)
   for universal Qualcomm/MediaTek NPU -> GPU -> CPU execution via `LiteRtVisionRunner`.

Both outputs bake `sigma = 25 / 255` and are numerically verified against PyTorch FP32.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path

os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
os.environ.setdefault("TF_ENABLE_ONEDNN_OPTS", "0")

import numpy as np
import onnx
import onnxruntime as ort
import torch
import torch.nn as nn
from onnxconverter_common import float16


SIGMA = 25.0 / 255.0


class FFDNetColor(nn.Module):
    def __init__(self, in_nc: int = 3, out_nc: int = 3, nc: int = 96, nb: int = 12) -> None:
        super().__init__()
        self.m_down = nn.PixelUnshuffle(2)
        layers: list[nn.Module] = [nn.Conv2d(in_nc * 4 + 1, nc, 3, 1, 1), nn.ReLU(inplace=True)]
        for _ in range(nb - 2):
            layers.extend([nn.Conv2d(nc, nc, 3, 1, 1), nn.ReLU(inplace=True)])
        layers.append(nn.Conv2d(nc, out_nc * 4, 3, 1, 1))
        self.model = nn.Sequential(*layers)
        self.m_up = nn.PixelShuffle(2)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x_down = self.m_down(x)
        # Build sigma plane from x_down's spatial dims so dynamic H, W exports cleanly to ONNX.
        sigma_map = torch.zeros_like(x_down[:, :1, :, :]) + SIGMA
        out = self.model(torch.cat([x_down, sigma_map], dim=1))
        return self.m_up(out)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(1024 * 1024):
            h.update(chunk)
    return h.hexdigest()


def export_onnx_fp16(model: FFDNetColor, out_path: Path, sample_nchw: np.ndarray, pt_ref: np.ndarray) -> dict:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_fp32 = out_path.with_suffix(".tmp_fp32.onnx")
    dummy = torch.from_numpy(sample_nchw)

    torch.onnx.export(
        model,
        (dummy,),
        str(tmp_fp32),
        input_names=["input"],
        output_names=["output"],
        dynamic_axes={"input": {2: "height", 3: "width"}, "output": {2: "height", 3: "width"}},
        opset_version=17,
        do_constant_folding=True,
        dynamo=False,
    )

    m_fp32 = onnx.load(str(tmp_fp32))
    onnx.checker.check_model(m_fp32)
    m_fp16 = float16.convert_float_to_float16(m_fp32, keep_io_types=True)
    onnx.save(m_fp16, str(out_path))
    tmp_fp32.unlink(missing_ok=True)

    onnx.checker.check_model(str(out_path))
    sess = ort.InferenceSession(str(out_path), providers=["CPUExecutionProvider"])
    onnx_out = sess.run(None, {"input": sample_nchw})[0]

    # Also test a different dynamic shape to prove dynamic H/W works
    dyn_test = np.zeros((1, 3, 64, 96), dtype=np.float32)
    dyn_out = sess.run(None, {"input": dyn_test})[0]
    assert dyn_out.shape == (1, 3, 64, 96), f"Unexpected dynamic output shape: {dyn_out.shape}"

    diff = np.abs(onnx_out - pt_ref)
    return {
        "file": str(out_path),
        "size_bytes": out_path.stat().st_size,
        "sha256": sha256_file(out_path),
        "input": {"name": sess.get_inputs()[0].name, "shape": sess.get_inputs()[0].shape, "dtype": sess.get_inputs()[0].type},
        "output": {"name": sess.get_outputs()[0].name, "shape": sess.get_outputs()[0].shape, "dtype": sess.get_outputs()[0].type},
        "mae_vs_pytorch_fp32": round(float(diff.mean()), 6),
        "max_abs_diff_vs_pytorch_fp32": round(float(diff.max()), 6),
    }


def export_litert_fp16(
    state_dict: dict[str, torch.Tensor],
    out_path: Path,
    tile_size: int,
    sample_nchw: np.ndarray,
    pt_ref: np.ndarray,
) -> dict:
    import tensorflow as tf

    # Permutation from PyTorch PixelUnshuffle(2) (channel-major: c*4 + r*2 + s)
    # to TF space_to_depth(2) (block-major: (r*2 + s)*3 + c).
    # For each TF space_to_depth index k = (r*2 + s)*3 + c, the corresponding
    # PyTorch PixelUnshuffle index is c*4 + r*2 + s.
    s2d_to_pt = [c * 4 + r * 2 + s for r in range(2) for s in range(2) for c in range(3)]
    assert len(s2d_to_pt) == 12

    conv_indices = [0, 2, 4, 6, 8, 10, 12, 14, 16, 18, 20, 22]

    # Build pure tf.Module with TFLite builtin ops (SPACE_TO_DEPTH, CONCAT, CONV_2D, DEPTH_TO_SPACE)
    weights_tf: list[tuple[tf.Tensor, tf.Tensor, bool]] = []
    for idx in conv_indices:
        w = state_dict[f"model.{idx}.weight"].detach().cpu().numpy()  # OIHW
        b = state_dict[f"model.{idx}.bias"].detach().cpu().numpy()    # O
        if idx == 0:
            # Reorder first 12 input channels from PixelUnshuffle order to space_to_depth order; keep sigma channel 12
            perm_in = s2d_to_pt + [12]
            w = w[:, perm_in, :, :]
        if idx == 22:
            # Reorder 12 output channels from PixelShuffle order to depth_to_space order
            w = w[s2d_to_pt, :, :, :]
            b = b[s2d_to_pt]

        # PyTorch OIHW -> TF HWIO
        w_hwio = np.transpose(w, (2, 3, 1, 0)).copy()
        weights_tf.append((
            tf.constant(w_hwio, dtype=tf.float32),
            tf.constant(b, dtype=tf.float32),
            idx != 22,
        ))

    sigma_const = tf.constant(
        np.full((1, tile_size // 2, tile_size // 2, 1), SIGMA, dtype=np.float32),
        dtype=tf.float32,
    )

    class FFDNetTF(tf.Module):
        @tf.function(input_signature=[tf.TensorSpec(shape=[1, tile_size, tile_size, 3], dtype=tf.float32, name="input")])
        def __call__(self, image):
            x = tf.nn.space_to_depth(image, block_size=2)
            x = tf.concat([x, sigma_const], axis=-1)
            for w_t, b_t, use_relu in weights_tf:
                x = tf.nn.conv2d(x, w_t, strides=1, padding="SAME")
                x = tf.nn.bias_add(x, b_t)
                if use_relu:
                    x = tf.nn.relu(x)
            return {"output": tf.nn.depth_to_space(x, block_size=2)}

    tf_module = FFDNetTF()
    concrete = tf_module.__call__.get_concrete_function()
    converter = tf.lite.TFLiteConverter.from_concrete_functions([concrete], tf_module)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    converter.target_spec.supported_types = [tf.float16]
    converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS]
    tflite_bytes = converter.convert()

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(tflite_bytes)

    # Verify zero Flex ops and numerical parity vs PyTorch FP32
    interp = tf.lite.Interpreter(model_path=str(out_path))
    interp.allocate_tensors()
    ops = sorted({op["op_name"] for op in interp._get_ops_details()})
    flex_ops = [op for op in ops if op.startswith("Flex")]
    if flex_ops:
        raise RuntimeError(f"Prohibited Flex ops in {out_path.name}: {flex_ops}")

    in_det = interp.get_input_details()[0]
    out_det = interp.get_output_details()[0]
    sample_nhwc = np.transpose(sample_nchw, (0, 2, 3, 1)).copy()
    interp.set_tensor(in_det["index"], sample_nhwc)
    interp.invoke()
    tflite_out_nhwc = interp.get_tensor(out_det["index"])
    tflite_out_nchw = np.transpose(tflite_out_nhwc, (0, 3, 1, 2))

    diff = np.abs(tflite_out_nchw - pt_ref)
    return {
        "file": str(out_path),
        "size_bytes": out_path.stat().st_size,
        "sha256": sha256_file(out_path),
        "input": {"name": in_det["name"], "shape": [int(v) for v in in_det["shape"]], "dtype": str(in_det["dtype"])},
        "output": {"name": out_det["name"], "shape": [int(v) for v in out_det["shape"]], "dtype": str(out_det["dtype"])},
        "ops": ops,
        "mae_vs_pytorch_fp32": round(float(diff.mean()), 6),
        "max_abs_diff_vs_pytorch_fp32": round(float(diff.max()), 6),
    }


def build_representative_dataset(tile_size: int, count: int = 32):
    """Deterministic manga/comic calibration tiles (pure white, black ink, screentones,
    gradients, and color patches) so W8A8 quantization stays reproducible on any machine."""
    rng = np.random.default_rng(seed=4242)
    yy, xx = np.mgrid[0:tile_size, 0:tile_size].astype(np.float32)
    for i in range(count):
        if i == 0:
            # Pure white paper + black ink lines (anchors white/black quantization endpoints)
            img = np.ones((tile_size, tile_size, 3), dtype=np.float32)
            img[::16, :, :] = 0.0
            img[:, ::24, :] = 0.0
        elif i == 1:
            # Pure black + white text strokes
            img = np.zeros((tile_size, tile_size, 3), dtype=np.float32)
            img[tile_size // 4 : tile_size // 2, ::8, :] = 1.0
        elif i < 12:
            # Manga screentone halftone dot patterns over gray/white
            freq = 0.4 + 0.15 * i
            tone = 0.5 + 0.5 * np.sin(xx * freq) * np.sin(yy * freq)
            gray = np.clip(tone * 0.8 + 0.2 * rng.uniform(0.0, 1.0), 0.0, 1.0)
            img = np.stack([gray, gray, gray], axis=-1).astype(np.float32)
        elif i < 22:
            # Smooth gradients + sharp edges (color & grayscale)
            gx = xx / max(1, tile_size - 1)
            gy = yy / max(1, tile_size - 1)
            c0 = np.clip(gx * rng.uniform(0.6, 1.0) + rng.uniform(0.0, 0.2), 0.0, 1.0)
            c1 = np.clip(gy * rng.uniform(0.6, 1.0) + rng.uniform(0.0, 0.2), 0.0, 1.0)
            c2 = np.clip((1.0 - gx) * rng.uniform(0.6, 1.0), 0.0, 1.0)
            img = np.stack([c0, c1, c2], axis=-1).astype(np.float32)
        else:
            # Random noisy patches spanning full [0, 1] dynamic range
            img = rng.uniform(0.0, 1.0, size=(tile_size, tile_size, 3)).astype(np.float32)
        yield [img[np.newaxis, ...]]


def export_litert_w8a8(
    state_dict: dict[str, torch.Tensor],
    out_path: Path,
    tile_size: int,
    sample_nchw: np.ndarray,
    pt_ref: np.ndarray,
) -> dict:
    import tensorflow as tf

    s2d_to_pt = [c * 4 + r * 2 + s for r in range(2) for s in range(2) for c in range(3)]
    conv_indices = [0, 2, 4, 6, 8, 10, 12, 14, 16, 18, 20, 22]

    weights_tf: list[tuple[tf.Tensor, tf.Tensor, bool]] = []
    for idx in conv_indices:
        w = state_dict[f"model.{idx}.weight"].detach().cpu().numpy()
        b = state_dict[f"model.{idx}.bias"].detach().cpu().numpy()
        if idx == 0:
            perm_in = s2d_to_pt + [12]
            w = w[:, perm_in, :, :]
        if idx == 22:
            w = w[s2d_to_pt, :, :, :]
            b = b[s2d_to_pt]
        w_hwio = np.transpose(w, (2, 3, 1, 0)).copy()
        weights_tf.append((
            tf.constant(w_hwio, dtype=tf.float32),
            tf.constant(b, dtype=tf.float32),
            idx != 22,
        ))

    sigma_const = tf.constant(
        np.full((1, tile_size // 2, tile_size // 2, 1), SIGMA, dtype=np.float32),
        dtype=tf.float32,
    )

    class FFDNetTF(tf.Module):
        @tf.function(input_signature=[tf.TensorSpec(shape=[1, tile_size, tile_size, 3], dtype=tf.float32, name="input")])
        def __call__(self, image):
            x = tf.nn.space_to_depth(image, block_size=2)
            x = tf.concat([x, sigma_const], axis=-1)
            for w_t, b_t, use_relu in weights_tf:
                x = tf.nn.conv2d(x, w_t, strides=1, padding="SAME")
                x = tf.nn.bias_add(x, b_t)
                if use_relu:
                    x = tf.nn.relu(x)
            return {"output": tf.clip_by_value(tf.nn.depth_to_space(x, block_size=2), 0.0, 1.0)}

    tf_module = FFDNetTF()
    concrete = tf_module.__call__.get_concrete_function()
    converter = tf.lite.TFLiteConverter.from_concrete_functions([concrete], tf_module)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    converter.representative_dataset = lambda: build_representative_dataset(tile_size, count=32)
    converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS_INT8]
    converter.inference_input_type = tf.uint8
    converter.inference_output_type = tf.uint8
    tflite_bytes = converter.convert()

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(tflite_bytes)

    interp = tf.lite.Interpreter(model_path=str(out_path))
    interp.allocate_tensors()
    ops = sorted({op["op_name"] for op in interp._get_ops_details()})
    flex_ops = [op for op in ops if op.startswith("Flex")]
    if flex_ops:
        raise RuntimeError(f"Prohibited Flex ops in {out_path.name}: {flex_ops}")

    in_det = interp.get_input_details()[0]
    out_det = interp.get_output_details()[0]
    sample_nhwc = np.transpose(sample_nchw, (0, 2, 3, 1)).copy()
    sample_u8 = np.clip(np.round(sample_nhwc * 255.0), 0, 255).astype(np.uint8)
    interp.set_tensor(in_det["index"], sample_u8)
    interp.invoke()
    out_u8 = interp.get_tensor(out_det["index"]).astype(np.float32) / 255.0
    out_nchw = np.transpose(out_u8, (0, 3, 1, 2))
    diff = np.abs(out_nchw - pt_ref)
    mse = float(np.mean(diff ** 2))
    psnr = float(10.0 * np.log10(1.0 / max(mse, 1e-12)))
    return {
        "file": str(out_path),
        "size_bytes": out_path.stat().st_size,
        "sha256": sha256_file(out_path),
        "input": {"name": in_det["name"], "shape": [int(v) for v in in_det["shape"]], "dtype": str(in_det["dtype"])},
        "output": {"name": out_det["name"], "shape": [int(v) for v in out_det["shape"]], "dtype": str(out_det["dtype"])},
        "ops": ops,
        "mae_vs_pytorch_fp32": round(float(diff.mean()), 6),
        "psnr_db_vs_pytorch_fp32": round(psnr, 2),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True, help="Path to ffdnet_color.pth")
    parser.add_argument("--output", type=Path, default=None, help="Single output path (.onnx or .tflite) for fetch_models.py")
    parser.add_argument("--onnx-out", type=Path, default=None, help="Output path for ffdnet_fp16.onnx")
    parser.add_argument("--tflite-out", type=Path, default=None, help="Output path for ffdnet_512_fp16.tflite")
    parser.add_argument("--w8a8-out", type=Path, default=None, help="Output path for ffdnet_512_w8a8.tflite")
    parser.add_argument("--tile-size", type=int, default=512, help="Static tile size for LiteRT model (default: 512)")
    args = parser.parse_args()

    onnx_out = args.onnx_out
    tflite_out = args.tflite_out
    w8a8_out = args.w8a8_out
    if args.output is not None:
        name_lower = args.output.name.lower()
        if name_lower.endswith("_w8a8.tflite"):
            w8a8_out = args.output
        elif args.output.suffix.lower() == ".tflite":
            tflite_out = args.output
        else:
            onnx_out = args.output
    if onnx_out is None and tflite_out is None and w8a8_out is None:
        parser.error("Specify --output or at least one of --onnx-out / --tflite-out / --w8a8-out")

    sd = torch.load(str(args.source), map_location="cpu", weights_only=False)
    model = FFDNetColor().eval()
    model.load_state_dict(sd, strict=True)

    rng = np.random.default_rng(seed=2026)
    sample_nchw = rng.uniform(0.0, 1.0, size=(1, 3, args.tile_size, args.tile_size)).astype(np.float32)
    with torch.no_grad():
        pt_ref = model(torch.from_numpy(sample_nchw)).numpy()

    report: dict[str, dict] = {}
    if onnx_out is not None:
        report["onnx_fp16"] = export_onnx_fp16(model, onnx_out, sample_nchw, pt_ref)
    if tflite_out is not None:
        report["litert_fp16"] = export_litert_fp16(sd, tflite_out, args.tile_size, sample_nchw, pt_ref)
    if w8a8_out is not None:
        report["litert_w8a8"] = export_litert_w8a8(sd, w8a8_out, args.tile_size, sample_nchw, pt_ref)
    print(json.dumps(report, indent=2), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
