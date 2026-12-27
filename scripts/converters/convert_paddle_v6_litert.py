#!/usr/bin/env python3
"""Convert Kellenok/PP-OCRv6_manga ONNX models (det or rec) to static NHWC FP16-weight LiteRT (.tflite).

Supports the standard `fetch_models.py` converter interface:
    python convert_paddle_v6_litert.py --source <onnx> --output <dest.tflite>

Pipeline:
1. Fold static input shape (`[1, 3, S, S]` for det, `[1, 3, 48, W]` for rec) with `onnxslim`.
2. Replace `Erf` with Abramowitz-Stegun 7.1.26 builtin-op polynomial so zero `FlexErf` ops exist.
3. Lower ONNX -> NHWC FP32 `.tflite` via `onnx2tf` (`flatbuffer_direct`, exact 1.000000 parity).
4. Compress constant FP32 weight tensors (>= 16 floats) to FP16 + `DEQUANTIZE` (matching standard
   TFLite FP16-weights / FP32-activations format for full CPU XNNPACK, GPU, and NPU compatibility).
5. Validate zero Flex ops and numerical parity (cosine similarity & argmax agreement) vs ONNX FP32.
"""

from __future__ import annotations

import argparse
import gc
import hashlib
import inspect
import json
import os
import re
import sys
import tempfile
import time
from pathlib import Path

os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
os.environ.setdefault("TF_ENABLE_ONEDNN_OPTS", "0")

import numpy as np
import onnx
import onnxruntime as ort
import onnxslim


DET_PATTERN = re.compile(r"manga_det_(\d+)_fp16\.tflite$")
REC_PATTERN = re.compile(r"manga_rec_(\d+)_fp16\.tflite$")
REC_HEIGHT = 48
MIN_FP16_WEIGHT_ELEMENTS = 16


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def load_tflite_interpreter(model_path: Path):
    try:
        from ai_edge_litert.interpreter import Interpreter

        return Interpreter(model_path=str(model_path), num_threads=4)
    except ImportError:
        import tensorflow as tf

        return tf.lite.Interpreter(model_path=str(model_path), num_threads=4)


def replace_erf_with_fp16_safe_poly(model: onnx.ModelProto) -> int:
    """Replace Erf with Abramowitz-Stegun 7.1.26 (max abs error 1.5e-7) built only from
    TFLite builtin ops so no FlexErf is emitted:
        t = 1/(1+p|x|); erf(x) = sign(x) * (1 - poly(t) * exp(-x^2))
    """
    from onnx import TensorProto, helper

    if not any(n.op_type == "Erf" for n in model.graph.node):
        return 0
    consts = {
        "__erf_one": 1.0,
        "__erf_p": 0.3275911,
        "__erf_a1": 0.254829592,
        "__erf_a2": -0.284496736,
        "__erf_a3": 1.421413741,
        "__erf_a4": -1.453152027,
        "__erf_a5": 1.061405429,
    }
    existing = {i.name for i in model.graph.initializer}
    for name, val in consts.items():
        if name not in existing:
            model.graph.initializer.append(
                helper.make_tensor(name=name, data_type=TensorProto.FLOAT, dims=[], vals=[val])
            )

    new_nodes = []
    replaced = 0
    for idx, node in enumerate(model.graph.node):
        if node.op_type != "Erf":
            new_nodes.append(node)
            continue
        x, y, q = node.input[0], node.output[0], f"__erf_{idx}"

        def n(op, ins, out):
            return helper.make_node(op, ins, [f"{q}_{out}"], name=f"{q}_{out}_n")

        new_nodes.extend([
            n("Abs", [x], "abs"),
            n("Mul", [f"{q}_abs", "__erf_p"], "pa"),
            n("Add", [f"{q}_pa", "__erf_one"], "den"),
            n("Div", ["__erf_one", f"{q}_den"], "t"),
            n("Mul", [f"{q}_t", "__erf_a5"], "h1"),
            n("Add", [f"{q}_h1", "__erf_a4"], "h2"),
            n("Mul", [f"{q}_h2", f"{q}_t"], "h3"),
            n("Add", [f"{q}_h3", "__erf_a3"], "h4"),
            n("Mul", [f"{q}_h4", f"{q}_t"], "h5"),
            n("Add", [f"{q}_h5", "__erf_a2"], "h6"),
            n("Mul", [f"{q}_h6", f"{q}_t"], "h7"),
            n("Add", [f"{q}_h7", "__erf_a1"], "h8"),
            n("Mul", [f"{q}_h8", f"{q}_t"], "poly"),
            n("Mul", [x, x], "x2"),
            n("Neg", [f"{q}_x2"], "nx2"),
            n("Exp", [f"{q}_nx2"], "ex"),
            n("Mul", [f"{q}_poly", f"{q}_ex"], "pe"),
            n("Sub", ["__erf_one", f"{q}_pe"], "mag"),
            n("Sign", [x], "sgn"),
            helper.make_node("Mul", [f"{q}_sgn", f"{q}_mag"], [y], name=f"{q}_out"),
        ])
        replaced += 1
    del model.graph.node[:]
    model.graph.node.extend(new_nodes)
    return replaced


