#!/usr/bin/env python3
"""Extract generic Qualcomm AI Hub QuickSRNetLarge archives (.zip) into standalone assets.

- For TFLite archives (`quicksrnetlarge-tflite-*.zip`): extracts `quicksrnetlarge.tflite`.
- For ONNX archives (`quicksrnetlarge-onnx-*.zip`): loads `quicksrnetlarge.onnx` with its
  external `quicksrnetlarge.data` tensor file and saves a single self-contained `.onnx`.
"""

from __future__ import annotations

import argparse
import shutil
import tempfile
import zipfile
from pathlib import Path


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True, help="Path to QuickSRNetLarge .zip archive")
    parser.add_argument("--output", type=Path, required=True, help="Output .tflite or .onnx file path")
    args = parser.parse_args()

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="quicksrnet-extract-") as tmp_dir:
        tmp_root = Path(tmp_dir)
        with zipfile.ZipFile(args.source, "r") as zf:
            zf.extractall(tmp_root)

        tflite_files = sorted(tmp_root.rglob("*.tflite"))
        if tflite_files:
            shutil.copy2(tflite_files[0], args.output)
            return 0

        onnx_files = sorted(tmp_root.rglob("*.onnx"))
        if onnx_files:
            import onnx

            model = onnx.load(str(onnx_files[0]), load_external_data=True)
            onnx.save_model(model, str(args.output), save_as_external_data=False)
            return 0

    raise FileNotFoundError(f"No .tflite or .onnx found inside {args.source}")


if __name__ == "__main__":
    raise SystemExit(main())
