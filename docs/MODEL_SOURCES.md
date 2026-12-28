# Model Sources, Provisioning, and Licenses

This document inventories all 46 machine-learning model files defined in [scripts/models.manifest](../scripts/models.manifest) (42 included in the default APK build + 4 optional Fumeto translation assets excluded by default).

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
- All 42 default model entries (including CharSpot v2 Small/Nano OCR, the LiteRT NPU/GPU `.tflite` assets, FFDNet denoising models, and 6 super-resolution upscalers with generic W8A8/W8A16 LiteRT NPU acceleration) are fetched or converted automatically by `scripts/fetch_models.py` with full SHA-256 verification.

---

## Runtime Backends & Fallbacks

| Task | Primary Backend | Fallback Backend | Notes |
| --- | --- | --- | --- |
| **Text / Bubble Detection** | RT-DETR `detector-v4-s_int8.onnx` (CPU XNNPACK) + `DetectionFusion` | PaddleOCR Det + Bubble Segmenter | `QUALCOMM_QNN_GPU` is demoted to CPU XNNPACK to prevent numerical degradation. |
| **Panel Detection** | `panel_detector_fp16.tflite` (LiteRT NPU Qualcomm / MediaTek → GPU → CPU) | `manga_panel_detector_int8.onnx` (ONNX) | NPU disk cache enabled. |
| **Bubble Segmentation** | `bubble_segmenter_fp16.tflite` (LiteRT NPU Qualcomm / MediaTek → GPU → CPU) | `manga109_bubble_int8.onnx` (ONNX) | Produces `BubbleMaskRle` masks for oval text fitting & masked inpainting. |
| **OCR — Line Detection** | `manga_det_960_fp16.tflite` (LiteRT NPU → GPU → CPU) | `paddle-v6-small/det/inference.onnx` (ONNX CPU) | NPU disk cache enabled. |
| **OCR — Recognition** | `CharSpot v2 Small/Nano` (JP default), `PP-OCRv6` v0.3 LiteRT (ZH default, 5 width buckets), `MIT 48px CTC`, `ML Kit` | `paddle-v6-small/inference.onnx` (ONNX) | `CharSpot v2 Small` (`model_fast.onnx`, Apache-2.0) is the default for Japanese; `PP-OCRv6` v0.3 (19,053 symbols) is the default for Chinese. |
| **Inpainting** | `manga_lama_fused_fp16.tflite` / `aot_512_regen_gap_fp16.tflite` (LiteRT GPU) | Classical median diffusion / OpenCV Telea | Flat-bubble bypass avoids neural cost on solid-color bubbles. |
| **Colorization** | `manga_colorize_litert_fp16.tflite` (LiteRT GPU FP16, >50 dB, default) / `manga_colorize_litert_npu_w8a16.tflite` (LiteRT NPU W8A16) | `manga_colorize_litert_w8a8.tflite` (LiteRT CPU W8) | Native NHWC, upstream-aligned unconditioned default + signed `[-1, 1]` hints, 78% CIELAB `L*` relighting, sky-safe white bubble protection, wide-spread tiling, and 8 MP Guided Joint-Bilateral AGSL combine. |
| **Pre-Colorization Denoising (FFDNet)** | `ffdnet_512_w8a8.tflite` (LiteRT NPU 512×512 W8A8 UINT8, ~0.53 s/page) | `ffdnet_512_fp16.tflite` (LiteRT GPU) → `ffdnet_fp16.onnx` (ONNX CPU) | Enabled by default on GPU/NPU tiers (`sigma=25`, exact `INTER_AREA <= 1200 px` box downscale) prior to colorization. |
| **Super-Resolution Upscaling (2× / 4×)** | Generic `*_w8a8.tflite` (LiteRT NPU 128×128 tiles, UINT8 I/O) | Bundled `*.onnx` FP32 (ONNX CPU XNNPACK) | All 6 upscalers (`QuickSRNetLarge 4×`, `AnimeJaNai 2×`, `Ani4K 2×`, `SPAN 2×`, `RealESRGAN 2×/4×`) support universal Qualcomm/MediaTek JIT NPU (~1.78 s/page on `QuickSRNetLarge W8A8`). |
| **Offline Translation (Optional)** | `fumeto/encoder.int8.onnx` + `decoder.int8.onnx` (ONNX) | Google Translate / ML Kit Translate | Downloaded on demand via `FumetoModelDownloader` unless `-PincludeFumeto=true`. |