def quantize_tflite_weights_fp16(fp32_path: Path, fp16_path: Path) -> int:
    """Convert constant FP32 weight tensors in a TFLite FlatBuffer to FP16 + DEQUANTIZE.

    Matches TFLite's standard `Optimize.DEFAULT` + `supported_types=[float16]` representation:
    weights are stored as FLOAT16 (~50% file size) and dequantized to FLOAT32 activations so
    CPU XNNPACK, GPU delegate, and Qualcomm/MediaTek NPU all execute without FP16-activation
    incompatibilities.
    """
    import flatbuffers
    from tensorflow.lite.python import schema_py_generated as schema

    raw = fp32_path.read_bytes()
    model = schema.ModelT.InitFromPackedBuf(raw, 0)

    # Locate or append DEQUANTIZE operator code
    dequant_opcode_idx = None
    for idx, oc in enumerate(model.operatorCodes):
        if oc.builtinCode == schema.BuiltinOperator.DEQUANTIZE or (
            oc.builtinCode == 0 and oc.deprecatedBuiltinCode == schema.BuiltinOperator.DEQUANTIZE
        ):
            dequant_opcode_idx = idx
            break
    if dequant_opcode_idx is None:
        oc = schema.OperatorCodeT()
        oc.deprecatedBuiltinCode = schema.BuiltinOperator.DEQUANTIZE
        oc.builtinCode = schema.BuiltinOperator.DEQUANTIZE
        oc.version = 2
        dequant_opcode_idx = len(model.operatorCodes)
        model.operatorCodes.append(oc)

    converted_tensors = 0
    for sg in model.subgraphs:
        io_indices = set(int(i) for i in (sg.inputs or [])) | set(int(i) for i in (sg.outputs or []))
        dequant_ops = []
        orig_tensor_count = len(sg.tensors)
        for t_idx in range(orig_tensor_count):
            if t_idx in io_indices:
                continue
            tensor = sg.tensors[t_idx]
            if tensor.type != schema.TensorType.FLOAT32:
                continue
            buf_idx = tensor.buffer
            if buf_idx <= 0 or buf_idx >= len(model.buffers):
                continue
            buf = model.buffers[buf_idx]
            if buf.data is None or len(buf.data) < MIN_FP16_WEIGHT_ELEMENTS * 4:
                continue

            arr_f32 = np.frombuffer(bytes(buf.data), dtype=np.float32)
            # Skip tensors with values outside safe FP16 range
            if np.any(np.abs(arr_f32) > 65000.0):
                continue
            arr_f16 = arr_f32.astype(np.float16)
            buf.data = np.frombuffer(arr_f16.tobytes(), dtype=np.uint8)

            # Create new FP16 constant tensor holding the compressed buffer
            fp16_tensor = schema.TensorT()
            fp16_tensor.shape = list(tensor.shape) if tensor.shape is not None else []
            fp16_tensor.type = schema.TensorType.FLOAT16
            fp16_tensor.buffer = buf_idx
            base_name = tensor.name.decode("utf-8") if isinstance(tensor.name, (bytes, bytearray)) else str(tensor.name)
            fp16_tensor.name = f"{base_name}_fp16".encode("utf-8")
            fp16_idx = len(sg.tensors)
            sg.tensors.append(fp16_tensor)

            # Original tensor becomes a runtime FP32 activation produced by DEQUANTIZE
            tensor.buffer = 0

            op = schema.OperatorT()
            op.opcodeIndex = dequant_opcode_idx
            op.inputs = [fp16_idx]
            op.outputs = [t_idx]
            dequant_ops.append(op)
            converted_tensors += 1

        if dequant_ops:
            sg.operators = dequant_ops + list(sg.operators)

    builder = flatbuffers.Builder(max(1024, len(raw) // 2))
    model_offset = model.Pack(builder)
    builder.Finish(model_offset, file_identifier=b"TFL3")
    fp16_path.parent.mkdir(parents=True, exist_ok=True)
    fp16_path.write_bytes(bytes(builder.Output()))
    return converted_tensors


def infer_target_spec(output_path: Path) -> tuple[str, int, int]:
    """Return (mode, height, width) from output filename."""
    name = output_path.name
    det_match = DET_PATTERN.search(name)
    if det_match:
        side = int(det_match.group(1))
        return ("det", side, side)
    rec_match = REC_PATTERN.search(name)
    if rec_match:
        width = int(rec_match.group(1))
        return ("rec", REC_HEIGHT, width)
    raise ValueError(
        f"Cannot infer target shape from output filename {name!r}; "
        "expected manga_det_<S>_fp16.tflite or manga_rec_<W>_fp16.tflite"
    )


def convert_one(source: Path, output: Path) -> dict:
    import onnx2tf
    import onnx2tf.onnx2tf as onnx2tf_mod
    import onnx2tf.utils.common_functions as onnx2tf_cf
    import tensorflow as tf

    def _deterministic_sample_images() -> np.ndarray:
        return np.random.default_rng(seed=42).uniform(0.0, 1.0, size=(20, 128, 128, 3)).astype(np.float32)

    onnx2tf_cf.download_test_image_data = _deterministic_sample_images
    onnx2tf_mod.download_test_image_data = _deterministic_sample_images

    mode, height, width = infer_target_spec(output)
    t0 = time.time()

    base_model = onnx.load(str(source))
    input_name = base_model.graph.input[0].name

    with tempfile.TemporaryDirectory(prefix=f"ppocrv6-{mode}-{width}-", ignore_cleanup_errors=True) as tmp_dir:
        work = Path(tmp_dir)
        slimmed = onnxslim.slim(
            base_model,
            input_shapes=[f"{input_name}:1,3,{height},{width}"],
        )
        onnx.checker.check_model(slimmed)
        ref_onnx = work / f"{mode}_{height}x{width}_ref.onnx"
        onnx.save(slimmed, str(ref_onnx))

        replace_erf_with_fp16_safe_poly(slimmed)
        onnx.checker.check_model(slimmed)
        static_onnx = work / f"{mode}_{height}x{width}_static.onnx"
        onnx.save(slimmed, str(static_onnx))

        tf_out_dir = work / "tf_out"
        convert_kwargs = dict(
            input_onnx_file_path=str(static_onnx),
            output_folder_path=str(tf_out_dir),
            output_integer_quantized_tflite=False,
            copy_onnx_input_output_names_to_tflite=True,
            not_use_onnxsim=True,
            non_verbose=True,
        )
        if "tflite_backend" in inspect.signature(onnx2tf_mod.convert).parameters:
            convert_kwargs["tflite_backend"] = "flatbuffer_direct"
        onnx2tf.convert(**convert_kwargs)

        fp32_candidates = sorted(tf_out_dir.glob("*float32.tflite"))
        if not fp32_candidates:
            raise FileNotFoundError(f"onnx2tf did not emit *float32.tflite in {tf_out_dir}")

        quantized_count = quantize_tflite_weights_fp16(fp32_candidates[0], output)

        # Ensure zero Flex / SELECT_TF_OPS operators for standalone LiteRT GPU/NPU/CPU
        tf_interp = tf.lite.Interpreter(model_path=str(output))
        flex_ops = [
            op["op_name"]
            for op in tf_interp._get_ops_details()
            if op["op_name"].startswith("Flex")
        ]
        del tf_interp
        if flex_ops:
            raise RuntimeError(f"Converted {output.name} contains prohibited Flex ops: {flex_ops}")

        # Numerical parity vs exact (unapproximated Erf) static ONNX FP32
        rng = np.random.default_rng(seed=60 + width)
        dummy_nchw = rng.uniform(-1.0, 1.0, size=(1, 3, height, width)).astype(np.float32)
        ort_sess = ort.InferenceSession(str(ref_onnx), providers=["CPUExecutionProvider"])
        onnx_out = ort_sess.run(None, {input_name: dummy_nchw})[0]
        del ort_sess

        interp = load_tflite_interpreter(output)
        interp.allocate_tensors()
        in_details = interp.get_input_details()
        out_details = interp.get_output_details()
        if len(in_details) != 1 or len(out_details) != 1:
            raise RuntimeError(
                f"Expected 1 input and 1 output in {output.name}, got {len(in_details)} and {len(out_details)}"
            )

        in_shape = tuple(int(x) for x in in_details[0]["shape"])
        if in_shape == (1, height, width, 3):
            tflite_in = np.transpose(dummy_nchw, (0, 2, 3, 1)).copy()
            layout = "NHWC"
        elif in_shape == (1, 3, height, width):
            tflite_in = dummy_nchw
            layout = "NCHW"
        else:
            raise RuntimeError(f"Unexpected LiteRT input shape for {output.name}: {in_shape}")

        interp.set_tensor(in_details[0]["index"], tflite_in)
        interp.invoke()
        tflite_out = interp.get_tensor(out_details[0]["index"]).copy()
        out_shape = tuple(int(x) for x in tflite_out.shape)
        del interp
        gc.collect()

        if tflite_out.size != onnx_out.size:
            raise RuntimeError(
                f"Output size mismatch for {output.name}: LiteRT={out_shape} vs ONNX={onnx_out.shape}"
            )

        flat_a = onnx_out.reshape(-1).astype(np.float64)
        flat_b = tflite_out.reshape(-1).astype(np.float64)
        cos_sim = float(np.dot(flat_a, flat_b) / (np.linalg.norm(flat_a) * np.linalg.norm(flat_b) + 1e-12))
        max_abs_diff = float(np.max(np.abs(flat_a - flat_b)))

        info = {
            "mode": mode,
            "file": output.name,
            "size_bytes": output.stat().st_size,
            "sha256": sha256_file(output),
            "fp16_tensors": quantized_count,
            "input_shape": list(in_shape),
            "input_layout": layout,
            "output_shape": list(out_shape),
            "cosine_similarity_vs_fp32": round(cos_sim, 6),
            "max_abs_diff_vs_fp32": round(max_abs_diff, 5),
            "elapsed_sec": round(time.time() - t0, 2),
        }
        if mode == "rec":
            onnx_top1 = np.argmax(onnx_out[0], axis=-1)
            tflite_top1 = np.argmax(tflite_out[0], axis=-1)
            info["top1_frame_agreement_vs_fp32"] = round(float(np.mean(onnx_top1 == tflite_top1)), 6)

        if cos_sim < 0.999:
            raise RuntimeError(f"Low cosine similarity for {output.name}: {cos_sim}")

        print(json.dumps(info), flush=True)
        return info


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True, help="Path to source ONNX (FP32)")
    parser.add_argument("--output", type=Path, required=True, help="Destination .tflite path")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    convert_one(args.source, args.output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
