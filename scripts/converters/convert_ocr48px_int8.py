#!/usr/bin/env python3
"""Quantize banned404/mit48pxctc-ocr-onnx (mit48pxctc_ocr.onnx) to dynamic QUInt8.

Strips redundant Identity wrappers around initializer weights (e.g. Identity_142
feeding /backbone/ConvNet/layer4/layer4.5/conv1/Conv) so ONNX Runtime's dynamic
quantizer converts all 58 Conv layers to ConvInteger cleanly and deterministically.
"""

from __future__ import annotations

import argparse
import sys
import tempfile
from pathlib import Path

import onnx
from onnxruntime.quantization import QuantType, quantize_dynamic


def parse_arguments() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True, help="path to mit48pxctc_ocr.onnx")
    parser.add_argument("--output", type=Path, required=True, help="path of the int8 .onnx to write")
    return parser.parse_args()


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


def main() -> int:
    args = parse_arguments()
    model = onnx.load(str(args.source))
    stripped = strip_initializer_identities(model)

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="ocr48px-quant-", dir=args.output.parent) as tmp_dir:
        cleaned_path = Path(tmp_dir) / "cleaned.onnx"
        onnx.save(model, str(cleaned_path))
        quantize_dynamic(
            model_input=str(cleaned_path),
            model_output=str(args.output),
            weight_type=QuantType.QUInt8,
        )

    print(
        f"stripped {stripped} initializer Identity nodes, quantized QUInt8 -> {args.output} "
        f"({args.output.stat().st_size} bytes)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