---

## Complete Model Inventory (46 Manifest Entries)

### 1. Detection & Segmentation (5 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Original model & upstream weight source | License / Status |
| --- | ---: | --- | --- | --- |
| `detection/detector-v4-s_int8.onnx` | 11,120,765 | `5fe9e4f576e49d4e7e8b0e029d6d3cdc252abd4694113e1cae120e62c931ea79` | Original: [ogkalu/comic-text-and-bubble-detector](https://huggingface.co/ogkalu/comic-text-and-bubble-detector) ([RT-DETR](https://github.com/lyuwenyu/RT-DETR)) · [pinned weight](https://huggingface.co/ogkalu/comic-text-and-bubble-detector/resolve/16e8a622f91fabc6b5b65c96d32d1183f8843546/detector-v4-s_int8.onnx) | Apache-2.0 declared upstream. |
| `detection/manga_panel_detector_int8.onnx` | 2,849,991 | `d7dcc9efbc0908f388697c9f8128374fbde5a2598bd2896ee87473ea4ff9bba7` | Original: [leoxs22/manga-panel-detector-yolo26n](https://huggingface.co/leoxs22/manga-panel-detector-yolo26n) ([Ultralytics YOLO](https://github.com/ultralytics/ultralytics)) · [pinned `.pt`](https://huggingface.co/leoxs22/manga-panel-detector-yolo26n/resolve/40a2854663d537563cfb95c370288a84c6505b9a/manga_panel_detector_fp32.pt) (via `convert_panel_detector.py`) | **Treated as AGPL-3.0** (Ultralytics trained YOLO terms; HF card says Apache-2.0). |
| `detection/litert/panel_detector_fp16.tflite` | 4,930,376 | `0261045eeb252c65151f62c80f0c4b7db6e7447642184a279178b2d70bd99fd4` | Original: [leoxs22/manga-panel-detector-yolo26n](https://huggingface.co/leoxs22/manga-panel-detector-yolo26n) · [LiteRT FP16 asset](https://github.com/direc477-boop/HyoukanAT/releases/download/litert-npu-models-v1/panel_detector_fp16.tflite) | **Treated as AGPL-3.0** (same as ONNX derivative). |
| `segmentation/manga109_bubble_int8.onnx` | 3,347,784 | `a398f6482cbd9d8b2573763c91fbb858e3d4cd195b2c3be85c85f5802f9ddce9` | Original: [huyvux3005/manga109-segmentation-bubble](https://huggingface.co/huyvux3005/manga109-segmentation-bubble) ([Ultralytics YOLO11-seg](https://github.com/ultralytics/ultralytics) · [Manga109](http://www.manga109.org/)) · [pinned `.pt`](https://huggingface.co/huyvux3005/manga109-segmentation-bubble/resolve/f9a4108c4955136a810e5e92207972f3fb3a65fd/best.pt) (via `convert_bubble_segmenter.py`) | **Unresolved:** HF card says Apache-2.0; Ultralytics AGPL-3.0 & Manga109 dataset terms unresolved. |
| `segmentation/litert/bubble_segmenter_fp16.tflite` | 5,848,228 | `2d922f5aabd1bec13d09f7aa6dfbdb661eea8c13e63ef8cf08d12b0e5767343f` | Original: [huyvux3005/manga109-segmentation-bubble](https://huggingface.co/huyvux3005/manga109-segmentation-bubble) · [LiteRT FP16 asset](https://github.com/direc477-boop/HyoukanAT/releases/download/litert-npu-models-v1/bubble_segmenter_fp16.tflite) | **Unresolved:** same Ultralytics AGPL-3.0 & Manga109 status. |

### 2. Inpainting (2 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Original model & upstream weight source | License / Status |
| --- | ---: | --- | --- | --- |
| `inpainting/manga_lama_fused_fp16.tflite` | 102,324,796 | `cb37f4edc40f7df953f6f599a2dbb467fc1654d99b4fc42758be1cac0252365f` | Original: [advimman/lama](https://github.com/advimman/lama) & [zyddnys/manga-image-translator (`lama_mpe`)](https://github.com/zyddnys/manga-image-translator) · [TachiyomiATVibe FP16 export](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/inpainting-fp16-v1/manga_lama_fused_fp16.tflite) | **Unverified checkpoint grant** (upstream cards vary between Apache-2.0 and MIT without standalone license files). |
| `inpainting/aot_512_regen_gap_fp16.tflite` | 11,469,264 | `da17c1cb341d994d54ca5a88a02cf59ef129e2081bff879fa3136b391b2e0087` | Original: [researchmm/AOT-GAN-for-Inpainting](https://github.com/researchmm/AOT-GAN-for-Inpainting) & [zyddnys/manga-image-translator (`inpainting.ckpt`)](https://github.com/zyddnys/manga-image-translator) · [TachiyomiATVibe FP16 export](https://github.com/KimreneOuk/TachiyomiATVibe/releases/download/inpainting-fp16-v1/aot_512_regen_gap_fp16.tflite) | **Unverified checkpoint grant** (upstream card says MIT; `manga-image-translator` code is GPL-3.0). |

### 3. OCR — CharSpot v2, MIT 48px CTC, and PP-OCRv6 (15 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Original model & upstream weight source | License / Status |
| --- | ---: | --- | --- | --- |
| `ocr/charspot-v2/charspot_v2_small.onnx` | 41,860,935 | `8b1c47c01ae7bdf3504f358a3e170b69bb1a7e2d93e7374391d7d71b8ac112c0` | Original: [muscgab/manga-ocr-charspot](https://github.com/muscgab/manga-ocr-charspot) · [muscgab/manga-ocr-charspot-v2-small (`model_fast.onnx`)](https://huggingface.co/muscgab/manga-ocr-charspot-v2-small/resolve/5ff97a1180b7ba5f3d69ebdb61b145b4be9765f6/model_fast.onnx) | Apache-2.0 declared upstream. |
| `ocr/charspot-v2/charspot_v2_nano.onnx` | 7,821,230 | `32517d96e431a46f666a9ce57a7f183ebf3bbdd6f6f78eda414db06a32b7e3e8` | Original: [muscgab/manga-ocr-charspot](https://github.com/muscgab/manga-ocr-charspot) · [muscgab/manga-ocr-charspot-v2-nano (`model.onnx`)](https://huggingface.co/muscgab/manga-ocr-charspot-v2-nano/resolve/b9cedc1046a389982740636bd3e68370cd9fc3c2/model.onnx) | Apache-2.0 declared upstream. |
| `ocr/charspot-v2/vocab.json` | 62,244 | `9f72fc7852b1432bcb61b3b94b2e4cd8abef52b01e9051550a6a3070e2b314d5` | Original: [muscgab/manga-ocr-charspot](https://github.com/muscgab/manga-ocr-charspot) · [muscgab/manga-ocr-charspot-v2-small (`vocab.json`)](https://huggingface.co/muscgab/manga-ocr-charspot-v2-small/resolve/5ff97a1180b7ba5f3d69ebdb61b145b4be9765f6/vocab.json) | Apache-2.0 declared upstream. |
| `ocr/ocr-48px-ctc/mit48pxctc_ocr_int8.onnx` | 44,968,094 | `d93b300ae032f1ee747db8322d7d6e5d05d15f7dc8c29f4d88fc9bc6cad9afa6` | Original: [zyddnys/manga-image-translator (`mit48px_ctc`)](https://github.com/zyddnys/manga-image-translator) · [banned404/mit48pxctc-ocr-onnx](https://huggingface.co/banned404/mit48pxctc-ocr-onnx/resolve/main/mit48pxctc_ocr.onnx) (via `convert_ocr48px_int8.py`) | **Unverified checkpoint grant** (`manga-image-translator` code is GPL-3.0). |
| `ocr/ocr-48px-ctc/alphabet-all-v5.txt` | 95,997 | `c1295ae1962e69e35b5b225a0405d1f3432e368c9941d23bfd3acda12654da33` | Original: [zyddnys/manga-image-translator](https://github.com/zyddnys/manga-image-translator) · [banned404/mit48pxctc-ocr-onnx (`alphabet-all-v5.txt`)](https://huggingface.co/banned404/mit48pxctc-ocr-onnx/resolve/main/alphabet-all-v5.txt) | Paired dictionary for MIT 48px CTC. |
| `ocr/paddle-v6-small/inference.onnx` | 10,715,828 | `ecf4156045b2e87d45158768852afeb210c5f2e8fc4dbfdb4bb4e5836b136c8d` | Original: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 ([PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR)) · [pinned FP16 ONNX](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec_fp16.onnx) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/det/inference.onnx` | 1,816,958 | `97c434ae8deaad83513fb132b605d5085a3af8ffac2cb15e2aa096815c206172` | Original: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 ([PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR)) · [pinned det ONNX](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/det/manga_det.onnx) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/PP-OCRv6_small_rec.txt` | 76,327 | `4f0f8971ecb95e3a4d278985d6eaac154413e81fda0b4c941db17389580e9e9b` | Original: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 · [pinned dictionary (19,053 symbols)](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/ppocrv6_dict.txt) | Apache-2.0 (PaddleOCR). |
| `ocr/paddle-v6-small/litert/manga_det_960_fp16.tflite` | 979,652 | `0d618c5f4bee316dd04d91a30eb3a484b8d73b1ebdade2f6dc232fb7ac7c93a9` | Original: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 · [source `manga_det.onnx`](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/det/manga_det.onnx) (via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_160_fp16.tflite` | 10,733,732 | `d240053b135ca52f0277f76a797dd31cc79af5158d11400e1863de59732f8302` | Original: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 · [source `manga_rec.onnx`](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec.onnx) (via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_320_fp16.tflite` | 10,733,732 | `466fe53a89fce7cd3734c768d4c849967f243d4b4c268acf783028ccb0e52346` | Original: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 · [source `manga_rec.onnx`](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec.onnx) (via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_480_fp16.tflite` | 10,733,732 | `126c2e147a3db4134336861a2a022e4ab7397aed0084d4829da7d97b9b476a4e` | Original: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 · [source `manga_rec.onnx`](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec.onnx) (via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_640_fp16.tflite` | 10,733,732 | `d703ed4791e91cf94170246716218a32374a7a6ad460952190f534fa7e4ac69e` | Original: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 · [source `manga_rec.onnx`](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec.onnx) (via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_1600_fp16.tflite` | 10,733,732 | `982db4cc562457772c66cc1e276b6cb92ea52b04e5682020a4937bafe80fd6a6` | Original: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 · [source `manga_rec.onnx`](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec.onnx) (via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/PP-OCRv6_small_rec.txt` | 76,327 | `4f0f8971ecb95e3a4d278985d6eaac154413e81fda0b4c941db17389580e9e9b` | Original: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 · [pinned dictionary (19,053 symbols)](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/ppocrv6_dict.txt) | Apache-2.0 (PaddleOCR). |

### 4. Colorization & FFDNet Denoising (6 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Original model & upstream weight source | License / Status |
| --- | ---: | --- | --- | --- |
| `coloring/manga_colorize_litert_w8a8.tflite` | 31,854,352 | `b8d2ed64eebea223f22467e9cd9c7e0b738f0ea91058c625b10d80602bdbd470` | Original: [qweasdd/manga-colorization-v2](https://github.com/qweasdd/manga-colorization-v2) · [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx) (via `convert_colorizer_litert.py --mode w8_dynamic`) | **Unverified checkpoint license.** |
| `coloring/manga_colorize_litert_fp16.tflite` | 61,736,392 | `95bb6d0a3727f34f1aec4586fad35679bc7a14305408c9c137705c9ced0633d1` | Original: [qweasdd/manga-colorization-v2](https://github.com/qweasdd/manga-colorization-v2) · [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx) (via `convert_colorizer_litert.py --mode fp16`) | **Unverified checkpoint license.** |
| `coloring/manga_colorize_litert_npu_w8a16.tflite` | 33,249,272 | `073c03623d9c32995cbc1b42ca1473debf9f204a7f6e3fc095be76e9921a8a58` | Original: [qweasdd/manga-colorization-v2](https://github.com/qweasdd/manga-colorization-v2) · [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx) (via `convert_colorizer_litert.py --mode w8a16`) | **Unverified checkpoint license.** |
| `coloring/ffdnet_fp16.onnx` | 1,713,953 | `75461cf9e2222746c2b1e7a68fed45b6bb13a837b878b2610c790f99547a6a89` | Original: [cszn/FFDNet](https://github.com/cszn/FFDNet) · [cszn/KAIR `ffdnet_color.pth`](https://github.com/cszn/KAIR/releases/download/v1.0/ffdnet_color.pth) (via `convert_ffdnet.py`) | Apache-2.0 (`cszn/KAIR`). |
| `coloring/ffdnet_512_fp16.tflite` | 1,843,732 | `35241ec31741748b4557beadcfda4f3132dd2d1a459873a3972c405ddeb98060` | Original: [cszn/FFDNet](https://github.com/cszn/FFDNet) · [cszn/KAIR `ffdnet_color.pth`](https://github.com/cszn/KAIR/releases/download/v1.0/ffdnet_color.pth) (via `convert_ffdnet.py`) | Apache-2.0 (`cszn/KAIR`). |
| `coloring/ffdnet_512_w8a8.tflite` | 953,800 | `72691dfb1e72c3d21f295a024d3dafe05a7631d858a918da4bc9f211e2b8e9d2` | Original: [cszn/FFDNet](https://github.com/cszn/FFDNet) · [cszn/KAIR `ffdnet_color.pth`](https://github.com/cszn/KAIR/releases/download/v1.0/ffdnet_color.pth) (via `convert_ffdnet.py`) | Apache-2.0 (`cszn/KAIR`). |

### 5. Super-Resolution Upscaling (13 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Original model & upstream weight source | License / Status |
| --- | ---: | --- | --- | --- |
| `upscaling/2x_animejanai_hd_v3_compact.onnx` | 2,415,317 | `1ce55c7f80c8f73e1e9cfe4c051e03fe806c76102b506bf1e0cf2df72aa9a4af` | Original: [the-database/mpv-upscale-2x_animejanai](https://github.com/the-database/mpv-upscale-2x_animejanai) · [v3.0.0 release](https://github.com/the-database/mpv-upscale-2x_animejanai/releases/download/3.0.0/2x_AnimeJaNai_HD_V3_ModelsOnly.zip) (via `convert_upscaler_onnx.py`) | Check upstream release terms. |
| `upscaling/2x_animejanai_hd_v3_compact_w8a8.tflite` | 653,240 | `8d186fb4d605c923707207c3f0552b30e85cf2863a78fd82bc9651513dd6783f` | Original: [the-database/mpv-upscale-2x_animejanai](https://github.com/the-database/mpv-upscale-2x_animejanai) (via `convert_upscalers_w8a8.py`) | Generic LiteRT W8A8 (UINT8 I/O). |
| `upscaling/2x_modern_spanimation_v1.onnx` | 2,927,079 | `54b2ddb5497ab94358be7c7ae6bd4106b914a5f6b8938e576ac0a17845fac3ba` | Original: [TNTwise/Models (`2x_ModernSpanimationV1`)](https://github.com/TNTwise/Models/releases/tag/2x_ModernSpanimationV1) ([SPAN](https://github.com/hongyuanyu/SPAN)) · [ONNX.zip](https://github.com/TNTwise/Models/releases/download/2x_ModernSpanimationV1/ONNX.zip) (via `convert_upscaler_onnx.py`) | Check upstream release terms. |
| `upscaling/2x_modern_spanimation_v1_w8a16.tflite` | 802,176 | `5e1375ea6edaed9b19f45de8bf41d13b380cb17ff2a35bf94f5554e75952834e` | Original: [TNTwise/Models (`2x_ModernSpanimationV1`)](https://github.com/TNTwise/Models/releases/tag/2x_ModernSpanimationV1) (via `convert_upscalers_w8a8.py`) | Generic LiteRT W8A16 (UINT8 I/O). |
| `upscaling/2x_ani4k_v2_compact.onnx` | 2,413,474 | `747163e8572650380b0b2f16f89e8c3ce2c29cd19525e9af8782d4bf1fe653c2` | Original: [Sirosky/Upscale-Hub (`Ani4K-v2`)](https://github.com/Sirosky/Upscale-Hub/releases/tag/Ani4K-v2) · [pinned ONNX](https://github.com/Sirosky/Upscale-Hub/releases/download/Ani4K-v2/2x_Ani4Kv2_G6i2_Compact_107500_fp32.onnx) | Check upstream release terms. |
| `upscaling/2x_ani4k_v2_compact_w8a8.tflite` | 652,832 | `6c75d82bdab3aa181bf6bab12592ac182e090f6407152c7c3590f5536d445acf` | Original: [Sirosky/Upscale-Hub (`Ani4K-v2`)](https://github.com/Sirosky/Upscale-Hub/releases/tag/Ani4K-v2) (via `convert_upscalers_w8a8.py`) | Generic LiteRT W8A8 (UINT8 I/O). |
| `upscaling/2x_realesrgan_animevideo_xsx2.onnx` | 2,414,444 | `3b41f82fb8b5c4ae241d728f4c3960cfe7159eabaa9b43a33cd3cfd598432678` | Original: [xinntao/Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) · [v0.2.3.0 `.pth`](https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.3.0/RealESRGANv2-animevideo-xsx2.pth) (via `convert_upscaler_onnx.py`) | BSD-3-Clause (`xinntao/Real-ESRGAN`). |
| `upscaling/2x_realesrgan_animevideo_xsx2_w8a8.tflite` | 652,832 | `a80f6d3164a2b2f8c8f08333a89bf4b40c4eadcf215b02b96d69f6ce537042a4` | Original: [xinntao/Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) (via `convert_upscalers_w8a8.py`) | BSD-3-Clause; generic LiteRT W8A8. |
| `upscaling/4x_realesr_animevideov3.onnx` | 2,497,534 | `d0cf3efbe4d2c1a40cf50df779967b02386846256e2b7c93894cee46c5d8e44f` | Original: [xinntao/Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) · [v0.2.5.0 `.pth`](https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesr-animevideov3.pth) (via `convert_upscaler_onnx.py`) | BSD-3-Clause (`xinntao/Real-ESRGAN`). |
| `upscaling/4x_realesr_animevideov3_w8a8.tflite` | 674,720 | `31e508dc642f4774802f2d5e9f08d99ad00bf3f84a5750d21c12b507c9b730ab` | Original: [xinntao/Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) (via `convert_upscalers_w8a8.py`) | BSD-3-Clause; generic LiteRT W8A8. |
| `upscaling/4x_quicksrnetlarge.onnx` | 1,811,884 | `a59464f0ae97a49257039254cc0ace7d598329334d6888791387f456274958e7` | Original: [Qualcomm AI Hub — QuickSRNetLarge](https://aihub.qualcomm.com/models/quicksrnetlarge) ([AIMET Model Zoo](https://github.com/quic/aimet-model-zoo)) · [v0.70.0 ONNX](https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/quicksrnetlarge/releases/v0.70.0/quicksrnetlarge-onnx-float.zip) (via `extract_quicksrnet.py`) | BSD-3-Clause (Qualcomm AI Hub). |
| `upscaling/4x_quicksrnetlarge_fp32.tflite` | 1,752,692 | `8f13d1a13ef6f26c8f76d62f59fad181a443611f05f5f9e966244af50ba5453a` | Original: [Qualcomm AI Hub — QuickSRNetLarge](https://aihub.qualcomm.com/models/quicksrnetlarge) · [v0.70.0 TFLite FP32](https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/quicksrnetlarge/releases/v0.70.0/quicksrnetlarge-tflite-float.zip) (via `extract_quicksrnet.py`) | BSD-3-Clause (Qualcomm AI Hub). |
| `upscaling/4x_quicksrnetlarge_w8a8.tflite` | 474,584 | `df7b6c267e1161e9fe916b660a10fdc30422798b05b93b579e4ba30c430e1285` | Original: [Qualcomm AI Hub — QuickSRNetLarge](https://aihub.qualcomm.com/models/quicksrnetlarge) · [v0.70.0 TFLite W8A8](https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/quicksrnetlarge/releases/v0.70.0/quicksrnetlarge-tflite-w8a8.zip) (via `extract_quicksrnet.py`) | BSD-3-Clause; generic LiteRT W8A8. |

### 6. Optional / On-Demand Translation — Fumeto (4 files, excluded from default APK)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Original model & upstream weight source | License / Status |
| --- | ---: | --- | --- | --- |
| `fumeto/encoder.int8.onnx` | 358,353,978 | `55f914d801a3b5259b5ce556017dc2ba8a8d692fb8d6d6005d7dbed6c1387c0e` | Original: [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator) · [pinned `encoder.int8.onnx`](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator/resolve/d30bf6fc9a8656e80800d5362e7bcb2b9199f6b2/int8/encoder.int8.onnx) | Check upstream HF model card terms. |
| `fumeto/decoder.int8.onnx` | 90,095,234 | `f49ca242e7bf58d32a8603c834c7763653df74b9c2babc51f30112ea23034bbf` | Original: [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator) · [pinned `decoder.int8.onnx`](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator/resolve/d30bf6fc9a8656e80800d5362e7bcb2b9199f6b2/int8/decoder.int8.onnx) | Check upstream HF model card terms. |
| `fumeto/enc-vocab.tsv` | 3,026,545 | `5f4df73aae37f9e330d028fc48f3a3574189d9699b043fca8859c610b3e107ed` | Original: [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator) · [`tokenizer.json`](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator/resolve/d30bf6fc9a8656e80800d5362e7bcb2b9199f6b2/int8/tokenizer/tokenizer.json) (via `extract_unigram_vocab.py`) | Derived from Fumeto tokenizer. |
| `fumeto/spm-pieces.txt` | 167,232 | `88c9bdf70758536dea94450ae14aaa2ab79197b0813095c02d9179c02bc67c5a` | Original: [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator) · [`decoder-spm.model`](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator/resolve/d30bf6fc9a8656e80800d5362e7bcb2b9199f6b2/int8/tokenizer/decoder-spm.model) (via `extract_spm_pieces.py`) | Derived from Fumeto tokenizer. |

### 7. Embedded Shader & SDK On-Device Models (Outside `models.manifest`)

| Component | Location / Dependency | Original model & upstream source | Notes |
| --- | --- | --- | --- |
| **ArtCNN C4F16 (2× luma upscaler)** | `external/webgpuviewer-houri/.../UpscalerArtCnn.kt` | [Artoriuz/ArtCNN (`ArtCNN_C4F16`)](https://github.com/Artoriuz/ArtCNN) | 9-pass WGSL compute shader regenerated at 8×8 workgroups for real-time WebGPU reader tile upscaling. |
| **Google ML Kit OCR & Translation** | `com.google.mlkit:text-recognition*` / `translate` | [Google ML Kit Text Recognition v2](https://developers.google.com/ml-kit/vision/text-recognition/v2) · [Google ML Kit Translation](https://developers.google.com/ml-kit/language/translation) | Default OCR for Korean and Latin/Cyrillic scripts, plus optional offline translation. |

---

## Conversion Scripts

Local conversion scripts live under `scripts/converters/` with pinned dependencies in [scripts/converters/requirements.txt](../scripts/converters/requirements.txt):

- `convert_panel_detector.py` — 640×640 ONNX export + dynamic INT8 quantization + `[1, 8400, 6]` transpose for `manga_panel_detector_int8.onnx`.
- `convert_bubble_segmenter.py` — 640×640 ONNX export + dynamic INT8 quantization for `manga109_bubble_int8.onnx`.
- `convert_colorizer_litert.py` — clean native-NHWC (`[1, 768, 512, 5] -> [1, 768, 512, 3]`, signed `[-1, 1]` hint calibration, zero-`GATHER`/zero-`NEG`/zero-`TRANSPOSE`) LiteRT exports of `manga-colorize-fp16.onnx` in `w8a16` (NPU 16-bit activations, 48.72 dB), `fp16` (GPU Delegate / HTP FP16, >50 dB), and `w8_dynamic` (XNNPACK CPU, 41.99 dB).
- `convert_paddle_v6_litert.py` — exports `PP-OCRv6_manga` v0.3 detection (`manga_det_960_fp16.tflite`) and 5 static-width recognition buckets (`manga_rec_{160..1600}_fp16.tflite`) to Flex-free LiteRT FP16.
- `convert_ocr48px_int8.py` / `convert_ocr48px_litert.py` — strips redundant initializer `Identity` wrappers from `mit48pxctc_ocr.onnx` for dynamic `QUInt8` ONNX export and optional static-bucket Flex-free LiteRT FP16 CPU exports (`192/384/768/1536`).
- `convert_ffdnet.py` — exports `ffdnet_color.pth` (`sigma=25`) to `ffdnet_fp16.onnx`, `ffdnet_512_fp16.tflite`, and `ffdnet_512_w8a8.tflite`.
- `convert_upscaler_onnx.py` / `convert_upscalers_w8a8.py` / `extract_quicksrnet.py` — exports all 6 upscalers to ONNX FP32 and generic LiteRT W8A8 (`UINT8` I/O) for universal Qualcomm/MediaTek NPU execution.
- `extract_unigram_vocab.py` / `extract_spm_pieces.py` — extracts Fumeto encoder/decoder vocabulary files from Hugging Face tokenizer artifacts.

---

## License Notes

- Model-card declarations above are recorded as upstream metadata, not as independent legal determinations.
- Before distributing prebuilt APKs publicly, verify redistribution rights for all non-Apache-2.0 / unverified checkpoints (especially YOLO AGPL-3.0, Manga109, LaMa, AOT, MIT-48px, and Manga Colorization v2) or move them to on-demand user download from their respective upstream sources.
