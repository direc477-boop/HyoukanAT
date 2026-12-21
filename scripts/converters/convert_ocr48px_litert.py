#!/usr/bin/env python3
"""Convert banned404/mit48pxctc-ocr-onnx (mit48pxctc_ocr.onnx) to static-width LiteRT FP16 models.

Pipeline per width bucket W:
1. Strip redundant Identity wrappers around initializer weights.
2. Prune unused `color_values` output head so only `char_logits` remains (1 input, 1 output).
3. Fold static input shape `[1, 3, 48, W]` with `onnxslim`, eliminating dynamic `Shape`/`Gather`/
   positional-encoding subgraph nodes for NPU/GPU compatibility.
4. Convert static ONNX to NHWC `[1, 48, W, 3]` FP16 `.tflite` via `onnx2tf`.
5. Validate tensor shapes and numerical parity (cosine similarity & argmax agreement) vs ONNX FP32.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import tempfile
import time
from pathlib import Path

os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
os.environ.setdefault("TF_ENABLE_ONEDNN_OPTS", "0")

import numpy as np
import onnx
import onnxruntime as ort
import onnxslim


DEFAULT_WIDTHS = (192, 384, 768, 1536)
TARGET_HEIGHT = 48


def strip_initializer_identities(model: onnx.ModelProto) -> int:
    init_names = {init.name for init in model.graph.initializer}
    remap: dict[str, str] = {}
    keep_nodes = []
    for node in model.graph.node:
        if (
            node.op_type == "Identity"
            and len(node.input) == 1
            and len(node.output) == 1
            and node.input[0] in init_names
        ):
            remap[node.output[0]] = node.input[0]
        else:
            keep_nodes.append(node)
    if not remap:
        return 0
    for node in keep_nodes:
        for idx, inp in enumerate(node.input):
            if inp in remap:
                node.input[idx] = remap[inp]
    del model.graph.node[:]
    model.graph.node.extend(keep_nodes)
    return len(remap)


def keep_only_char_logits_output(model: onnx.ModelProto) -> None:
    char_outputs = [out for out in model.graph.output if out.name == "char_logits"]
    if not char_outputs:
        char_outputs = [model.graph.output[0]]
    del model.graph.output[:]
    model.graph.output.extend(char_outputs)


def replace_erf_with_fp16_safe_tanh(model: onnx.ModelProto) -> int:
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


def convert_bucket(
    base_onnx_bytes: bytes,
    width: int,
    output_dir: Path,
    work_root: Path,
) -> dict:
    import onnx2tf
    import onnx2tf.onnx2tf as onnx2tf_mod
    import onnx2tf.utils.common_functions as onnx2tf_cf

    def _deterministic_sample_images() -> np.ndarray:
        return np.random.default_rng(seed=42).uniform(0.0, 1.0, size=(20, 128, 128, 3)).astype(np.float32)

    onnx2tf_cf.download_test_image_data = _deterministic_sample_images
    onnx2tf_mod.download_test_image_data = _deterministic_sample_images

    t0 = time.time()
    bucket_work = work_root / f"w{width}"
    bucket_work.mkdir(parents=True, exist_ok=True)

    model = onnx.ModelProto.FromString(base_onnx_bytes)
    keep_only_char_logits_output(model)
    slimmed = onnxslim.slim(model, input_shapes=[f"image:1,3,{TARGET_HEIGHT},{width}"])
    keep_only_char_logits_output(slimmed)
    onnx.checker.check_model(slimmed)

    ref_onnx_path = bucket_work / f"mit48pxctc_{width}_ref_fp32.onnx"
    onnx.save(slimmed, str(ref_onnx_path))

    replaced_erf = replace_erf_with_fp16_safe_tanh(slimmed)
    onnx.checker.check_model(slimmed)
    static_onnx_path = bucket_work / f"mit48pxctc_{width}_static.onnx"
    onnx.save(slimmed, str(static_onnx_path))

    tf_out_dir = bucket_work / "tf_out"
    onnx2tf.convert(
        input_onnx_file_path=str(static_onnx_path),
        output_folder_path=str(tf_out_dir),
        output_integer_quantized_tflite=False,
        copy_onnx_input_output_names_to_tflite=True,
        not_use_onnxsim=True,
        non_verbose=True,
    )

    fp16_candidates = sorted(tf_out_dir.glob("*float16.tflite"))
    if not fp16_candidates:
        raise FileNotFoundError(f"onnx2tf did not emit a *float16.tflite file in {tf_out_dir}")

    dest_path = output_dir / f"mit48pxctc_{width}_fp16.tflite"
    output_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(fp16_candidates[0], dest_path)

    # Assert zero Flex / SELECT_TF_OPS operators so standard LiteRT GPU/NPU/CPU works standalone
    import tensorflow as tf

    tf_interp = tf.lite.Interpreter(model_path=str(dest_path))
    flex_ops = [
        op["op_name"]
        for op in tf_interp._get_ops_details()
        if op["op_name"].startswith("Flex")
    ]
    if flex_ops:
        raise RuntimeError(f"Converted {dest_path.name} contains prohibited Flex ops: {flex_ops}")

    # Validate shapes and numerical parity against exact (unapproximated Erf) static ONNX FP32
    rng = np.random.default_rng(seed=48 + width)
    dummy_nchw = rng.uniform(-1.0, 1.0, size=(1, 3, TARGET_HEIGHT, width)).astype(np.float32)

    ort_sess = ort.InferenceSession(str(ref_onnx_path), providers=["CPUExecutionProvider"])
    onnx_logits = ort_sess.run(None, {"image": dummy_nchw})[0]

    interp = load_tflite_interpreter(dest_path)
    interp.allocate_tensors()
    in_details = interp.get_input_details()
    out_details = interp.get_output_details()
    if len(in_details) != 1 or len(out_details) != 1:
        raise RuntimeError(
            f"Expected 1 input and 1 output in {dest_path.name}, got {len(in_details)} and {len(out_details)}"
        )

    in_shape = tuple(int(x) for x in in_details[0]["shape"])
    if in_shape == (1, TARGET_HEIGHT, width, 3):
        tflite_in = np.transpose(dummy_nchw, (0, 2, 3, 1)).copy()
        layout = "NHWC"
    elif in_shape == (1, 3, TARGET_HEIGHT, width):
        tflite_in = dummy_nchw
        layout = "NCHW"
    else:
        raise RuntimeError(f"Unexpected LiteRT input shape for width {width}: {in_shape}")

    interp.set_tensor(in_details[0]["index"], tflite_in)
    interp.invoke()
    tflite_logits = interp.get_tensor(out_details[0]["index"])
    out_shape = tuple(int(x) for x in tflite_logits.shape)

    if out_shape != tuple(onnx_logits.shape):
        raise RuntimeError(
            f"Output shape mismatch for width {width}: LiteRT={out_shape} vs ONNX={onnx_logits.shape}"
        )

    flat_a = onnx_logits.reshape(-1).astype(np.float64)
    flat_b = tflite_logits.reshape(-1).astype(np.float64)
    cos_sim = float(np.dot(flat_a, flat_b) / (np.linalg.norm(flat_a) * np.linalg.norm(flat_b) + 1e-12))
    max_abs_diff = float(np.max(np.abs(flat_a - flat_b)))
    onnx_top1 = np.argmax(onnx_logits[0], axis=-1)
    tflite_top1 = np.argmax(tflite_logits[0], axis=-1)
    top1_agreement = float(np.mean(onnx_top1 == tflite_top1))

    elapsed = time.time() - t0
    info = {
        "width": width,
        "file": dest_path.name,
        "size_bytes": dest_path.stat().st_size,
        "sha256": sha256_file(dest_path),
        "input_shape": list(in_shape),
        "input_layout": layout,
        "output_shape": list(out_shape),
        "time_steps": int(out_shape[1]),
        "vocab_size": int(out_shape[2]),
        "cosine_similarity_vs_fp32": round(cos_sim, 6),
        "max_abs_diff_vs_fp32": round(max_abs_diff, 5),
        "top1_frame_agreement_vs_fp32": round(top1_agreement, 6),
        "elapsed_sec": round(elapsed, 2),
    }
    print(json.dumps(info), flush=True)
    return info


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True, help="Path to mit48pxctc_ocr.onnx (FP32)")
    parser.add_argument("--output-dir", type=Path, required=True, help="Directory for mit48pxctc_<W>_fp16.tflite")
    parser.add_argument(
        "--widths",
        type=str,
        default=",".join(str(w) for w in DEFAULT_WIDTHS),
        help="Comma-separated static width buckets (default: 192,384,768,1536)",
    )
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    widths = [int(x.strip()) for x in args.widths.split(",") if x.strip()]
    if not widths or any(w <= 0 or w % 4 != 0 for w in widths):
        raise ValueError(f"Invalid widths (must be positive multiples of 4): {widths}")

    base_model = onnx.load(str(args.source))
    stripped = strip_initializer_identities(base_model)
    keep_only_char_logits_output(base_model)
    base_bytes = base_model.SerializeToString()
    print(f"Loaded {args.source.name}: stripped {stripped} Identity nodes; converting widths={widths}", flush=True)

    results = []
    args.output_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="ocr48px-litert-") as tmp_dir:
        work_root = Path(tmp_dir)
        for width in widths:
            results.append(convert_bucket(base_bytes, width, args.output_dir, work_root))

    report_path = args.output_dir / "conversion_report.json"
    report_path.write_text(json.dumps({"buckets": results}, indent=2), encoding="utf-8")
    print(f"Wrote conversion report to {report_path}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
