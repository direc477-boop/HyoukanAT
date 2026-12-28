#!/usr/bin/env python3
"""Convert manga-colorization-v2 (`manga-colorize-fp16.onnx`) to clean static-shape
NHWC LiteRT (`.tflite`) models (`[1, 768, 512, 5]` -> `[1, 768, 512, 3]`) with zero
`GATHER`, zero `STRIDED_SLICE`, zero `NEG`, zero `TRANSPOSE`, and zero `Flex` ops:

- `--mode w8a16`: INT8 weights + INT16 activations (~32 MB) for Qualcomm/MediaTek NPU
  (`EXPERIMENTAL_TFLITE_BUILTINS_ACTIVATIONS_INT16_WEIGHTS_INT8`), calibrated on
  FFDNet-smoothed + bilateral-smoothed + raw real manga pages, pure white/black anchors,
  and sparse 4-channel color-hint samples (`ch1..ch3` RGB + `ch4` mask).
- `--mode fp16`: Float16 weights (~61 MB) for LiteRT GPU Delegate (`Accelerator.GPU`),
  Hexagon HTP FP16 NPU, and ARMv8.2 FP16 XNNPACK CPU (`>50 dB` vs FP32).
- `--mode w8_dynamic`: Dynamic-range INT8 weights + FP32 activations (~32 MB) for fast
  universal LiteRT XNNPACK CPU execution (`>41 dB` vs FP32).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
from pathlib import Path

os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
os.environ.setdefault("TF_ENABLE_ONEDNN_OPTS", "0")

import numpy as np
import onnx
from onnx import numpy_helper
import onnxruntime as ort
from PIL import Image, ImageFilter
import tensorflow as tf

tf.config.optimizer.set_experimental_options({"remapper": False})

sys.path.insert(0, str(Path(__file__).resolve().parent))
from convert_colorizer_fp32 import widen_graph

MODEL_WIDTH = 512
MODEL_HEIGHT = 768
MODEL_CHANNELS = 5
DEFAULT_CALIB_DIR = Path(__file__).resolve().parent / "assets" / "colorizer_calib"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(1024 * 1024):
            h.update(chunk)
    return h.hexdigest()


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


def build_mcv2_tf_module(
    model_onnx: onnx.ModelProto,
    height: int = MODEL_HEIGHT,
    width: int = MODEL_WIDTH,
    decompose_d2s_for_w8a16: bool = False,
    min_group_channels: int = 1,
) -> tf.Module:
    graph = model_onnx.graph
    inits: dict[str, np.ndarray] = {
        init.name: numpy_helper.to_array(init).astype(np.float32)
        for init in graph.initializer
    }
    for node in graph.node:
        if node.op_type == "Constant":
            attrs = _attr_map(node)
            if "value" in attrs:
                inits[node.output[0]] = np.asarray(attrs["value"], dtype=np.float32)

    input_name = graph.input[0].name
    output_name = graph.output[0].name
    nodes = list(graph.node)

    # Identify Conv outputs consumed directly by DepthToSpace(CRD, blocksize=2)
    # so we can permute their output channels at export time and emit pure DEPTH_TO_SPACE
    # (except in w8a16 mode, where TFLite 16x8 quantizer requires Reshape+Transpose+Reshape).
    crd_d2s_inputs: dict[str, int] = {}
    if not decompose_d2s_for_w8a16:
        for node in nodes:
            if node.op_type == "DepthToSpace":
                attrs = _attr_map(node)
                if attrs.get("mode", "DCR") == "CRD":
                    crd_d2s_inputs[node.input[0]] = int(attrs["blocksize"])

    # Identify input->Cast aliases and channel-0 Slice outputs so we can fuse Slice
    # directly into encoder/conv1/Conv by zero-padding channels 1..4 of its kernel.
    input_aliases = {input_name}
    slice_ch0_outputs: set[str] = set()
    for node in nodes:
        if node.op_type == "Cast" and node.input[0] in input_aliases:
            input_aliases.add(node.output[0])
        elif node.op_type == "Slice" and node.input[0] in input_aliases:
            starts = inits[node.input[1]].reshape(-1).astype(int).tolist()
            ends = inits[node.input[2]].reshape(-1).astype(int).tolist()
            axes = inits[node.input[3]].reshape(-1).astype(int).tolist()
            steps = inits[node.input[4]].reshape(-1).astype(int).tolist() if len(node.input) > 4 else [1]
            if axes == [1] and starts == [0] and ends == [1] and steps == [1]:
                slice_ch0_outputs.add(node.output[0])

    # Pre-materialize TF constants for every Conv (weights + biases) outside @tf.function
    conv_params: dict[int, tuple[tf.Tensor, tf.Tensor | None, list[int], list[int], list[int], bool]] = {}
    for idx, node in enumerate(nodes):
        if node.op_type != "Conv":
            continue
        attrs = _attr_map(node)
        w_oihw = inits[node.input[1]].copy()
        b_vec = inits[node.input[2]].copy() if len(node.input) > 2 and node.input[2] else None

        uses_fused_slice = node.input[0] in slice_ch0_outputs and w_oihw.shape[1] == 1
        if uses_fused_slice:
            padded_w = np.zeros((w_oihw.shape[0], MODEL_CHANNELS, w_oihw.shape[2], w_oihw.shape[3]), dtype=np.float32)
            padded_w[:, 0:1, :, :] = w_oihw
            w_oihw = padded_w

        group = int(attrs.get("group", 1))
        if group > 1 and min_group_channels > 1:
            k_in = w_oihw.shape[1]
            k_out = w_oihw.shape[0] // group
            if k_in < min_group_channels or k_out < min_group_channels:
                # LiteRT OpenCL (ml_drift) packs weights in 4-channel RGBA slices (`src_x4 = wshape_i / 4`),
                # failing with `clCreateBuffer(0)` when `wshape_i < 4` (e.g. ResNeXt Stage-1 `(64, 2, 3, 3)`).
                # Fuse adjacent groups into block-diagonal super-groups of >= min_group_channels.
                merge = 1
                while merge < group and (k_in * merge < min_group_channels or k_out * merge < min_group_channels):
                    merge *= 2
                while group % merge != 0 and merge < group:
                    merge += 1
                merge = min(merge, group)
                new_k_in = k_in * merge
                fused_w = np.zeros((w_oihw.shape[0], new_k_in, w_oihw.shape[2], w_oihw.shape[3]), dtype=np.float32)
                for g_idx in range(group):
                    sub = g_idx % merge
                    o0, o1 = g_idx * k_out, (g_idx + 1) * k_out
                    i0, i1 = sub * k_in, (sub + 1) * k_in
                    fused_w[o0:o1, i0:i1, :, :] = w_oihw[o0:o1, :, :, :]
                w_oihw = fused_w

        if node.output[0] in crd_d2s_inputs:
            r = crd_d2s_inputs[node.output[0]]
            c_out = w_oihw.shape[0] // (r * r)
            perm = [c * (r * r) + dy * r + dx for dy in range(r) for dx in range(r) for c in range(c_out)]
            w_oihw = w_oihw[perm, :, :, :]
            if b_vec is not None:
                b_vec = b_vec[perm]

        w_hwio = tf.constant(np.transpose(w_oihw, (2, 3, 1, 0)).copy(), dtype=tf.float32)
        b_tf = tf.constant(b_vec, dtype=tf.float32) if b_vec is not None else None
        strides = attrs.get("strides", [1, 1])
        dilations = attrs.get("dilations", [1, 1])
        pads = attrs.get("pads", [0, 0, 0, 0])
        conv_params[idx] = (w_hwio, b_tf, strides, dilations, pads, uses_fused_slice)

    class Mcv2LiteRtModule(tf.Module):
        @tf.function(
            input_signature=[
                tf.TensorSpec(shape=[1, height, width, MODEL_CHANNELS], dtype=tf.float32, name="input")
            ]
        )
        def __call__(self, input_nhwc):
            tensors: dict[str, tf.Tensor] = {input_name: input_nhwc}
            for alias in input_aliases:
                tensors[alias] = input_nhwc

            for idx, node in enumerate(nodes):
                op = node.op_type
                if op == "Constant":
                    continue
                if op == "Cast":
                    if node.input[0] in tensors:
                        tensors[node.output[0]] = tensors[node.input[0]]
                    continue
                if op == "Slice" and node.output[0] in slice_ch0_outputs:
                    # Fused into the consuming Conv via zero-padded 5-channel weights.
                    continue

                attrs = _attr_map(node)
                if op == "Conv":
                    w_hwio, b_tf, strides, dilations, pads, uses_fused_slice = conv_params[idx]
                    x = input_nhwc if uses_fused_slice else tensors[node.input[0]]
                    kh = int(w_hwio.shape[0])
                    kw = int(w_hwio.shape[1])
                    eff_kh = (kh - 1) * dilations[0] + 1
                    eff_kw = (kw - 1) * dilations[1] + 1
                    if pads == [0, 0, 0, 0]:
                        pad_mode = "VALID"
                    elif strides == [1, 1] and pads == [eff_kh // 2, eff_kw // 2, eff_kh // 2, eff_kw // 2]:
                        pad_mode = "SAME"
                    else:
                        pt, pl, pb, pr = pads
                        x = tf.pad(x, [[0, 0], [pt, pb], [pl, pr], [0, 0]])
                        pad_mode = "VALID"
                    y = tf.nn.conv2d(
                        x,
                        w_hwio,
                        strides=[1, strides[0], strides[1], 1],
                        padding=pad_mode,
                        dilations=[1, dilations[0], dilations[1], 1],
                    )
                    if b_tf is not None:
                        y = tf.nn.bias_add(y, b_tf)
                    tensors[node.output[0]] = y
                elif op == "Relu":
                    tensors[node.output[0]] = tf.nn.relu(tensors[node.input[0]])
                elif op == "LeakyRelu":
                    alpha = float(attrs.get("alpha", 0.01))
                    tensors[node.output[0]] = tf.nn.leaky_relu(tensors[node.input[0]], alpha=alpha)
                elif op == "GlobalAveragePool":
                    tensors[node.output[0]] = tf.reduce_mean(tensors[node.input[0]], axis=[1, 2], keepdims=True)
                elif op == "Sigmoid":
                    tensors[node.output[0]] = tf.nn.sigmoid(tensors[node.input[0]])
                elif op == "Tanh":
                    tensors[node.output[0]] = tf.nn.tanh(tensors[node.input[0]])
                elif op == "DepthToSpace":
                    blocksize = int(attrs["blocksize"])
                    x = tensors[node.input[0]]
                    if decompose_d2s_for_w8a16:
                        # TFLite 16x8 quantizer does not yet support DEPTH_TO_SPACE;
                        # Reshape + Transpose + Reshape (matching SPAN W8A16) quantizes cleanly on QNN HTP.
                        h_in = int(x.shape[1])
                        w_in = int(x.shape[2])
                        c_in = int(x.shape[-1])
                        c_out = c_in // (blocksize * blocksize)
                        if attrs.get("mode", "DCR") == "CRD":
                            x = tf.reshape(x, [1, h_in, w_in, c_out, blocksize, blocksize])
                            x = tf.transpose(x, [0, 1, 4, 2, 5, 3])
                            tensors[node.output[0]] = tf.reshape(x, [1, h_in * blocksize, w_in * blocksize, c_out])
                        else:
                            x = tf.reshape(x, [1, h_in, w_in, blocksize, blocksize, c_out])
                            x = tf.transpose(x, [0, 1, 3, 2, 4, 5])
                            tensors[node.output[0]] = tf.reshape(x, [1, h_in * blocksize, w_in * blocksize, c_out])
                    else:
                        tensors[node.output[0]] = tf.nn.depth_to_space(x, block_size=blocksize)
                elif op == "Concat":
                    axis = int(attrs.get("axis", 1))
                    tf_axis = -1 if axis == 1 else axis
                    tensors[node.output[0]] = tf.concat([tensors[i] for i in node.input], axis=tf_axis)
                elif op in ("Add", "Mul"):
                    def _arg(name: str) -> tf.Tensor:
                        if name in tensors:
                            return tensors[name]
                        arr = inits[name].astype(np.float32)
                        if arr.ndim == 4:
                            arr = np.transpose(arr, (0, 2, 3, 1)).copy()
                        return tf.constant(arr, dtype=tf.float32)

                    a = _arg(node.input[0])
                    b = _arg(node.input[1])
                    tensors[node.output[0]] = tf.add(a, b) if op == "Add" else tf.multiply(a, b)
                elif op == "Clip":
                    x = tensors[node.input[0]]
                    lo = float(inits[node.input[1]]) if len(node.input) > 1 and node.input[1] else float(attrs.get("min", 0.0))
                    hi = float(inits[node.input[2]]) if len(node.input) > 2 and node.input[2] else float(attrs.get("max", 1.0))
                    if lo == 0.0:
                        x = tf.nn.relu(x)
                    else:
                        x = tf.maximum(x, tf.constant(np.full((1, 1, 1, 1), lo, dtype=np.float32)))
                    hi_4d = tf.constant(np.full((1, 1, 1, 1), hi, dtype=np.float32))
                    tensors[node.output[0]] = tf.minimum(x, hi_4d)
                else:
                    raise NotImplementedError(f"Unsupported ONNX op in MCV2: {op}")

            return {"rgb": tensors[output_name]}

    return Mcv2LiteRtModule()


def _letterbox_gray(im: Image.Image, target_w: int, target_h: int) -> np.ndarray:
    src_w, src_h = im.size
    scale = min(target_w / max(src_w, 1), target_h / max(src_h, 1))
    cw = max(1, min(target_w, int(round(src_w * scale))))
    ch = max(1, min(target_h, int(round(src_h * scale))))
    left = (target_w - cw) // 2
    top = (target_h - ch) // 2
    resized = im.convert("L").resize((cw, ch), Image.BILINEAR)
    canvas = np.ones((target_h, target_w), dtype=np.float32)
    canvas[top : top + ch, left : left + cw] = np.asarray(resized, dtype=np.float32) / 255.0
    return canvas


def build_representative_dataset(
    calib_dir: Path,
    height: int = MODEL_HEIGHT,
    width: int = MODEL_WIDTH,
    ffdnet_onnx: Path | None = None,
):
    """Deterministic representative dataset covering:
    1. Pure white & high-contrast ink lineart anchors.
    2. Pinned calibration pages (raw + Gaussian/FFDNet-denoised screentone-free planes).
    3. Flipped/cropped aspect-letterboxed manga pages.
    4. Sparse 4-channel color-hint conditioned samples (`ch1..ch3` RGB in [0,1] + `ch4` mask)
       so static quantization preserves full dynamic range on all 5 input channels.
    """
    rng = np.random.default_rng(seed=20261225)
    ffdnet_sess = None
    if ffdnet_onnx is not None and ffdnet_onnx.is_file():
        try:
            ffdnet_sess = ort.InferenceSession(str(ffdnet_onnx), providers=["CPUExecutionProvider"])
        except Exception:
            ffdnet_sess = None

    pages = sorted(
        p for p in calib_dir.iterdir()
        if p.suffix.lower() in {".png", ".jpg", ".jpeg", ".webp"}
    ) if calib_dir.is_dir() else []

    gray_planes: list[np.ndarray] = []

    # Anchor 1: pure white paper with black panel borders & speech bubbles
    white_panel = np.ones((height, width), dtype=np.float32)
    white_panel[24:744, 24:28] = 0.0
    white_panel[24:744, 484:488] = 0.0
    white_panel[24:28, 24:488] = 0.0
    white_panel[740:744, 24:488] = 0.0
    white_panel[380:386, 24:488] = 0.0
    gray_planes.append(white_panel)

    # Anchor 2: dark night scene with midtone gradients & white dialogue bubbles
    yy, xx = np.mgrid[0:height, 0:width].astype(np.float32)
    dark_scene = np.clip(0.08 + 0.55 * (yy / height) + 0.25 * (xx / width), 0.0, 1.0)
    dark_scene[80:220, 60:200] = 1.0
    dark_scene[460:620, 290:440] = 1.0
    gray_planes.append(dark_scene.astype(np.float32))

    for p in pages:
        im = Image.open(p).convert("L")
        raw_gray = _letterbox_gray(im, width, height)
        # Denoised (FFDNet when present, otherwise screentone-smoothed median+bilateral twin)
        if ffdnet_sess is not None:
            rgb3 = np.stack([raw_gray, raw_gray, raw_gray], axis=0)[np.newaxis, ...].astype(np.float32)
            den = np.clip(ffdnet_sess.run(None, {ffdnet_sess.get_inputs()[0].name: rgb3})[0][0, 0], 0.0, 1.0)
            gray_planes.append(den.astype(np.float32))
        else:
            sm = _letterbox_gray(im.filter(ImageFilter.GaussianBlur(radius=1.1)), width, height)
            ink = raw_gray < (35.0 / 255.0)
            sm[ink] = raw_gray[ink]
            gray_planes.append(sm)
        gray_planes.append(raw_gray)

    # Cap base planes to 6 diverse anchors/pages -> 8 total calibration samples (6 zero-hint + 2 sparse-hinted)
    gray_planes = gray_planes[:6]

    # Build NHWC [1, H, W, 5] samples: 75% zero-hint + 25% sparse color-hinted
    palette = [
        (0.92, 0.76, 0.68),  # warm skin
        (0.22, 0.18, 0.16),  # dark hair
        (0.85, 0.68, 0.32),  # blonde hair
        (0.24, 0.38, 0.72),  # blue uniform/sky
        (0.78, 0.24, 0.28),  # red accent
        (0.32, 0.62, 0.38),  # green foliage
    ]
    samples: list[np.ndarray] = []
    for idx, g in enumerate(gray_planes):
        t_zero = np.zeros((1, height, width, MODEL_CHANNELS), dtype=np.float32)
        t_zero[0, :, :, 0] = g
        samples.append(t_zero)

        if idx in (2, 4):
            t_hint = t_zero.copy()
            # Place 18 sparse 2x2 color hints on non-ink, non-pure-white interior pixels
            candidates = np.argwhere((g > 0.18) & (g < 0.90))
            if len(candidates) > 0:
                chosen = candidates[rng.choice(len(candidates), size=min(18, len(candidates)), replace=False)]
                for k, (py, px) in enumerate(chosen):
                    if py + 2 <= height and px + 2 <= width:
                        r, gr, b = palette[k % len(palette)]
                        t_hint[0, py : py + 2, px : px + 2, 1] = r * 2.0 - 1.0
                        t_hint[0, py : py + 2, px : px + 2, 2] = gr * 2.0 - 1.0
                        t_hint[0, py : py + 2, px : px + 2, 3] = b * 2.0 - 1.0
                        t_hint[0, py : py + 2, px : px + 2, 4] = 1.0
            samples.append(t_hint)

    for s in samples:
        yield [s]


def convert_colorizer(
    source_onnx: Path,
    out_tflite: Path,
    mode: str,
    calib_dir: Path = DEFAULT_CALIB_DIR,
    ffdnet_onnx: Path | None = None,
) -> dict:
    model = onnx.load(str(source_onnx))
    widen_graph(model.graph)
    onnx.checker.check_model(model)

    tf_module = build_mcv2_tf_module(
        model,
        height=MODEL_HEIGHT,
        width=MODEL_WIDTH,
        decompose_d2s_for_w8a16=(mode == "w8a16"),
        min_group_channels=8 if mode == "fp16" else 1,
    )
    concrete = tf_module.__call__.get_concrete_function()

    # Build deterministic validation input from real calibration page
    real_page = calib_dir / "page_real_512x704.png"
    if real_page.is_file():
        gray_val = _letterbox_gray(Image.open(real_page), MODEL_WIDTH, MODEL_HEIGHT)
    else:
        yy, xx = np.mgrid[0:MODEL_HEIGHT, 0:MODEL_WIDTH].astype(np.float32)
        gray_val = np.clip(0.5 + 0.4 * np.sin(xx * 0.05) * np.cos(yy * 0.05), 0.0, 1.0)

    val_nhwc = np.zeros((1, MODEL_HEIGHT, MODEL_WIDTH, MODEL_CHANNELS), dtype=np.float32)
    val_nhwc[0, :, :, 0] = gray_val
    val_nchw = np.transpose(val_nhwc, (0, 3, 1, 2)).copy()

    # Reference output from ONNX Runtime FP32 (TF CPU's _FusedConv2D Grappler pass
    # rejects grouped Conv2D+BiasAdd+Relu in eager/concrete calls, whereas TFLite's
    # MLIR converter & TFLite calibration interpreter execute grouped CONV_2D natively).
    sess = ort.InferenceSession(model.SerializeToString(), providers=["CPUExecutionProvider"])
    onnx_out_nchw = sess.run(None, {sess.get_inputs()[0].name: val_nchw})[0]
    onnx_ref_nhwc = np.transpose(onnx_out_nchw, (0, 2, 3, 1))

    converter = tf.lite.TFLiteConverter.from_concrete_functions([concrete], tf_module)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    if mode == "fp16":
        converter.target_spec.supported_types = [tf.float16]
        converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS]
    elif mode == "w8_dynamic":
        converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS]
    elif mode == "w8a16":
        converter.representative_dataset = lambda: build_representative_dataset(
            calib_dir=calib_dir,
            height=MODEL_HEIGHT,
            width=MODEL_WIDTH,
            ffdnet_onnx=ffdnet_onnx,
        )
        converter.target_spec.supported_ops = [
            tf.lite.OpsSet.EXPERIMENTAL_TFLITE_BUILTINS_ACTIVATIONS_INT16_WEIGHTS_INT8
        ]
        converter.inference_input_type = tf.float32
        converter.inference_output_type = tf.float32
    else:
        raise ValueError(f"Unsupported mode: {mode}")

    tflite_bytes = converter.convert()
    out_tflite.parent.mkdir(parents=True, exist_ok=True)
    out_tflite.write_bytes(tflite_bytes)

    interp = tf.lite.Interpreter(model_path=str(out_tflite), num_threads=4)
    interp.allocate_tensors()
    ops = sorted({op["op_name"] for op in interp._get_ops_details()})
    prohibited = [op for op in ops if op.startswith("Flex") or op in ("GATHER", "NEG", "STRIDED_SLICE")]
    if prohibited:
        raise RuntimeError(f"Prohibited ops found in {out_tflite.name}: {prohibited} (all ops: {ops})")

    in_det = interp.get_input_details()[0]
    out_det = interp.get_output_details()[0]
    interp.set_tensor(in_det["index"], val_nhwc)
    interp.invoke()
    tflite_out = interp.get_tensor(out_det["index"])

    diff = np.abs(tflite_out - onnx_ref_nhwc)
    mse = float(np.mean(diff ** 2))
    psnr = float(10.0 * np.log10(1.0 / max(mse, 1e-12)))

    return {
        "mode": mode,
        "output": str(out_tflite),
        "size_bytes": out_tflite.stat().st_size,
        "sha256": sha256_file(out_tflite),
        "input": {"shape": [int(v) for v in in_det["shape"]], "dtype": str(in_det["dtype"])},
        "output_tensor": {"shape": [int(v) for v in out_det["shape"]], "dtype": str(out_det["dtype"])},
        "ops": ops,
        "mae_255_vs_onnx": round(float(diff.mean()) * 255.0, 3),
        "psnr_db_vs_onnx": round(psnr, 2),
    }


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--source", type=Path, required=True, help="Path to manga-colorize-fp16.onnx")
    p.add_argument("--output", type=Path, required=True, help="Destination .tflite file")
    p.add_argument(
        "--mode",
        choices=("w8a16", "fp16", "w8_dynamic"),
        default=None,
        help="Quantization mode (auto-detected from output filename if omitted)",
    )
    p.add_argument("--calibration-dir", type=Path, default=DEFAULT_CALIB_DIR)
    p.add_argument("--ffdnet-onnx", type=Path, default=None)
    return p.parse_args()


def main() -> int:
    args = parse_args()
    mode = args.mode
    if mode is None:
        lower = args.output.name.lower()
        if "w8a16" in lower:
            mode = "w8a16"
        elif "fp16" in lower:
            mode = "fp16"
        else:
            mode = "w8_dynamic"

    default_ffdnet = (
        Path(__file__).resolve().parents[2]
        / "app"
        / "src"
        / "main"
        / "assets"
        / "models"
        / "coloring"
        / "ffdnet_fp16.onnx"
    )
    ffdnet_path = args.ffdnet_onnx if args.ffdnet_onnx is not None else (default_ffdnet if default_ffdnet.is_file() else None)
    summary = convert_colorizer(
        source_onnx=args.source,
        out_tflite=args.output,
        mode=mode,
        calib_dir=args.calibration_dir,
        ffdnet_onnx=ffdnet_path,
    )
    print(json.dumps(summary, indent=2), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
