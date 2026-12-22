#!/usr/bin/env python3
"""Deterministically convert upscaling models (.pth / .onnx / .zip) to clean FP32 ONNX.

Supported upstream formats:
- Direct `.onnx` or `.zip` archive containing an `.onnx` (e.g. 2x_ModernSpanimationV1 ONNX.zip).
- PyTorch `.pth` or `.zip` containing a `SRVGGNetCompact` `.pth` (e.g. 2x_AnimeJaNai_HD_V3_Compact,
  RealESRGANv2-animevideo-xsx2, realesr-animevideov3).

Architecture parameters (`num_in_ch`, `num_out_ch`, `num_feat`, `num_conv`, `upscale`) are
inferred directly from the `state_dict` tensors so no external `basicsr`/`spandrel` package
is required in CI.
"""

from __future__ import annotations

import argparse
import io
import math
import zipfile
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import onnxslim
import torch
import torch.nn as nn
import torch.nn.functional as F


TILE_SIDE = 128


class SRVGGNetCompact(nn.Module):
    """Compact VGG-style super-resolution network (Real-ESRGAN Compact / AnimeJaNai Compact)."""

    def __init__(
        self,
        num_in_ch: int = 3,
        num_out_ch: int = 3,
        num_feat: int = 64,
        num_conv: int = 16,
        upscale: int = 2,
    ) -> None:
        super().__init__()
        self.upscale = upscale
        self.body = nn.ModuleList()
        self.body.append(nn.Conv2d(num_in_ch, num_feat, 3, 1, 1))
        self.body.append(nn.PReLU(num_parameters=num_feat))
        for _ in range(num_conv):
            self.body.append(nn.Conv2d(num_feat, num_feat, 3, 1, 1))
            self.body.append(nn.PReLU(num_parameters=num_feat))
        self.body.append(nn.Conv2d(num_feat, num_out_ch * upscale * upscale, 3, 1, 1))
        self.upsampler = nn.PixelShuffle(upscale)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        out = x
        for layer in self.body:
            out = layer(out)
        out = self.upsampler(out)
        base = F.interpolate(x, scale_factor=self.upscale, mode="nearest")
        return out + base


def _extract_state_dict(checkpoint: object) -> dict[str, torch.Tensor]:
    if isinstance(checkpoint, dict):
        for key in ("params_ema", "params", "state_dict", "model"):
            if key in checkpoint and isinstance(checkpoint[key], dict):
                return checkpoint[key]
        if all(isinstance(v, torch.Tensor) for v in checkpoint.values()):
            return checkpoint
    raise ValueError("Unsupported PyTorch checkpoint structure for SRVGGNetCompact")


def _build_srvgg_from_state_dict(state_dict: dict[str, torch.Tensor]) -> SRVGGNetCompact:
    cleaned = {k.removeprefix("module."): v for k, v in state_dict.items()}
    if "body.0.weight" not in cleaned:
        raise ValueError(f"Expected SRVGGNetCompact key 'body.0.weight', found: {list(cleaned.keys())[:6]}")

    conv_indices = sorted(
        int(k.split(".")[1])
        for k in cleaned
        if k.startswith("body.") and k.endswith(".weight") and cleaned[k].ndim == 4
    )
    first_w = cleaned[f"body.{conv_indices[0]}.weight"]
    last_w = cleaned[f"body.{conv_indices[-1]}.weight"]

    num_feat = int(first_w.shape[0])
    num_in_ch = int(first_w.shape[1])
    num_out_ch = num_in_ch
    out_ch_sq = int(last_w.shape[0])
    upscale = int(round(math.sqrt(out_ch_sq / num_out_ch)))
    if num_out_ch * upscale * upscale != out_ch_sq:
        raise ValueError(f"Cannot infer integer upscale from last conv out_channels={out_ch_sq}")
    num_conv = len(conv_indices) - 2

    model = SRVGGNetCompact(
        num_in_ch=num_in_ch,
        num_out_ch=num_out_ch,
        num_feat=num_feat,
        num_conv=num_conv,
        upscale=upscale,
    )
    model.load_state_dict(cleaned, strict=True)
    model.eval()
    return model


