#!/usr/bin/env python3
"""Convert compact ONNX super-resolution upscalers (SRVGGNetCompact & SPAN)
to generic static-tile LiteRT W8A8 (`UINT8` I/O, NHWC [1, 128, 128, 3] -> [1, 128*S, 128*S, 3])
using pure TFLite INT8 builtin ops for universal Qualcomm/MediaTek NPU JIT compilation.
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
from onnx import numpy_helper
import onnxruntime as ort
import tensorflow as tf


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(1024 * 1024):
            h.update(chunk)
    return h.hexdigest()


def build_representative_dataset(tile_size: int, count: int = 64, calib_dir: Path | None = None):
    rng = np.random.default_rng(seed=202604)
    samples: list[np.ndarray] = []

    # 1. Explicit anchor tiles: pure white, pure black, mid-gray, high-contrast lineart
    samples.append(np.ones((tile_size, tile_size, 3), dtype=np.float32))
    samples.append(np.zeros((tile_size, tile_size, 3), dtype=np.float32))
    samples.append(np.full((tile_size, tile_size, 3), 0.5, dtype=np.float32))
    grid = np.ones((tile_size, tile_size, 3), dtype=np.float32)
    grid[::10, :, :] = 0.0
    grid[:, ::14, :] = 0.0
    samples.append(grid)

    # 2. Real manga/anime patches when a calibration directory is available
    if calib_dir is not None and calib_dir.is_dir():
        try:
            from PIL import Image
            img_files = sorted(
                [p for p in calib_dir.rglob("*") if p.suffix.lower() in (".jpg", ".jpeg", ".png", ".webp") and "orig" in p.name.lower()]
            )
            if not img_files:
                img_files = sorted(
                    [p for p in calib_dir.rglob("*") if p.suffix.lower() in (".jpg", ".jpeg", ".png", ".webp")]
                )
            target_real = max(0, count - len(samples) - 12)
            if img_files and target_real > 0:
                per_img = max(1, (target_real + len(img_files) - 1) // len(img_files))
                for p in img_files:
                    if len(samples) >= count - 12:
                        break
                    try:
                        im = Image.open(p).convert("RGB")
                        w, h = im.size
                        if w < tile_size or h < tile_size:
                            im = im.resize((max(w, tile_size), max(h, tile_size)), Image.BICUBIC)
                            w, h = im.size
                        arr = np.asarray(im, dtype=np.float32) / 255.0
                        for _ in range(per_img):
                            if len(samples) >= count - 12:
                                break
                            y0 = int(rng.integers(0, h - tile_size + 1))
                            x0 = int(rng.integers(0, w - tile_size + 1))
                            samples.append(arr[y0 : y0 + tile_size, x0 : x0 + tile_size, :].copy())
                    except Exception:
                        continue
        except ImportError:
            pass

    # 3. Realistic synthetic B&W screentones + smooth color gradients to fill remaining slots
    yy, xx = np.mgrid[0:tile_size, 0:tile_size].astype(np.float32)
    idx = 0
    while len(samples) < count:
        if idx % 3 == 0:
            freq = 0.45 + 0.14 * (idx % 10)
            tone = 0.5 + 0.5 * np.sin(xx * freq) * np.sin(yy * freq)
            gray = np.clip(tone * 0.85 + 0.15 * rng.uniform(0.0, 1.0), 0.0, 1.0)
            img = np.stack([gray, gray, gray], axis=-1).astype(np.float32)
        elif idx % 3 == 1:
            gx = xx / max(1, tile_size - 1)
            gy = yy / max(1, tile_size - 1)
            c0 = np.clip(gx * rng.uniform(0.5, 1.0) + rng.uniform(0.0, 0.25), 0.0, 1.0)
            c1 = np.clip(gy * rng.uniform(0.5, 1.0) + rng.uniform(0.0, 0.25), 0.0, 1.0)
            c2 = np.clip((1.0 - gx) * rng.uniform(0.5, 1.0), 0.0, 1.0)
            img = np.stack([c0, c1, c2], axis=-1).astype(np.float32)
        else:
            # High-contrast B&W manga panel simulation (white background + black strokes + gray tone)
            img = np.ones((tile_size, tile_size, 3), dtype=np.float32)
            r0 = int(rng.integers(8, tile_size // 2))
            r1 = int(rng.integers(tile_size // 2, tile_size - 4))
            img[r0:r1, 8 : tile_size - 8, :] = float(rng.uniform(0.15, 0.85))
            img[r0 : r0 + 3, :, :] = 0.0
            img[r1 - 3 : r1, :, :] = 0.0
        samples.append(img)
        idx += 1

    for img in samples[:count]:
        yield [img[np.newaxis, ...]]


def _attr_map(node: onnx.NodeProto) -> dict:
    out = {}
    for a in node.attribute:
        if a.type == onnx.AttributeProto.INT:
            out[a.name] = a.i
        elif a.type == onnx.AttributeProto.INTS:
            out[a.name] = list(a.ints)
        elif a.type == onnx.AttributeProto.FLOAT:
            out[a.name] = a.f
        elif a.type == onnx.AttributeProto.FLOATS:
            out[a.name] = list(a.floats)
        elif a.type == onnx.AttributeProto.STRING:
            out[a.name] = a.s.decode("utf-8")
        elif a.type == onnx.AttributeProto.TENSOR:
            out[a.name] = numpy_helper.to_array(a.t)
    return out


def build_tf_module_from_onnx(model_onnx: onnx.ModelProto, tile_size: int) -> tf.Module:
    graph = model_onnx.graph
    inits = {init.name: numpy_helper.to_array(init) for init in graph.initializer}
    input_name = graph.input[0].name
    output_name = graph.output[0].name

    # Collect Constant nodes into inits
    const_vals: dict[str, np.ndarray] = dict(inits)
    for node in graph.node:
        if node.op_type == "Constant":
            attrs = _attr_map(node)
            if "value" in attrs:
                const_vals[node.output[0]] = attrs["value"]

    nodes = list(graph.node)

    # Pre-convert Conv weights to NHWC (HWIO) and PRelu slopes to NHWC broadcast
    class OnnxUpscalerTF(tf.Module):
        @tf.function(
            input_signature=[
                tf.TensorSpec(shape=[1, tile_size, tile_size, 3], dtype=tf.float32, name="input")
            ]
        )
        def __call__(self, image):
            tensors: dict[str, tf.Tensor] = {input_name: image}
            np_scalars: dict[str, np.ndarray] = dict(const_vals)

            for node in nodes:
                op = node.op_type
                attrs = _attr_map(node)

                if op == "Constant":
                    continue
                if op == "Unsqueeze":
                    val = np_scalars[node.input[0]]
                    axes = attrs.get("axes")
                    if axes is None and len(node.input) > 1:
                        axes = np_scalars[node.input[1]].tolist()
                    for ax in sorted(axes):
                        val = np.expand_dims(val, axis=ax)
                    np_scalars[node.output[0]] = val
                    continue
                if op == "Concat" and all(inp in np_scalars for inp in node.input):
                    axis = attrs.get("axis", 0)
                    np_scalars[node.output[0]] = np.concatenate([np_scalars[i] for i in node.input], axis=axis)
                    continue

                if op == "Conv":
                    x = tensors[node.input[0]]
                    w_oihw = np_scalars[node.input[1]].astype(np.float32)
                    w_hwio = tf.constant(np.transpose(w_oihw, (2, 3, 1, 0)).copy(), dtype=tf.float32)
                    strides = attrs.get("strides", [1, 1])
                    pads = attrs.get("pads", [0, 0, 0, 0])
                    if pads == [0, 0, 0, 0]:
                        pad_mode = "VALID"
                    else:
                        # Symmetric padding -> SAME
                        pad_mode = "SAME"
                    y = tf.nn.conv2d(x, w_hwio, strides=[1, strides[0], strides[1], 1], padding=pad_mode)
                    if len(node.input) > 2 and node.input[2]:
                        b = tf.constant(np_scalars[node.input[2]].astype(np.float32), dtype=tf.float32)
                        y = tf.nn.bias_add(y, b)
                    tensors[node.output[0]] = y
                elif op == "PRelu":
                    x = tensors[node.input[0]]
                    slope = np_scalars[node.input[1]].astype(np.float32).reshape(-1)
                    alpha = tf.constant(slope, dtype=tf.float32)
                    # Pure INT8 NPU-native PReLU decomposition (ZERO NEG / ZERO DEQUANTIZE ops):
                    #   pos = relu(x); y = pos + alpha * (x - pos)
                    # For x >= 0: x + alpha*0 = x. For x < 0: 0 + alpha*x = alpha*x.
                    pos = tf.nn.relu(x)
                    y = tf.add(pos, tf.multiply(alpha, tf.subtract(x, pos)))
                    tensors[node.output[0]] = y
                elif op == "Relu":
                    tensors[node.output[0]] = tf.nn.relu(tensors[node.input[0]])
                elif op == "Sigmoid":
                    tensors[node.output[0]] = tf.nn.sigmoid(tensors[node.input[0]])
                elif op in ("Add", "Sub", "Mul"):
                    def _to_tf_arg(name: str) -> tf.Tensor:
                        if name in tensors:
                            return tensors[name]
                        arr = np_scalars[name].astype(np.float32)
                        if arr.ndim == 4:
                            arr = np.transpose(arr, (0, 2, 3, 1)).copy()
                        return tf.constant(arr, dtype=tf.float32)

                    a = _to_tf_arg(node.input[0])
                    b = _to_tf_arg(node.input[1])
                    if op == "Add":
                        tensors[node.output[0]] = tf.add(a, b)
                    elif op == "Sub":
                        tensors[node.output[0]] = tf.subtract(a, b)
                    else:
                        tensors[node.output[0]] = tf.multiply(a, b)
                elif op == "Clip":
                    x = tensors[node.input[0]]
                    lo = float(np_scalars[node.input[1]]) if len(node.input) > 1 and node.input[1] else float(attrs.get("min", 0.0))
                    hi = float(np_scalars[node.input[2]]) if len(node.input) > 2 and node.input[2] else float(attrs.get("max", 1.0))
                    tensors[node.output[0]] = tf.clip_by_value(x, lo, hi)
                elif op == "Concat":
                    # ONNX channel axis=1 -> NHWC axis=-1
                    axis = attrs.get("axis", 1)
                    tf_axis = -1 if axis == 1 else axis
                    tensors[node.output[0]] = tf.concat([tensors[i] for i in node.input], axis=tf_axis)
                elif op == "Resize":
                    x = tensors[node.input[0]]
                    scales = np_scalars[node.input[2]]
                    sh = int(round(float(scales[2])))
                    sw = int(round(float(scales[3])))
                    new_h = int(x.shape[1]) * sh
                    new_w = int(x.shape[2]) * sw
                    mode = attrs.get("mode", "nearest")
                    if mode == "nearest":
                        y = tf.image.resize(x, [new_h, new_w], method=tf.image.ResizeMethod.NEAREST_NEIGHBOR)
                    else:
                        y = tf.image.resize(x, [new_h, new_w], method=tf.image.ResizeMethod.BILINEAR)
                    tensors[node.output[0]] = y
                elif op == "DepthToSpace":
                    x = tensors[node.input[0]]
                    blocksize = int(attrs["blocksize"])
                    mode = attrs.get("mode", "DCR")
                    h_in = int(x.shape[1])
                    w_in = int(x.shape[2])
                    c_in = int(x.shape[-1])
                    c_out = c_in // (blocksize * blocksize)
                    if mode == "CRD":
                        # Pure Reshape + Transpose + Reshape (matches QuickSRNetLarge, zero GATHER/DEPTH_TO_SPACE,
                        # and supports both W8A8 and W8A16 quantization on Qualcomm QNN HTP).
                        x = tf.reshape(x, [1, h_in, w_in, c_out, blocksize, blocksize])
                        x = tf.transpose(x, [0, 1, 4, 2, 5, 3])
                        tensors[node.output[0]] = tf.reshape(x, [1, h_in * blocksize, w_in * blocksize, c_out])
                    else:
                        x = tf.reshape(x, [1, h_in, w_in, blocksize, blocksize, c_out])
                        x = tf.transpose(x, [0, 1, 3, 2, 4, 5])
                        tensors[node.output[0]] = tf.reshape(x, [1, h_in * blocksize, w_in * blocksize, c_out])
                else:
                    raise NotImplementedError(f"Unsupported ONNX op: {op}")

            out = tf.clip_by_value(tensors[output_name], 0.0, 1.0)
            return {"output": out}

    return OnnxUpscalerTF()


def convert_one(
    source_onnx: Path,
    out_tflite: Path,
    tile_size: int = 128,
    calib_dir: Path | None = None,
    use_w8a16: bool = False,
) -> dict:
    model_onnx = onnx.load(str(source_onnx))
    tf_module = build_tf_module_from_onnx(model_onnx, tile_size)
    concrete = tf_module.__call__.get_concrete_function()

    # Check FP32 parity against ONNX first (using high-contrast manga-like pattern + white margin)
    yy, xx = np.mgrid[0:tile_size, 0:tile_size].astype(np.float32)
    tone = 0.5 + 0.5 * np.sin(xx * 0.8) * np.sin(yy * 0.8)
    sample_nhwc = np.ones((1, tile_size, tile_size, 3), dtype=np.float32)
    sample_nhwc[0, 16:112, 16:112, :] = np.stack([tone, tone, tone], axis=-1)[16:112, 16:112, :]
    sample_nhwc[0, 16:20, :, :] = 0.0
    sample_nhwc[0, 108:112, :, :] = 0.0
    sample_nchw = np.transpose(sample_nhwc, (0, 3, 1, 2)).copy()

    sess = ort.InferenceSession(str(source_onnx), providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    onnx_ref = np.clip(sess.run(None, {in_name: sample_nchw})[0], 0.0, 1.0)

    tf_fp32_out = concrete(tf.constant(sample_nhwc))["output"].numpy()
    tf_fp32_nchw = np.transpose(tf_fp32_out, (0, 3, 1, 2))
    fp32_mae = float(np.mean(np.abs(tf_fp32_nchw - onnx_ref)))
    if fp32_mae > 1e-3:
        raise RuntimeError(f"FP32 graph mismatch for {source_onnx.name}: MAE={fp32_mae:.6f}")

    # Quantize to W8A16 (for wide-dynamic-range attention networks like SPAN) or W8A8 (UINT8 I/O)
    converter = tf.lite.TFLiteConverter.from_concrete_functions([concrete], tf_module)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    converter.representative_dataset = lambda: build_representative_dataset(tile_size, count=64, calib_dir=calib_dir)
    if use_w8a16:
        converter.target_spec.supported_ops = [
            tf.lite.OpsSet.EXPERIMENTAL_TFLITE_BUILTINS_ACTIVATIONS_INT16_WEIGHTS_INT8
        ]
        converter.inference_input_type = tf.float32
        converter.inference_output_type = tf.float32
    else:
        converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS_INT8]
        converter.inference_input_type = tf.uint8
        converter.inference_output_type = tf.uint8
    tflite_bytes = converter.convert()

    out_tflite.parent.mkdir(parents=True, exist_ok=True)
    out_tflite.write_bytes(tflite_bytes)

    interp = tf.lite.Interpreter(model_path=str(out_tflite))
    interp.allocate_tensors()
    ops = sorted({op["op_name"] for op in interp._get_ops_details()})
    flex_ops = [op for op in ops if op.startswith("Flex")]
    if flex_ops:
        raise RuntimeError(f"Prohibited Flex ops in {out_tflite.name}: {flex_ops}")
    if not use_w8a16 and ("NEG" in ops or "DEQUANTIZE" in ops):
        raise RuntimeError(f"Unexpected CPU-fallback ops in {out_tflite.name}: {ops}")

    in_det = interp.get_input_details()[0]
    out_det = interp.get_output_details()[0]
    if in_det["dtype"] == np.uint8:
        sample_in = np.clip(np.round(sample_nhwc * 255.0), 0, 255).astype(np.uint8)
        white_in = np.full((1, tile_size, tile_size, 3), 255, dtype=np.uint8)
    else:
        sample_in = sample_nhwc.astype(np.float32)
        white_in = np.ones((1, tile_size, tile_size, 3), dtype=np.float32)

    interp.set_tensor(in_det["index"], sample_in)
    interp.invoke()
    raw_out = interp.get_tensor(out_det["index"])
    out_f32 = (raw_out.astype(np.float32) / 255.0) if out_det["dtype"] == np.uint8 else raw_out.astype(np.float32)
    out_nchw = np.transpose(out_f32, (0, 3, 1, 2))
    diff = np.abs(out_nchw - onnx_ref)
    mse = float(np.mean(diff ** 2))
    psnr = float(10.0 * np.log10(1.0 / max(mse, 1e-12)))

    # Pure white-point sanity check ([255,255,255] -> expected ~[255,255,255])
    interp.set_tensor(in_det["index"], white_in)
    interp.invoke()
    w_raw = interp.get_tensor(out_det["index"])[0]
    w_255 = w_raw.astype(np.float32) if out_det["dtype"] == np.uint8 else (w_raw.astype(np.float32) * 255.0)
    white_rgb = [round(float(w_255[:, :, c].mean()), 1) for c in range(3)]

    return {
        "source": source_onnx.name,
        "output": out_tflite.name,
        "quant_mode": "w8a16" if use_w8a16 else "w8a8",
        "size_bytes": out_tflite.stat().st_size,
        "sha256": sha256_file(out_tflite),
        "input": {"shape": [int(v) for v in in_det["shape"]], "dtype": str(in_det["dtype"])},
        "output_tensor": {"shape": [int(v) for v in out_det["shape"]], "dtype": str(out_det["dtype"])},
        "ops": ops,
        "fp32_mae_vs_onnx": round(fp32_mae, 6),
        "w8a8_mae_vs_onnx": round(float(diff.mean()), 6),
        "w8a8_psnr_db": round(psnr, 2),
        "white_out_rgb": white_rgb,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=None, help="Single ONNX model to convert")
    parser.add_argument("--output", type=Path, default=None, help="Output .tflite path")
    parser.add_argument("--all-in-dir", type=Path, default=None, help="Convert all 5 ONNX upscalers in directory")
    parser.add_argument("--calib-dir", type=Path, default=None, help="Optional directory of real manga/anime images for calibration")
    parser.add_argument("--tile-size", type=int, default=128)
    args = parser.parse_args()

    results = []
    if args.all_in_dir is not None:
        targets = [
            "2x_ani4k_v2_compact.onnx",
            "2x_animejanai_hd_v3_compact.onnx",
            "2x_modern_spanimation_v1.onnx",
            "2x_realesrgan_animevideo_xsx2.onnx",
            "4x_realesr_animevideov3.onnx",
        ]
        for name in targets:
            src = args.all_in_dir / name
            use_w8a16 = "span" in name.lower()
            suffix = "_w8a16.tflite" if use_w8a16 else "_w8a8.tflite"
            dst = args.all_in_dir / (src.stem + suffix)
            results.append(convert_one(src, dst, tile_size=args.tile_size, calib_dir=args.calib_dir, use_w8a16=use_w8a16))
    elif args.source is not None and args.output is not None:
        src = args.source
        tmp_onnx: Path | None = None
        if src.suffix.lower() != ".onnx":
            import subprocess
            import sys
            tmp_onnx = args.output.with_name(args.output.stem.replace("_w8a16", "").replace("_w8a8", "") + ".onnx")
            onnx_converter = Path(__file__).with_name("convert_upscaler_onnx.py")
            subprocess.run(
                [sys.executable, str(onnx_converter), "--source", str(src), "--output", str(tmp_onnx)],
                check=True,
            )
            src = tmp_onnx
        try:
            use_w8a16 = "span" in args.output.name.lower() or "span" in src.name.lower()
            results.append(convert_one(src, args.output, tile_size=args.tile_size, calib_dir=args.calib_dir, use_w8a16=use_w8a16))
        finally:
            if tmp_onnx is not None and tmp_onnx.exists():
                tmp_onnx.unlink(missing_ok=True)
    else:
        parser.error("Specify --source + --output, or --all-in-dir")

    print(json.dumps(results, indent=2), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
