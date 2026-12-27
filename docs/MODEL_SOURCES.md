# Model Sources, Provisioning, and Licenses

This document inventories all 50 machine-learning model files defined in [scripts/models.manifest](../scripts/models.manifest) (46 included in the default APK build + 4 optional Fumeto translation assets excluded by default).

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
- All 46 default model entries (including CharSpot v2 Small/Nano OCR, the LiteRT NPU/GPU `.tflite` assets, FFDNet denoising models, and 6 super-resolution upscalers with generic W8A8/W8A16 LiteRT NPU acceleration) are fetched or converted automatically by `scripts/fetch_models.py` with full SHA-256 verification.

---

## Runtime Backends & Fallbacks

| Task | Primary Backend | Fallback Backend | Notes |
| --- | --- | --- | --- |
| **Text / Bubble Detection** | RT-DETR `detector-v4-s_int8.onnx` (CPU XNNPACK) + `DetectionFusion` | PaddleOCR Det + Bubble Segmenter | `QUALCOMM_QNN_GPU` is demoted to CPU XNNPACK to prevent numerical degradation. |
| **Panel Detection** | `panel_detector_fp16.tflite` (LiteRT NPU Qualcomm / MediaTek → GPU → CPU) | `manga_panel_detector_int8.onnx` (ONNX) | NPU disk cache enabled. |
| **Bubble Segmentation** | `bubble_segmenter_fp16.tflite` (LiteRT NPU Qualcomm / MediaTek → GPU → CPU) | `manga109_bubble_int8.onnx` (ONNX) | Produces `BubbleMaskRle` masks for oval text fitting & masked inpainting. |
| **OCR — Line Detection** | `manga_det_960_fp16.tflite` (LiteRT NPU → GPU → CPU) | `paddle-v6-small/det/inference.onnx` (ONNX CPU) | NPU disk cache enabled. |
| **OCR — Recognition** | `CharSpot v2 Small/Nano` (JP default), `PP-OCRv6` LiteRT (5 width buckets), `MangaOCR` (JP alt), `MIT 48px CTC`, `ML Kit` | `paddle-v6-small/inference.onnx` (ONNX) | `CharSpot v2 Small` (`model_fast.onnx`, Apache-2.0) is the default for Japanese blocks. |
| **Inpainting** | `manga_lama_fused_fp16.tflite` / `aot_512_regen_gap_fp16.tflite` (LiteRT GPU) | Classical median diffusion / OpenCV Telea | Flat-bubble bypass avoids neural cost on solid-color bubbles. |
| **Colorization** | `manga_colorize_litert_npu_w8a16.tflite` (LiteRT NPU 512×768 W8A16, 48.72 dB) / `manga_colorize_litert_fp16.tflite` (LiteRT GPU FP16) | `manga_colorize_litert_w8a8.tflite` (LiteRT CPU W8, 41.99 dB) → `manga_colorize_int8.onnx` (ONNX) | Native NHWC, universal FFDNet pre-denoising, wide-spread tiling, chapter palette hints, and 8 MP Guided Joint-Bilateral AGSL combine. |
| **Pre-Colorization Denoising (FFDNet)** | `ffdnet_512_w8a8.tflite` (LiteRT NPU 512×512 W8A8 UINT8) | `ffdnet_fp16.onnx` (ONNX CPU, ~5.0 s/page) → `ffdnet_512_fp16.tflite` | Optional screentone denoising (`sigma=25`) prior to colorization. |
| **Super-Resolution Upscaling (2× / 4×)** | Generic `*_w8a8.tflite` (LiteRT NPU 128×128 tiles, UINT8 I/O) | Bundled `*.onnx` FP32 (ONNX CPU XNNPACK) | All 6 upscalers (`QuickSRNetLarge 4×`, `AnimeJaNai 2×`, `Ani4K 2×`, `SPAN 2×`, `RealESRGAN 2×/4×`) support universal Qualcomm/MediaTek JIT NPU (~1.78 s/page on `QuickSRNetLarge W8A8`). |
| **Offline Translation (Optional)** | `fumeto/encoder.int8.onnx` + `decoder.int8.onnx` (ONNX) | Google Translate / ML Kit Translate | Downloaded on demand via `FumetoModelDownloader` unless `-PincludeFumeto=true`. |