def _pick_zip_member(zf: zipfile.ZipFile, output_stem: str) -> str:
    names = [n for n in zf.namelist() if not n.endswith("/")]
    onnx_files = [n for n in names if n.lower().endswith(".onnx")]
    if onnx_files:
        # Prefer fp32 ONNX over fp16/bf16 for broad CPU XNNPACK compatibility
        fp32 = [n for n in onnx_files if "fp32" in n.lower()]
        if fp32:
            return sorted(fp32)[0]
        non_fp16 = [n for n in onnx_files if "fp16" not in n.lower() and "bf16" not in n.lower()]
        if non_fp16:
            return sorted(non_fp16)[0]
        return sorted(onnx_files)[0]

    pth_files = [n for n in names if n.lower().endswith(".pth")]
    if pth_files:
        # Prefer exact "Compact" (excluding UltraCompact/SuperUltraCompact) when output mentions compact
        if "compact" in output_stem.lower() and "ultra" not in output_stem.lower():
            exact = [
                n for n in pth_files
                if "compact" in n.lower() and "ultra" not in n.lower()
            ]
            if exact:
                return sorted(exact)[0]
        return sorted(pth_files)[0]

    raise ValueError(f"No .onnx or .pth model found inside archive: {names}")


def _canonicalize_and_save_onnx(model: onnx.ModelProto, output_path: Path) -> None:
    model = onnxslim.slim(model)
    onnx.checker.check_model(model)

    # Verify with ONNX Runtime on a deterministic dummy tile
    output_path.parent.mkdir(parents=True, exist_ok=True)
    onnx.save(model, str(output_path))

    sess = ort.InferenceSession(str(output_path), providers=["CPUExecutionProvider"])
    inp = sess.get_inputs()[0]
    rng = np.random.default_rng(42)
    sample = rng.random((1, 3, TILE_SIDE, TILE_SIDE), dtype=np.float32)
    out = sess.run(None, {inp.name: sample})[0]
    if out.ndim != 4 or out.shape[1] != 3 or out.shape[2] != out.shape[3]:
        raise RuntimeError(f"Unexpected ONNX output shape: {out.shape}")
    scale = out.shape[2] // TILE_SIDE
    if scale not in (2, 4):
        raise RuntimeError(f"Unexpected upscaling factor {scale} from output shape {out.shape}")
    print(f"Verified ONNX {output_path.name}: scale={scale}x, in={inp.name}, out_shape={out.shape}")


def _export_pth_bytes_to_onnx(pth_bytes: bytes, output_path: Path) -> None:
    torch.manual_seed(0)
    checkpoint = torch.load(io.BytesIO(pth_bytes), map_location="cpu", weights_only=True)
    state_dict = _extract_state_dict(checkpoint)
    model = _build_srvgg_from_state_dict(state_dict)

    dummy = torch.zeros((1, 3, TILE_SIDE, TILE_SIDE), dtype=torch.float32)
    buf = io.BytesIO()
    torch.onnx.export(
        model,
        dummy,
        buf,
        opset_version=17,
        input_names=["input"],
        output_names=["output"],
        dynamic_axes={"input": {2: "height", 3: "width"}, "output": {2: "out_height", 3: "out_width"}},
        do_constant_folding=True,
        dynamo=False,
    )
    onnx_model = onnx.load_from_string(buf.getvalue())
    _canonicalize_and_save_onnx(onnx_model, output_path)

    # Parity check against PyTorch
    with torch.no_grad():
        rng = np.random.default_rng(123)
        sample_np = rng.random((1, 3, TILE_SIDE, TILE_SIDE), dtype=np.float32)
        pt_out = model(torch.from_numpy(sample_np)).numpy()
    sess = ort.InferenceSession(str(output_path), providers=["CPUExecutionProvider"])
    ort_out = sess.run(None, {sess.get_inputs()[0].name: sample_np})[0]
    max_diff = float(np.max(np.abs(pt_out - ort_out)))
    if max_diff > 1e-3:
        raise RuntimeError(f"ONNX/PyTorch parity failed: max_abs_diff={max_diff}")
    print(f"Parity OK for {output_path.name}: max_abs_diff={max_diff:.2e}")


def convert(source: Path, output: Path) -> None:
    suffix = source.suffix.lower()
    if suffix == ".zip":
        with zipfile.ZipFile(source, "r") as zf:
            member = _pick_zip_member(zf, output.stem)
            print(f"Selected archive member: {member}")
            raw = zf.read(member)
            if member.lower().endswith(".onnx"):
                onnx_model = onnx.load_from_string(raw)
                _canonicalize_and_save_onnx(onnx_model, output)
            else:
                _export_pth_bytes_to_onnx(raw, output)
    elif suffix == ".onnx":
        onnx_model = onnx.load(str(source))
        _canonicalize_and_save_onnx(onnx_model, output)
    elif suffix == ".pth":
        _export_pth_bytes_to_onnx(source.read_bytes(), output)
    else:
        raise ValueError(f"Unsupported source extension: {source}")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    convert(args.source, args.output)
    print(f"Wrote {args.output} ({args.output.stat().st_size} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
