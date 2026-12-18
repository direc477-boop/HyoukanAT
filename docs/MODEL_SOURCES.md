# Model Sources, Provisioning, and Licenses

This document inventories all 30 machine-learning model files defined in [scripts/models.manifest](../scripts/models.manifest) (26 included in the default APK build + 4 optional Fumeto translation assets excluded by default).

Model files are provisioned at build time by [scripts/fetch_models.py](../scripts/fetch_models.py) into `app/src/main/assets/models/` and verified by exact byte size and SHA-256. The source repository is not intended to commit binary model weights. See [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md) for full third-party asset and SDK notices.

---

## Provisioning

From the repository root:

```sh
python3 -m pip install -r scripts/converters/requirements.txt
python3 scripts/fetch_models.py
```

- **Default APK build (without Fumeto):** `.\gradlew.bat :app:assemblePreview` excludes `assets/models/fumeto/` automatically; users can download Fumeto on demand inside the app via `FumetoModelDownloader` (with SHA-256 verification).
- **Bundle Fumeto inside the APK:** pass `-PincludeFumeto=true` to Gradle.
- **Clean provisioned models:** `python3 scripts/fetch_models.py --clean` removes only files listed in `scripts/models.manifest`.
- All 26 default model entries (including the 4 LiteRT NPU/GPU `.tflite` assets hosted in the [`litert-npu-models-v1`](https://github.com/direc477-boop/HyoukanAT/releases/tag/litert-npu-models-v1) release) are fetched or converted automatically by `scripts/fetch_models.py` with full SHA-256 verification.

---

## Runtime Backends & Fallbacks

| Task | Primary Backend | Fallback Backend | Notes |
| --- | --- | --- | --- |
| **Text / Bubble Detection** | RT-DETR `detector-v4-s_int8.onnx` (CPU XNNPACK) + `DetectionFusion` | PaddleOCR Det + Bubble Segmenter | `QUALCOMM_QNN_GPU` is demoted to CPU XNNPACK to prevent numerical degradation. |
| **Panel Detection** | `panel_detector_fp16.tflite` (LiteRT NPU Qualcomm / MediaTek → GPU → CPU) | `manga_panel_detector_int8.onnx` (ONNX) | NPU disk cache enabled. |
| **Bubble Segmentation** | `bubble_segmenter_fp16.tflite` (LiteRT NPU Qualcomm / MediaTek → GPU → CPU) | `manga109_bubble_int8.onnx` (ONNX) | Produces `BubbleMaskRle` masks for oval text fitting & masked inpainting. |
| **OCR — Line Detection** | `manga_det_960_fp16.tflite` (LiteRT NPU → GPU → CPU) | `paddle-v6-small/det/inference.onnx` (ONNX CPU) | NPU disk cache enabled. |
| **OCR — Recognition** | `PP-OCRv6` LiteRT (5 width buckets), `MangaOCR` (JP priority), `MIT 48px CTC`, `ML Kit` | `paddle-v6-small/inference.onnx` (ONNX) | `MangaOCR` is prioritized for Japanese blocks. |
| **Inpainting** | `manga_lama_fused_fp16.tflite` / `aot_512_regen_gap_fp16.tflite` (LiteRT GPU) | Classical median diffusion / OpenCV Telea | Flat-bubble bypass avoids neural cost on solid-color bubbles. |
| **Colorization** | `manga_colorize_litert_npu_w8a8.tflite` (LiteRT NPU 512×768) | `manga_colorize_litert_w8a8.tflite` (GPU/CPU) → `manga_colorize_int8.onnx` (ONNX) | NPU disk cache enabled (~1.23 s/page on Snapdragon 7s Gen 2). |
| **Offline Translation (Optional)** | `fumeto/encoder.int8.onnx` + `decoder.int8.onnx` (ONNX) | Google Translate / ML Kit Translate | Downloaded on demand via `FumetoModelDownloader` unless `-PincludeFumeto=true`. |

---

## Complete Model Inventory (30 Manifest Entries)

### 1. Detection & Segmentation (5 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Upstream source | License / Status |
| --- | ---: | --- | --- | --- |
| `detection/detector-v4-s_int8.onnx` | 11,120,765 | `5fe9e4f576e49d4e7e8b0e029d6d3cdc252abd4694113e1cae120e62c931ea79` | [ogkalu/comic-text-and-bubble-detector](https://huggingface.co/ogkalu/comic-text-and-bubble-detector/resolve/16e8a622f91fabc6b5b65c96d32d1183f8843546/detector-v4-s_int8.onnx) | Apache-2.0 declared upstream. |
| `detection/manga_panel_detector_int8.onnx` | 2,849,991 | `d7dcc9efbc0908f388697c9f8128374fbde5a2598bd2896ee87473ea4ff9bba7` | [leoxs22/manga-panel-detector-yolo26n](https://huggingface.co/leoxs22/manga-panel-detector-yolo26n/resolve/40a2854663d537563cfb95c370288a84c6505b9a/manga_panel_detector_fp32.pt) (via `convert_panel_detector.py`) | **Treated as AGPL-3.0** (Ultralytics trained YOLO terms; HF card says Apache-2.0). |
| `detection/litert/panel_detector_fp16.tflite` | 4,930,376 | `0261045eeb252c65151f62c80f0c4b7db6e7447642184a279178b2d70bd99fd4` | [litert-npu-models-v1 release](https://github.com/direc477-boop/HyoukanAT/releases/download/litert-npu-models-v1/panel_detector_fp16.tflite) (from `leoxs22/manga-panel-detector-yolo26n`) | **Treated as AGPL-3.0** (same as ONNX derivative). |
| `segmentation/manga109_bubble_int8.onnx` | 3,347,784 | `a398f6482cbd9d8b2573763c91fbb858e3d4cd195b2c3be85c85f5802f9ddce9` | [huyvux3005/manga109-segmentation-bubble](https://huggingface.co/huyvux3005/manga109-segmentation-bubble/resolve/f9a4108c4955136a810e5e92207972f3fb3a65fd/best.pt) (via `convert_bubble_segmenter.py`) | **Unresolved:** HF card says Apache-2.0; Ultralytics AGPL-3.0 & Manga109 dataset terms unresolved. |
| `segmentation/litert/bubble_segmenter_fp16.tflite` | 5,848,228 | `2d922f5aabd1bec13d09f7aa6dfbdb661eea8c13e63ef8cf08d12b0e5767343f` | [litert-npu-models-v1 release](https://github.com/direc477-boop/HyoukanAT/releases/download/litert-npu-models-v1/bubble_segmenter_fp16.tflite) (from `huyvux3005/manga109-segmentation-bubble`) | **Unresolved:** same Ultralytics AGPL-3.0 & Manga109 status. |

### 2. Inpainting (2 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Upstream source | License / Status |
| --- | ---: | --- | --- | --- |
| `inpainting/manga_lama_fused_fp16.tflite` | 102,324,796 | `cb37f4edc40f7df953f6f599a2dbb467fc1654d99b4fc42758be1cac0252365f` | [TachiyomiATVibe inpainting-fp16-v1](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/inpainting-fp16-v1/manga_lama_fused_fp16.tflite) | **Unverified checkpoint grant** (upstream cards vary between Apache-2.0 and MIT without standalone license files). |
| `inpainting/aot_512_regen_gap_fp16.tflite` | 11,469,264 | `da17c1cb341d994d54ca5a88a02cf59ef129e2081bff879fa3136b391b2e0087` | [TachiyomiATVibe inpainting-fp16-v1](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/inpainting-fp16-v1/aot_512_regen_gap_fp16.tflite) | **Unverified checkpoint grant** (upstream card says MIT; `manga-image-translator` code is GPL-3.0). |

### 3. OCR — MangaOCR, MIT 48px CTC, and PP-OCRv6 (16 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Upstream source | License / Status |
| --- | ---: | --- | --- | --- |
| `ocr/encoder.onnx` | 17,070,003 | `d1fb455a07c1508cc56a4f4e15e2ed74aca9a4d78fd220ecc0ff39625d67e1b3` | [ogkalu/manga-ocr-mobile](https://huggingface.co/ogkalu/manga-ocr-mobile/resolve/aa0d7d3199f5843f8f5d743f85b44098c8e3ac98/encoder.onnx) | Apache-2.0 declared upstream (`kha-white/manga-ocr`). |
| `ocr/decoder_init.onnx` | 24,875,052 | `612f97e22848620fb36fcac611467689cb4213d91f2d84f6a19042ad57d475f1` | [ogkalu/manga-ocr-mobile](https://huggingface.co/ogkalu/manga-ocr-mobile/resolve/aa0d7d3199f5843f8f5d743f85b44098c8e3ac98/decoder_init.onnx) | Apache-2.0 declared upstream. |
| `ocr/decoder_step.onnx` | 22,776,797 | `a244b814a3a669190f9eae737960997633597cfa055fa186347e872bee834bc9` | [ogkalu/manga-ocr-mobile](https://huggingface.co/ogkalu/manga-ocr-mobile/resolve/aa0d7d3199f5843f8f5d743f85b44098c8e3ac98/decoder_step.onnx) | Apache-2.0 declared upstream. |
| `ocr/vocab.txt` | 37,193 | `879d9a69df070dbdf143f64bb3daf73d367741980f18a2f6d08a12e68a598a11` | [ogkalu/manga-ocr-mobile](https://huggingface.co/ogkalu/manga-ocr-mobile/resolve/aa0d7d3199f5843f8f5d743f85b44098c8e3ac98/vocab.txt) | Apache-2.0 declared upstream. |
| `ocr/ocr-48px-ctc/mit48pxctc_ocr_int8.onnx` | 44,968,094 | `d93b300ae032f1ee747db8322d7d6e5d05d15f7dc8c29f4d88fc9bc6cad9afa6` | [banned404/mit48pxctc-ocr-onnx](https://huggingface.co/banned404/mit48pxctc-ocr-onnx/resolve/main/mit48pxctc_ocr.onnx) (via `convert_ocr48px_int8.py`) | **Unverified checkpoint grant** (`manga-image-translator` code is GPL-3.0). |
| `ocr/ocr-48px-ctc/alphabet-all-v5.txt` | 95,997 | `c1295ae1962e69e35b5b225a0405d1f3432e368c9941d23bfd3acda12654da33` | [banned404/mit48pxctc-ocr-onnx](https://huggingface.co/banned404/mit48pxctc-ocr-onnx/resolve/main/alphabet-all-v5.txt) | Paired dictionary for MIT 48px CTC. |
| `ocr/paddle-v6-small/inference.onnx` | 10,632,516 | `bdb358216a4715494a7eab1932a2e10b340231320f846c21cb5d1f9df7c2df8c` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d090c421598eadd2e179ad62c29ff0767492072c/rec/manga_rec_v0.2_fp16.onnx) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/det/inference.onnx` | 962,358 | `8a76c2ccfc71ae68b2a812c00bf8ee917319cb737f7c6e035517c85074c779df` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d090c421598eadd2e179ad62c29ff0767492072c/det/manga_det_v0.2_fp16.onnx) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/PP-OCRv6_small_rec.txt` | 74,947 | `b5f2bfe2bdd9448429e3e82b51c789775d9b42f2403d082b00662eb77e401c5d` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d090c421598eadd2e179ad62c29ff0767492072c/ppocrv6_dict.txt) | Apache-2.0 (PaddleOCR). |
| `ocr/paddle-v6-small/litert/manga_det_960_fp16.tflite` | 945,516 | `b724fe2e1a854620f1e685f0988264cbd1e4953281c55c78f58ae96d69888aff` | [TachiyomiATVibe paddle-ocr-litert-v1](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/paddle-ocr-litert-v1/manga_det_960_fp16.tflite) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_160_fp16.tflite` | 10,619,924 | `31aa784492b265c6e887c41e37bfd0e4dba542184ab3498fbc61e587d8671bda` | [TachiyomiATVibe paddle-ocr-litert-v1](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/paddle-ocr-litert-v1/manga_rec_160_fp16.tflite) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_320_fp16.tflite` | 10,620,732 | `38c845de888421b3a017e510e7ae23ca36a61c5642d3906a010e6cbbe2926add` | [TachiyomiATVibe paddle-ocr-litert-v1](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/paddle-ocr-litert-v1/manga_rec_320_fp16.tflite) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_480_fp16.tflite` | 10,620,120 | `6ab850de89c4dd0865e728d8cb1974cfb08a712e21fa9d53fcea41d1bc48b0bb` | [TachiyomiATVibe paddle-ocr-litert-v1](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/paddle-ocr-litert-v1/manga_rec_480_fp16.tflite) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_640_fp16.tflite` | 10,620,684 | `a2667f577bf9259f89acdf73fac552e92341ea655b5f767a1dae94dedfe8bc15` | [TachiyomiATVibe paddle-ocr-litert-v1](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/paddle-ocr-litert-v1/manga_rec_640_fp16.tflite) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_1600_fp16.tflite` | 10,620,216 | `8200c7f97f0d63b321a29c737337b8a564540689e13f37bf041c983a7bc07e2d` | [TachiyomiATVibe paddle-ocr-litert-v1](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/paddle-ocr-litert-v1/manga_rec_1600_fp16.tflite) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/PP-OCRv6_small_rec.txt` | 74,947 | `b5f2bfe2bdd9448429e3e82b51c789775d9b42f2403d082b00662eb77e401c5d` | [TachiyomiATVibe paddle-ocr-litert-v1](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/paddle-ocr-litert-v1/PP-OCRv6_small_rec.txt) | Apache-2.0 (PaddleOCR). |

### 4. Colorization (3 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Upstream source | License / Status |
| --- | ---: | --- | --- | --- |
| `coloring/manga_colorize_int8.onnx` | 31,608,669 | `1b85c65679b0a1f151669808920d667668fb53965e0e77508b0edd04c5b3d2f6` | [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx) (via `convert_colorizer_int8.py`) | **Unverified checkpoint license.** |
| `coloring/manga_colorize_litert_w8a8.tflite` | 31,891,552 | `421ed4c88e865df4fa713fb31ad425b238a827f490fc25dc9a64905c24b43dc1` | [litert-npu-models-v1 release](https://github.com/direc477-boop/HyoukanAT/releases/download/litert-npu-models-v1/manga_colorize_litert_w8a8.tflite) (LiteRT W8A8) | **Unverified checkpoint license.** |
| `coloring/manga_colorize_litert_npu_w8a8.tflite` | 32,804,944 | `449d05686c82cfed54fc7254f31b93dac26031eb9a6a197c78178da16c47f7b8` | [litert-npu-models-v1 release](https://github.com/direc477-boop/HyoukanAT/releases/download/litert-npu-models-v1/manga_colorize_litert_npu_w8a8.tflite) (LiteRT NPU W8A8 512×768) | **Unverified checkpoint license.** |

### 5. Optional / On-Demand Translation — Fumeto (4 files, excluded from default APK)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Upstream source | License / Status |
| --- | ---: | --- | --- | --- |
| `fumeto/encoder.int8.onnx` | 358,353,978 | `55f914d801a3b5259b5ce556017dc2ba8a8d692fb8d6d6005d7dbed6c1387c0e` | [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator/resolve/d30bf6fc9a8656e80800d5362e7bcb2b9199f6b2/int8/encoder.int8.onnx) | Check upstream HF model card terms. |
| `fumeto/decoder.int8.onnx` | 90,095,234 | `f49ca242e7bf58d32a8603c834c7763653df74b9c2babc51f30112ea23034bbf` | [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator/resolve/d30bf6fc9a8656e80800d5362e7bcb2b9199f6b2/int8/decoder.int8.onnx) | Check upstream HF model card terms. |
| `fumeto/enc-vocab.tsv` | 3,026,545 | `5f4df73aae37f9e330d028fc48f3a3574189d9699b043fca8859c610b3e107ed` | [tokenizer.json](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator/resolve/d30bf6fc9a8656e80800d5362e7bcb2b9199f6b2/int8/tokenizer/tokenizer.json) (via `extract_unigram_vocab.py`) | Derived from Fumeto tokenizer. |
| `fumeto/spm-pieces.txt` | 167,232 | `88c9bdf70758536dea94450ae14aaa2ab79197b0813095c02d9179c02bc67c5a` | [decoder-spm.model](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator/resolve/d30bf6fc9a8656e80800d5362e7bcb2b9199f6b2/int8/tokenizer/decoder-spm.model) (via `extract_spm_pieces.py`) | Derived from Fumeto tokenizer. |

---

## Conversion Scripts

Local conversion scripts live under `scripts/converters/` with pinned dependencies in [scripts/converters/requirements.txt](../scripts/converters/requirements.txt):

- `convert_panel_detector.py` — 640×640 ONNX export + dynamic INT8 quantization + `[1, 8400, 6]` transpose for `manga_panel_detector_int8.onnx`.
- `convert_bubble_segmenter.py` — 640×640 ONNX export + dynamic INT8 quantization for `manga109_bubble_int8.onnx`.
- `convert_colorizer_int8.py` — INT8 quantization of `manga-colorize-fp16.onnx` using calibration pages in `scripts/converters/assets/colorizer_calib/`.
- `convert_ocr48px_int8.py` — strips redundant initializer `Identity` wrappers from `mit48pxctc_ocr.onnx` and applies dynamic `QUInt8` quantization for `mit48pxctc_ocr_int8.onnx`.
- `extract_unigram_vocab.py` / `extract_spm_pieces.py` — extracts Fumeto encoder/decoder vocabulary files from Hugging Face tokenizer artifacts.

---

## License Notes

- Model-card declarations above are recorded as upstream metadata, not as independent legal determinations.
- Before distributing prebuilt APKs publicly, verify redistribution rights for all non-Apache-2.0 / unverified checkpoints (especially YOLO AGPL-3.0, Manga109, LaMa, AOT, MIT-48px, and Manga Colorization v2) or move them to on-demand user download from their respective upstream sources.