---

## Complete Model Inventory (50 Manifest Entries)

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

### 3. OCR — CharSpot v2, MangaOCR, MIT 48px CTC, and PP-OCRv6 (19 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Upstream source | License / Status |
| --- | ---: | --- | --- | --- |
| `ocr/charspot-v2/charspot_v2_small.onnx` | 41,860,935 | `8b1c47c01ae7bdf3504f358a3e170b69bb1a7e2d93e7374391d7d71b8ac112c0` | [muscgab/manga-ocr-charspot-v2-small](https://huggingface.co/muscgab/manga-ocr-charspot-v2-small/resolve/5ff97a1180b7ba5f3d69ebdb61b145b4be9765f6/model_fast.onnx) | Apache-2.0 declared upstream. |
| `ocr/charspot-v2/charspot_v2_nano.onnx` | 7,821,230 | `32517d96e431a46f666a9ce57a7f183ebf3bbdd6f6f78eda414db06a32b7e3e8` | [muscgab/manga-ocr-charspot-v2-nano](https://huggingface.co/muscgab/manga-ocr-charspot-v2-nano/resolve/b9cedc1046a389982740636bd3e68370cd9fc3c2/model.onnx) | Apache-2.0 declared upstream. |
| `ocr/charspot-v2/vocab.json` | 62,244 | `9f72fc7852b1432bcb61b3b94b2e4cd8abef52b01e9051550a6a3070e2b314d5` | [muscgab/manga-ocr-charspot-v2-small](https://huggingface.co/muscgab/manga-ocr-charspot-v2-small/resolve/5ff97a1180b7ba5f3d69ebdb61b145b4be9765f6/vocab.json) | Apache-2.0 declared upstream. |
| `ocr/encoder.onnx` | 17,070,003 | `d1fb455a07c1508cc56a4f4e15e2ed74aca9a4d78fd220ecc0ff39625d67e1b3` | [ogkalu/manga-ocr-mobile](https://huggingface.co/ogkalu/manga-ocr-mobile/resolve/aa0d7d3199f5843f8f5d743f85b44098c8e3ac98/encoder.onnx) | Apache-2.0 declared upstream (`kha-white/manga-ocr`). |
| `ocr/decoder_init.onnx` | 24,875,052 | `612f97e22848620fb36fcac611467689cb4213d91f2d84f6a19042ad57d475f1` | [ogkalu/manga-ocr-mobile](https://huggingface.co/ogkalu/manga-ocr-mobile/resolve/aa0d7d3199f5843f8f5d743f85b44098c8e3ac98/decoder_init.onnx) | Apache-2.0 declared upstream. |
| `ocr/decoder_step.onnx` | 22,776,797 | `a244b814a3a669190f9eae737960997633597cfa055fa186347e872bee834bc9` | [ogkalu/manga-ocr-mobile](https://huggingface.co/ogkalu/manga-ocr-mobile/resolve/aa0d7d3199f5843f8f5d743f85b44098c8e3ac98/decoder_step.onnx) | Apache-2.0 declared upstream. |
| `ocr/vocab.txt` | 37,193 | `879d9a69df070dbdf143f64bb3daf73d367741980f18a2f6d08a12e68a598a11` | [ogkalu/manga-ocr-mobile](https://huggingface.co/ogkalu/manga-ocr-mobile/resolve/aa0d7d3199f5843f8f5d743f85b44098c8e3ac98/vocab.txt) | Apache-2.0 declared upstream. |
| `ocr/ocr-48px-ctc/mit48pxctc_ocr_int8.onnx` | 44,968,094 | `d93b300ae032f1ee747db8322d7d6e5d05d15f7dc8c29f4d88fc9bc6cad9afa6` | [banned404/mit48pxctc-ocr-onnx](https://huggingface.co/banned404/mit48pxctc-ocr-onnx/resolve/main/mit48pxctc_ocr.onnx) (via `convert_ocr48px_int8.py`) | **Unverified checkpoint grant** (`manga-image-translator` code is GPL-3.0). |
| `ocr/ocr-48px-ctc/alphabet-all-v5.txt` | 95,997 | `c1295ae1962e69e35b5b225a0405d1f3432e368c9941d23bfd3acda12654da33` | [banned404/mit48pxctc-ocr-onnx](https://huggingface.co/banned404/mit48pxctc-ocr-onnx/resolve/main/alphabet-all-v5.txt) | Paired dictionary for MIT 48px CTC. |
| `ocr/paddle-v6-small/inference.onnx` | 10,715,828 | `ecf4156045b2e87d45158768852afeb210c5f2e8fc4dbfdb4bb4e5836b136c8d` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec_fp16.onnx) (v0.3) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/det/inference.onnx` | 1,816,958 | `97c434ae8deaad83513fb132b605d5085a3af8ffac2cb15e2aa096815c206172` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/det/manga_det.onnx) (v0.3) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/PP-OCRv6_small_rec.txt` | 76,327 | `4f0f8971ecb95e3a4d278985d6eaac154413e81fda0b4c941db17389580e9e9b` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/ppocrv6_dict.txt) (v0.3, 19,053 symbols) | Apache-2.0 (PaddleOCR). |
| `ocr/paddle-v6-small/litert/manga_det_960_fp16.tflite` | 979,652 | `0d618c5f4bee316dd04d91a30eb3a484b8d73b1ebdade2f6dc232fb7ac7c93a9` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/det/manga_det.onnx) (v0.3 via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_160_fp16.tflite` | 10,733,732 | `d240053b135ca52f0277f76a797dd31cc79af5158d11400e1863de59732f8302` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec.onnx) (v0.3 via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_320_fp16.tflite` | 10,733,732 | `466fe53a89fce7cd3734c768d4c849967f243d4b4c268acf783028ccb0e52346` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec.onnx) (v0.3 via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_480_fp16.tflite` | 10,733,732 | `126c2e147a3db4134336861a2a022e4ab7397aed0084d4829da7d97b9b476a4e` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec.onnx) (v0.3 via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_640_fp16.tflite` | 10,733,732 | `d703ed4791e91cf94170246716218a32374a7a6ad460952190f534fa7e4ac69e` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec.onnx) (v0.3 via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_1600_fp16.tflite` | 10,733,732 | `982db4cc562457772c66cc1e276b6cb92ea52b04e5682020a4937bafe80fd6a6` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/rec/manga_rec.onnx) (v0.3 via `convert_paddle_v6_litert.py`) | Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/PP-OCRv6_small_rec.txt` | 76,327 | `4f0f8971ecb95e3a4d278985d6eaac154413e81fda0b4c941db17389580e9e9b` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d65838996a00ef6b1c73ca3a700d7a8c5fbbef8a/ppocrv6_dict.txt) (v0.3, 19,053 symbols) | Apache-2.0 (PaddleOCR). |

### 4. Colorization & FFDNet Denoising (7 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Upstream source | License / Status |
| --- | ---: | --- | --- | --- |
| `coloring/manga_colorize_int8.onnx` | 31,608,669 | `1b85c65679b0a1f151669808920d667668fb53965e0e77508b0edd04c5b3d2f6` | [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx) (via `convert_colorizer_int8.py`) | **Unverified checkpoint license.** |
| `coloring/manga_colorize_litert_w8a8.tflite` | 31,854,352 | `b8d2ed64eebea223f22467e9cd9c7e0b738f0ea91058c625b10d80602bdbd470` | [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx) (via `convert_colorizer_litert.py --mode w8_dynamic`) | **Unverified checkpoint license.** |
| `coloring/manga_colorize_litert_fp16.tflite` | 61,736,392 | `95bb6d0a3727f34f1aec4586fad35679bc7a14305408c9c137705c9ced0633d1` | [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx) (via `convert_colorizer_litert.py --mode fp16`) | **Unverified checkpoint license.** |
| `coloring/manga_colorize_litert_npu_w8a16.tflite` | 33,249,272 | `073c03623d9c32995cbc1b42ca1473debf9f204a7f6e3fc095be76e9921a8a58` | [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx) (via `convert_colorizer_litert.py --mode w8a16`) | **Unverified checkpoint license.** |
| `coloring/ffdnet_fp16.onnx` | 1,713,953 | `75461cf9e2222746c2b1e7a68fed45b6bb13a837b878b2610c790f99547a6a89` | [cszn/KAIR ffdnet_color.pth](https://github.com/cszn/KAIR/releases/download/v1.0/ffdnet_color.pth) (via `convert_ffdnet.py`) | Apache-2.0 (`cszn/KAIR`). |
| `coloring/ffdnet_512_fp16.tflite` | 1,843,732 | `35241ec31741748b4557beadcfda4f3132dd2d1a459873a3972c405ddeb98060` | [cszn/KAIR ffdnet_color.pth](https://github.com/cszn/KAIR/releases/download/v1.0/ffdnet_color.pth) (via `convert_ffdnet.py`) | Apache-2.0 (`cszn/KAIR`). |
| `coloring/ffdnet_512_w8a8.tflite` | 953,800 | `72691dfb1e72c3d21f295a024d3dafe05a7631d858a918da4bc9f211e2b8e9d2` | [cszn/KAIR ffdnet_color.pth](https://github.com/cszn/KAIR/releases/download/v1.0/ffdnet_color.pth) (via `convert_ffdnet.py`) | Apache-2.0 (`cszn/KAIR`). |

### 5. Super-Resolution Upscaling (13 files)

| Local path (`app/src/main/assets/models/...`) | Size (bytes) | SHA-256 | Upstream source | License / Status |
| --- | ---: | --- | --- | --- |
| `upscaling/2x_animejanai_hd_v3_compact.onnx` | 2,415,317 | `1ce55c7f80c8f73e1e9cfe4c051e03fe806c76102b506bf1e0cf2df72aa9a4af` | [the-database/mpv-upscale-2x_animejanai](https://github.com/the-database/mpv-upscale-2x_animejanai/releases/download/3.0.0/2x_AnimeJaNai_HD_V3_ModelsOnly.zip) (via `convert_upscaler_onnx.py`) | Check upstream release terms. |
| `upscaling/2x_animejanai_hd_v3_compact_w8a8.tflite` | 659,544 | `a352788f84acc69bf33cadeb978641e9b5b1297d77159b571c42e749c947c9b3` | Same upstream (via `convert_upscalers_w8a8.py`) | Generic LiteRT W8A8 (UINT8 I/O). |
| `upscaling/2x_modern_spanimation_v1.onnx` | 2,927,079 | `54b2ddb5497ab94358be7c7ae6bd4106b914a5f6b8938e576ac0a17845fac3ba` | [TNTwise/Models 2x_ModernSpanimationV1](https://github.com/TNTwise/Models/releases/download/2x_ModernSpanimationV1/ONNX.zip) (via `convert_upscaler_onnx.py`) | Check upstream release terms. |
| `upscaling/2x_modern_spanimation_v1_w8a16.tflite` | 783,088 | `b8bbfe4d4bd0c65cab4179d8c8d8d8410cb3473f7e697a55740ad1d7b53dc88b` | Same upstream (via `convert_upscalers_w8a8.py`) | Generic LiteRT W8A8 (UINT8 I/O). |
| `upscaling/2x_ani4k_v2_compact.onnx` | 2,413,474 | `747163e8572650380b0b2f16f89e8c3ce2c29cd19525e9af8782d4bf1fe653c2` | [Sirosky/Upscale-Hub Ani4K-v2](https://github.com/Sirosky/Upscale-Hub/releases/download/Ani4K-v2/2x_Ani4Kv2_G6i2_Compact_107500_fp32.onnx) | Check upstream release terms. |
| `upscaling/2x_ani4k_v2_compact_w8a8.tflite` | 659,136 | `d30da3ab3a608fdb162f27aef89c1a63f27972c66be37acd3ccb65b7ffb90b71` | Same upstream (via `convert_upscalers_w8a8.py`) | Generic LiteRT W8A8 (UINT8 I/O). |
| `upscaling/2x_realesrgan_animevideo_xsx2.onnx` | 2,414,444 | `3b41f82fb8b5c4ae241d728f4c3960cfe7159eabaa9b43a33cd3cfd598432678` | [xinntao/Real-ESRGAN v0.2.3.0](https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.3.0/RealESRGANv2-animevideo-xsx2.pth) (via `convert_upscaler_onnx.py`) | BSD-3-Clause (`xinntao/Real-ESRGAN`). |
| `upscaling/2x_realesrgan_animevideo_xsx2_w8a8.tflite` | 659,136 | `4c3db03ae55d0e139cf01c3e37e458ffba5ad02146b2e279d01383660b35b957` | Same upstream (via `convert_upscalers_w8a8.py`) | BSD-3-Clause; generic LiteRT W8A8. |
| `upscaling/4x_realesr_animevideov3.onnx` | 2,497,534 | `d0cf3efbe4d2c1a40cf50df779967b02386846256e2b7c93894cee46c5d8e44f` | [xinntao/Real-ESRGAN v0.2.5.0](https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesr-animevideov3.pth) (via `convert_upscaler_onnx.py`) | BSD-3-Clause (`xinntao/Real-ESRGAN`). |
| `upscaling/4x_realesr_animevideov3_w8a8.tflite` | 681,024 | `708b0742709b1373947f7b64f017e99e9f69f15c750ee189cfaf86cc396b2516` | Same upstream (via `convert_upscalers_w8a8.py`) | BSD-3-Clause; generic LiteRT W8A8. |
| `upscaling/4x_quicksrnetlarge.onnx` | 1,811,884 | `a59464f0ae97a49257039254cc0ace7d598329334d6888791387f456274958e7` | [Qualcomm AI Hub QuickSRNetLarge v0.70.0](https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/quicksrnetlarge/releases/v0.70.0/quicksrnetlarge-onnx-float.zip) (via `extract_quicksrnet.py`) | BSD-3-Clause (Qualcomm AI Hub). |
| `upscaling/4x_quicksrnetlarge_fp32.tflite` | 1,752,692 | `8f13d1a13ef6f26c8f76d62f59fad181a443611f05f5f9e966244af50ba5453a` | [Qualcomm AI Hub QuickSRNetLarge v0.70.0](https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/quicksrnetlarge/releases/v0.70.0/quicksrnetlarge-tflite-float.zip) (via `extract_quicksrnet.py`) | BSD-3-Clause (Qualcomm AI Hub). |
| `upscaling/4x_quicksrnetlarge_w8a8.tflite` | 474,584 | `df7b6c267e1161e9fe916b660a10fdc30422798b05b93b579e4ba30c430e1285` | [Qualcomm AI Hub QuickSRNetLarge v0.70.0](https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/quicksrnetlarge/releases/v0.70.0/quicksrnetlarge-tflite-w8a8.zip) (via `extract_quicksrnet.py`) | BSD-3-Clause; generic LiteRT W8A8. |

### 6. Optional / On-Demand Translation — Fumeto (4 files, excluded from default APK)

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
- `convert_colorizer_litert.py` — clean native-NHWC (`[1, 768, 512, 5] -> [1, 768, 512, 3]`, zero-`GATHER`/zero-`NEG`/zero-`TRANSPOSE`) LiteRT exports of `manga-colorize-fp16.onnx` in `w8a16` (NPU 16-bit activations, 48.72 dB), `fp16` (GPU Delegate / HTP FP16), and `w8_dynamic` (XNNPACK CPU, 41.99 dB).
- `convert_ocr48px_int8.py` — strips redundant initializer `Identity` wrappers from `mit48pxctc_ocr.onnx` and applies dynamic `QUInt8` quantization for `mit48pxctc_ocr_int8.onnx`.
- `convert_ffdnet.py` — exports `ffdnet_color.pth` (`sigma=25`) to `ffdnet_fp16.onnx`, `ffdnet_512_fp16.tflite`, and `ffdnet_512_w8a8.tflite`.
- `convert_upscaler_onnx.py` / `convert_upscalers_w8a8.py` / `extract_quicksrnet.py` — exports all 6 upscalers to ONNX FP32 and generic LiteRT W8A8 (`UINT8` I/O) for universal Qualcomm/MediaTek NPU execution.
- `extract_unigram_vocab.py` / `extract_spm_pieces.py` — extracts Fumeto encoder/decoder vocabulary files from Hugging Face tokenizer artifacts.

---

## License Notes

- Model-card declarations above are recorded as upstream metadata, not as independent legal determinations.
- Before distributing prebuilt APKs publicly, verify redistribution rights for all non-Apache-2.0 / unverified checkpoints (especially YOLO AGPL-3.0, Manga109, LaMa, AOT, MIT-48px, and Manga Colorization v2) or move them to on-demand user download from their respective upstream sources.
