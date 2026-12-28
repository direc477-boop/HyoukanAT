<div align="center">

<br/>
<img src="./.github/readme-images/houri-icon.svg" width="200" height="200" alt="HouriATVibe icon"/>
<br/>
<h1 align="center">HouriATVibe (HyoukanAT)</h1>

*A combined community fork merging [Houri](https://github.com/PineappleTwilight/komikku-pineapple) and [TachiyomiATVibe](https://github.com/KimreneOuk/TachiyomiATVibe) — pairing Houri's WebGPU & EPUB reader with an NPU-accelerated on-device manga translation and colorization pipeline.*

[![License: Apache-2.0](https://img.shields.io/badge/License-Apache--2.0-0877d2?labelColor=27303D)](/LICENSE)

*Requires Android 8.0 (API 26) or higher.*

</div>

---

## About This Fork

**HouriATVibe (HyoukanAT)** is an independent community fork that combines:
- **[Houri](https://github.com/PineappleTwilight/komikku-pineapple)** (Komikku / TachiyomiSY / Mihon lineage): Vulkan WebGPU reader, full EPUB/novel reader, library subcategories, smart categories, extra trackers, FlareSolverr, and hardened database.
- **[TachiyomiATVibe](https://github.com/KimreneOuk/TachiyomiATVibe)** (TachiyomiAT / Mihon lineage): 2-layer chapter translation subsystem (on-device detection, OCR, translation, neural inpainting, and Canvas/WebGPU text overlays) with manual, reader-auto, and batch workflows.

This independent fork is not affiliated with or endorsed by Houri, TachiyomiATVibe, Komikku, TachiyomiAT, TachiyomiSY, Mihon, or Tachiyomi, or their maintainers.

---

## What's New in HouriATVibe (HyoukanAT)

### Hardware Acceleration (Qualcomm & MediaTek NPU + LiteRT 2.3.2)
- **Qualcomm & MediaTek NPU runtimes**: bundles Google AI Edge **LiteRT 2.3.2** (`litert`, `litert-gpu`, `litert-npu-qualcomm`, `litert-npu-mediatek`) and **Qualcomm QNN Runtime 2.52.0**, with automatic SoC detection (`DeviceCapability.supportsLiteRtNpu`) and on-disk compiled-model caching.
- **NPU & GPU-accelerated models** (with automatic GPU/CPU and `.onnx` fallbacks):
  - **Manga Colorization LiteRT GPU FP16 (>50 dB, default) & NPU W8A16** (`512×768` native NHWC, ~2.18 s/page e2e including FFDNet on Snapdragon 7s Gen 2)
  - **FFDNet Screentone Denoiser W8A8** (`512×512` tiled, `INTER_AREA <= 1200 px`, ~0.50 s/page on Qualcomm NPU)
  - **6 Super-Resolution Upscalers (2× / 4×) W8A8 / W8A16** (`QuickSRNetLarge 4×`, `AnimeJaNai 2×`, `Ani4K 2×`, `Modern SPANimation 2×`, `Real-ESRGAN 2×/4×`)
  - **PaddleOCR v6 Line Detector 960 FP16** (`PP-OCRv6_manga` v0.3)
  - **YOLO Panel Detector FP16**
  - **YOLO11 Bubble Segmenter FP16**

### Multi-Model Detection Fusion & OCR
- **RT-DETR + NPU Detection Fusion (`DetectionFusion`)**:
  - Demotes INT8 RT-DETR (`detector-v4-s_int8.onnx`) and ONNX PaddleDet from `QUALCOMM_QNN_GPU` to `CPU_XNNPACK` to prevent QNN GPU numerical degradation.
  - Fuses RT-DETR detections with NPU **YOLO11 bubble masks** and **PaddleOCR text lines**, respecting **panel** and **bubble** boundaries to prevent cross-panel over-merging while filtering isolated single-line SFX noise.
- **Multi-Engine OCR** (`OcrModelCatalog`):
  - **CharSpot v2 Small & Nano** (`muscgab/manga-ocr-charspot`, Apache-2.0, ONNX CPU): **CharSpot v2 Small** (`model_fast.onnx`, 41.9 MB) is the **default OCR for Japanese**, paired with **CharSpot v2 Nano** (`model.onnx`, 7.8 MB) as a faster lightweight option. Includes on-disk ORT optimized graph caching, confidence filtering, mild unsharp mask on downscaled crops, large horizontal paragraph splitting, background ASCII noise filtering, and Japanese manga dakuten/heart normalization.
  - **OCR 48px CTC** (ONNX INT8 CPU with `+24 px` right-edge padding to prevent trailing character clipping + optional **LiteRT FP16 CPU `litert_xnnpack`** static-width buckets `192/384/768/1536` via `scripts/converters/convert_ocr48px_litert.py`). Available across all 12 OCR languages (`alphabet-all-v5.txt`, 19,264 tokens).
  - **PaddleOCR v6 small (`PP-OCRv6_manga` v0.3)** (LiteRT GPU across 5 width buckets 160–1600 + ONNX fallback with 19,053 symbols / 100% JIS X 0208 Level 1 & 2; **default OCR for Chinese**, also supports Japanese and English)
  - **ML Kit OCR** (default across Korean and all non-CJK Latin/Cyrillic languages)
- **Overlap, Watermark & Layout Hardening**: `BoxGeometry.findSpanningStripContainerIndices` suppresses spurious extreme-aspect-ratio vertical detector strips that cut across multiple speech bubbles, `TextLayoutPlanner` evaluates both horizontal and vertical obstacle slicing to prevent vertically stacked chat bubbles from colliding, and `ScanlatorWatermarkFilter` strips single- and multi-line scanlator credit footers and redistribution notices.
- **Automatic Script Detection**: detects page script (`ScriptLanguageDetector`) both for translation and for `AUTO` reading order (`RTL` vs `LTR`), with kana-count/ratio guards (`>= 6` kana and `>= 15%` CJK ratio) so stray Japanese SFX on Chinese pages never flip the whole page language while untagged Japanese titles still get proper manga RTL panel ordering.

### Translation, Inpainting & Typesetting
- **Translators**: **Google Translate** (with hardened `OkHttpClient` lifecycle so closing an instance never shuts down the shared executor), **ML Kit** (on-device), DeepL, and AI providers (Gemini, OpenRouter, DeepSeek, OpenAI-compatible, LM Studio).
- **On-Demand Fumeto**: the offline Fumeto neural translator is excluded from the default APK (~400 MB `arm64-v8a` preview APK after removing legacy MangaOCR Mobile and ONNX CPU colorizer) and can be downloaded on demand with SHA-256 verification (`FumetoModelDownloader`) or bundled at build time via `-PincludeFumeto=true`.
- **Neural Inpainting + Flat-Bubble Bypass**:
  - Runs **Manga LaMa FP16** and **AOT-GAN 512 FP16** on LiteRT GPU (with LiteRT CPU fallback and classical `FAST` mode via `BubbleMedianDiffusionFill` + OpenCV Telea).
  - **Flat-bubble fast-fill bypass** (`PushPullGradient.detectUniformRingFillColor`) in both `inpaintMaskedSquare` and `fillPatchesInPlace` fills solid white/cream/colored bubbles in <1 ms with zero neural gray haze.
- **Oval `BubbleMaskRle` Wrapping & Dark-Bubble Contrast**: `TextLayoutPlanner.fitTextInMask` validates per-line centered strips against curved speech-bubble masks so text fits naturally at larger font sizes inside oval balloons, while `RenderColorEstimator` (`DARK_BG_LUMA = 125f`) ensures legible white text over dark or saturated colored speech bubbles.

### On-Device Manga Colorization & Format Support
- **Upstream-Aligned LiteRT MCV2 Colorization Pipeline**:
  - **3 Native NHWC LiteRT Backends** (legacy 30.1 MB ONNX CPU colorizer removed): **LiteRT GPU FP16** (`>50 dB` parity vs FP32, default), **LiteRT NPU W8A16** (16-bit activations on Qualcomm/MediaTek NPU, `38.15 dB` e2e PSNR vs GPU FP16), and **LiteRT CPU W8 Dynamic** (`XNNPACK` universal fallback).
  - **FFDNet Screentone Pre-Denoising (On by Default on GPU/NPU)**: exact `INTER_AREA <= 1200 px` box-resampled pre-denoising (`ffdnet_512_w8a8.tflite` on NPU → `ffdnet_512_fp16.tflite` GPU → `ffdnet_fp16.onnx` CPU) cleanly dissolves halftone screentones (`~44%` high-frequency dot reduction in ~0.50 s/page) before colorization, matching `qweasdd/manga-colorization-v2`.
  - **8 MP Guided Joint-Bilateral AGSL Combine & Sky-Safe White Mask**: preserves crisp 8 MP black ink strokes (`gray <= 0.12`) while adopting 78% generator CIELAB `L*` lightness across midtones/screentones, neutralizes residual cream bleed inside white speech bubbles without bleaching colored skies/glows, tiles double-page spreads and webtoons seamlessly, supports signed `[-1, 1]` hint conditioning (unconditioned `0` by default), and auto-skips already-colored pages via `PageColorDetector`.
- **Native AVIF / JXL / HEIF Support in Translation & WebGPU**: `PageDecode` and `WebGpuTranslation` automatically fall back to `ca.mpreg.imagedecoder.ImageDecoder` (libvips) whenever Android `BitmapFactory` cannot decode `.avif`, `.jxl`, or `.heif` pages.

---

## Bundled & On-Device Models Overview

Every machine-learning model used in **HouriATVibe (HyoukanAT)** is linked below to its original upstream author/repository and weight source (see [docs/MODEL_SOURCES.md](docs/MODEL_SOURCES.md) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for full SHA-256 digests and conversion recipes):

| Stage | Bundled Asset(s) | Original Model & Upstream Source | Runtime / Backend | Fallback |
|---|---|---|---|---|
| **Page Text & Bubble Detection** | `detector-v4-s_int8.onnx` | [ogkalu/comic-text-and-bubble-detector](https://huggingface.co/ogkalu/comic-text-and-bubble-detector) ([RT-DETR](https://github.com/lyuwenyu/RT-DETR)) | ONNX `CPU_XNNPACK` | — |
| **Panel Detection** | `panel_detector_fp16.tflite` | [leoxs22/manga-panel-detector-yolo26n](https://huggingface.co/leoxs22/manga-panel-detector-yolo26n) ([Ultralytics YOLO](https://github.com/ultralytics/ultralytics)) | **LiteRT NPU** (Qualcomm / MediaTek) | `manga_panel_detector_int8.onnx` |
| **Bubble Segmentation** | `bubble_segmenter_fp16.tflite` | [huyvux3005/manga109-segmentation-bubble](https://huggingface.co/huyvux3005/manga109-segmentation-bubble) ([YOLO11-seg](https://github.com/ultralytics/ultralytics) · [Manga109](http://www.manga109.org/)) | **LiteRT NPU** (Qualcomm / MediaTek) | `manga109_bubble_int8.onnx` |
| **Text Line Detection** | `manga_det_960_fp16.tflite` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 ([PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR)) | **LiteRT NPU** (Qualcomm / MediaTek) | `det/inference.onnx` (`CPU_XNNPACK`) |
| **OCR — Japanese Default** | `charspot_v2_small.onnx` / `charspot_v2_nano.onnx` + `vocab.json` | [muscgab/manga-ocr-charspot](https://github.com/muscgab/manga-ocr-charspot) ([v2-small](https://huggingface.co/muscgab/manga-ocr-charspot-v2-small) · [v2-nano](https://huggingface.co/muscgab/manga-ocr-charspot-v2-nano)) | ONNX CPU (ORT disk cache) | — |
| **OCR — Chinese Default / Multi-lang** | `manga_rec_{160..1600}_fp16.tflite` (19,053 chars) | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 ([PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR)) | LiteRT GPU | `inference.onnx` (ONNX CPU) |
| **OCR — 12-Lang CTC Secondary** | `mit48pxctc_ocr_int8.onnx` + `alphabet-all-v5.txt` | [zyddnys/manga-image-translator](https://github.com/zyddnys/manga-image-translator) ([banned404/mit48pxctc-ocr-onnx](https://huggingface.co/banned404/mit48pxctc-ocr-onnx)) | ONNX CPU (`+24 px` pad) | Optional LiteRT FP16 CPU (`models/ocr-48px-ctc/litert/`) |
| **OCR & NMT — System SDK** | Google ML Kit Text Recognition v2 & Translate | [Google ML Kit Text Recognition](https://developers.google.com/ml-kit/vision/text-recognition/v2) · [ML Kit Translation](https://developers.google.com/ml-kit/language/translation) | On-device Google ML Kit | Cloud / AI translators |
| **Inpainting — Manga LaMa** | `manga_lama_fused_fp16.tflite` | [advimman/lama](https://github.com/advimman/lama) · [manga-image-translator (`lama_mpe`)](https://github.com/zyddnys/manga-image-translator) ([fp16 export](https://github.com/KimreneOuk/TachiyomiATVibe/releases/tag/inpainting-fp16-v1)) | LiteRT GPU + flat bypass | LiteRT CPU → Classical `FAST` |
| **Inpainting — AOT-GAN 512** | `aot_512_regen_gap_fp16.tflite` | [researchmm/AOT-GAN-for-Inpainting](https://github.com/researchmm/AOT-GAN-for-Inpainting) · [manga-image-translator](https://github.com/zyddnys/manga-image-translator) ([fp16 export](https://github.com/KimreneOuk/TachiyomiATVibe/releases/tag/inpainting-fp16-v1)) | LiteRT GPU + flat bypass | LiteRT CPU → Classical `FAST` |
| **Pre-Colorization Denoising** | `ffdnet_512_w8a8.tflite` (`sigma=25`, `<= 1200 px`) | [cszn/FFDNet](https://github.com/cszn/FFDNet) · [cszn/KAIR (`ffdnet_color.pth`)](https://github.com/cszn/KAIR/releases/tag/v1.0) | **LiteRT NPU** (UINT8 I/O, on by default) | `ffdnet_512_fp16.tflite` (GPU) → `ffdnet_fp16.onnx` (CPU) |
| **Manga Colorization v2** | `manga_colorize_litert_fp16.tflite` / `manga_colorize_litert_npu_w8a16.tflite` | [qweasdd/manga-colorization-v2](https://github.com/qweasdd/manga-colorization-v2) ([Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx)) | **LiteRT GPU FP16** (>50 dB, default) / **LiteRT NPU W8A16** | `manga_colorize_litert_w8a8.tflite` (LiteRT CPU W8) |
| **Upscaling — AnimeJaNai V3 (2×)** | `2x_animejanai_hd_v3_compact_w8a8.tflite` | [the-database/mpv-upscale-2x_animejanai](https://github.com/the-database/mpv-upscale-2x_animejanai) (`v3.0.0`) | **LiteRT NPU** (128×128 UINT8) | `2x_animejanai_hd_v3_compact.onnx` |
| **Upscaling — Modern SPANimation (2×)** | `2x_modern_spanimation_v1_w8a16.tflite` | [TNTwise/Models (`2x_ModernSpanimationV1`)](https://github.com/TNTwise/Models/releases/tag/2x_ModernSpanimationV1) ([SPAN](https://github.com/hongyuanyu/SPAN)) | **LiteRT NPU** (128×128 W8A16) | `2x_modern_spanimation_v1.onnx` |
| **Upscaling — Ani4K v2 Compact (2×)** | `2x_ani4k_v2_compact_w8a8.tflite` | [Sirosky/Upscale-Hub (`Ani4K-v2`)](https://github.com/Sirosky/Upscale-Hub/releases/tag/Ani4K-v2) | **LiteRT NPU** (128×128 UINT8) | `2x_ani4k_v2_compact.onnx` |
| **Upscaling — Real-ESRGAN AnimeVideo (2× / 4×)** | `2x_realesrgan_animevideo_xsx2_w8a8.tflite` / `4x_realesr_animevideov3_w8a8.tflite` | [xinntao/Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) ([v0.2.3.0](https://github.com/xinntao/Real-ESRGAN/releases/tag/v0.2.3.0) · [v0.2.5.0](https://github.com/xinntao/Real-ESRGAN/releases/tag/v0.2.5.0)) | **LiteRT NPU** (128×128 UINT8) | `2x_realesrgan_animevideo_xsx2.onnx` / `4x_realesr_animevideov3.onnx` |
| **Upscaling — QuickSRNetLarge (4×)** | `4x_quicksrnetlarge_w8a8.tflite` | [Qualcomm AI Hub — QuickSRNetLarge](https://aihub.qualcomm.com/models/quicksrnetlarge) ([AIMET Model Zoo](https://github.com/quic/aimet-model-zoo)) | **LiteRT NPU** (128×128 UINT8) | `4x_quicksrnetlarge_fp32.tflite` / `.onnx` |
| **WebGPU Reader Live Upscaler (2×)** | Embedded WGSL shader (`UpscalerArtCnn.kt`) | [Artoriuz/ArtCNN (`ArtCNN_C4F16`)](https://github.com/Artoriuz/ArtCNN) | Vulkan WebGPU compute (9-pass luma) | Catmull-Rom bicubic |
| **Offline JP→EN NMT (Optional)** | `fumeto/{encoder,decoder}.int8.onnx` | [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator) | On-demand download (`SHA-256`, ONNX CPU) | Optional `-PincludeFumeto=true` |

---

## Device Compatibility, NPU SoCs & Reference Benchmarks

### Minimum & Recommended Requirements
- **Architecture:** `arm64-v8a` (64-bit ARM)
- **Android Version:** Android 8.0 (API 26) minimum; **Android 12+ (API 31+)** recommended for LiteRT NPU SoC detection and AGSL colorization shaders.
- **RAM:** 6 GB minimum; **8 GB+ recommended** for Manga LaMa FP16 inpainting and optional offline Fumeto translation.
- **Storage:** ~1.5 GB free space (APK + extracted model cache + on-disk NPU compiled cache; ~2 GB if using Fumeto).

### Reference Device Performance — Redmi Note 13 Pro 5G
Measured on-device on a **Redmi Note 13 Pro 5G** (`Xiaomi 2312DRA50G`, **Snapdragon 7s Gen 2 / SM7435**, Hexagon HTP V73, Android 16) across text-dense comic/manga pages (`1280×1807` to `2039×2880`, including `.webp`, `.jpg`, and `.avif`):

| Pipeline Stage | Backend Used | Measured Avg Time / Page |
| --- | --- | ---: |
| **RT-DETR Text/Bubble Detection** | ONNX `CPU_XNNPACK` | ~0.34 – 0.43 s |
| **YOLO Panel Detection** | **LiteRT NPU** (`litert_npu_qualcomm`) | ~0.39 s |
| **PaddleOCR v6 Line Detection (960)** | **LiteRT NPU** (`litert_npu_qualcomm`) | ~0.48 s |
| **YOLO11 Bubble Segmentation** | **LiteRT NPU** (`litert_npu_qualcomm`) | ~0.65 s |
| **CharSpot v2 Nano (JP)** | ONNX CPU (40-page JP avg: normal / dense 10–28 blk) | ~0.31 s / ~1.04 s |
| **CharSpot v2 Small (JP Default)** | ONNX CPU (`model_fast.onnx`, 40-page JP avg: normal / dense) | ~0.44 s / ~1.32 s |
| **PaddleOCR v6 Recognition (EN / JP / ZH)** | LiteRT GPU (`litert_gpu_delegate`, 30-page trilingual avg) | ~1.17 – 1.55 s |
| **OCR 48px CTC INT8 (ZH / EN / JP)** | ONNX CPU (`+24 px` pad, 30-page trilingual avg) | ~5.39 – 10.17 s |
| **FFDNet Screentone Denoising (`<= 1200 px`)** | **LiteRT NPU** (`litert_npu_qualcomm` W8A8, 10-page B&W avg) | ~0.50 – 0.53 s |
| **Manga Colorization GPU FP16 + FFDNet (Default)** | **LiteRT GPU FP16** + **LiteRT NPU FFDNet** (10-page B&W avg) | ~2.18 s (~1.90 s w/o FFDNet) |
| **Manga Colorization NPU W8A16 + FFDNet** | **LiteRT NPU** (`litert_npu_qualcomm`) + **NPU FFDNet** (10-page B&W avg) | ~2.27 s |
| **Manga Colorization CPU W8 + FFDNet** | LiteRT XNNPACK CPU (4 threads) + **NPU FFDNet** (10-page B&W avg) | ~6.65 s |
| **Inpainting — Classical `FAST`** | CPU (`BubbleMedianDiffusion` + Telea) | ~2.86 s |
| **Inpainting — AOT-GAN 512 FP16** | LiteRT GPU (+ flat-bubble bypass) | ~6.37 s |
| **Inpainting — Manga LaMa FP16** | LiteRT GPU (+ flat-bubble bypass) | ~9.79 s |
| **Typesetting / Overlay Render** | Canvas (`Comic Neue Bold`, SIL OFL) | ~0.50 s |

*Note: First-run NPU compilation takes ~1–2.4 s per model and is cached on disk for subsequent sessions. Midrange/flagship SoCs newer than Snapdragon 7s Gen 2 (e.g. Snapdragon 8 Gen 2/3/Elite or Dimensity 8300/9300/9400) will generally run faster; older or non-NPU SoCs will be slower on GPU/CPU fallback.*

### Compatible Processors (SoCs) with NPU Acceleration

| Platform | NPU Runtime | Supported / Mapped SoCs | Representative Compatible Devices |
| --- | --- | --- | --- |
| **Qualcomm Snapdragon** | `litert-npu-runtime-qualcomm` (LiteRT 2.3.2) + QNN Runtime `2.52.0` | **Verified reference:** Snapdragon **7s Gen 2** (`SM7435`, HTP V73)<br>**Mapped Hexagon HTP family (V68–V81+):** Snapdragon **8 Elite Gen 5 / 8 Gen 5** (`SM8850`), **8 Elite** (`SM8750`), **8s Gen 4** (`SM8735`), **8 Gen 3** (`SM8650`, V75), **8s Gen 3** (`SM8635`), **8 Gen 2** (`SM8550`, V73), **8+ Gen 1** (`SM8475`, V69), **8 Gen 1** (`SM8450`, V69), **888 / 888+** (`SM8350`, V68), **7+ Gen 3** (`SM7675`), **7 Gen 3** (`SM7550`), **6 Gen 1** (`SM6450`) | **Redmi Note 13 Pro 5G** *(reference)*, POCO X6 / F5 / F6 / F7 series, Xiaomi 12 / 13 / 14 / 15 series, Samsung Galaxy S22 / S23 / S24 / S25 (Snapdragon), OnePlus 10 / 11 / 12 / 13, ROG Phone, RedMagic, Nothing Phone (2) |
| **MediaTek Dimensity** | `litert-npu-runtime-mediatek` (LiteRT 2.3.2, NeuroPilot APU) | **Dimensity** (`MT6xxx`) SoCs with vendor NeuroPilot NPU drivers (e.g. **Dimensity 9400 / 9300 / 9200 / 9000**, **8400 / 8300 / 8200 / 8100**, **7300 / 7200 / 7050**)* | Redmi Note 13 Pro+ 5G / Note 14 Pro, POCO X6 Pro / X7 Pro, Xiaomi 13T / 14T series, Vivo X100 / X200, OPPO Find X7 / X8, OnePlus Nord 3 |
| **Other ARM64 SoCs (No NPU Delegate)** | Automatic **LiteRT GPU** + **ONNX CPU XNNPACK** fallback | Google **Tensor** (G1–G4), Samsung **Exynos**, HiSilicon **Kirin**, older Snapdragon / Helio SoCs | Google Pixel 6 / 7 / 8 / 9, Samsung Galaxy A54 / A55 / S24 (Exynos), etc. *(all features work via GPU/CPU fallback)* |

*\*On MediaTek devices where OEM firmware omits NeuroPilot runtime libraries, the app automatically falls back to LiteRT GPU and ONNX CPU without crashing.*

---

## Building from Source

Requires **JDK 21**, **Python 3** (for model provisioning if not already present), and the **Android SDK**.

```sh
# Clean preview APK (arm64-v8a, without Fumeto, ~400 MB)
./gradlew :app:assemblePreview

# Optional: preview APK with Fumeto bundled
./gradlew :app:assemblePreview -PincludeFumeto=true

# Run JVM unit tests
./gradlew :app:testDebugUnitTest
```

On Windows PowerShell, use `.\gradlew.bat` with `$env:JAVA_HOME` pointing to JDK 21. APKs are written under `app/build/outputs/apk/preview/`.

---

## Upstream Features

<details>
  <summary>Features from Houri</summary>

- **Full EPUB & novel reader** — native book rendering (EPUB 2/3, typography, ruby, vertical writing, embedded fonts/CSS, continuous scroll, in-chapter search, character-based reading positions, custom imported fonts, book-aware settings, and `TextSource` extension API).
- **WebGPU reader** — Vulkan hardware-accelerated viewer with HDR (PQ/HLG/UltraHDR) tone-mapping, dynamic memory sizing, page transitions, custom LUTs, smart dark mode, e-ink preset, ArtCNN upscaling, and deterministic dual-page height matching.
- **Library & organization** — hierarchical subcategories, smart tracker-bound categories, per-category reader/update settings, smart scanlator deduplication, duplicate finder, bookmark colors, reread tracking, and lewd censoring.
- **Enhanced sources & trackers** — E-Hentai/ExHentai censorship tagging, MangaBaka / Anime-Planet / ComicK / Hikka trackers, sequel/prequel relations, FlareSolverr integration, self-updating extensions, private extension installer, and J2V8 + WASM runtime.
- **Extras** — cover-based dynamic Material You themes, webhooks, improved Discord RPC, hardened SQLCipher-capable database with rolling backups, and achievements.

</details>

<details>
  <summary>Features from TachiyomiATVibe</summary>

- Manual single-page, automatic reader, and queued chapter batch translation workflows.
- 2-layer translation architecture separating cleaned/colorized base images from rendered text overlays with instant original/translated toggling.
- Long webtoon sliding-window detection and cross-page seam stitching.
- Custom translation fonts, glossary support, and configurable translation providers (ML Kit, Google Translate, DeepL, Gemini, OpenRouter, DeepSeek, LM Studio).
- Reproducible model provisioning (`scripts/fetch_models.py`) with pinned sizes and SHA-256 verification.

</details>

<details>
  <summary>Features from Mihon / Tachiyomi & TachiyomiSY</summary>

- Online reading from extensions and local reading of downloaded chapters (`.cbz`, `.zip`, folders, `.epub`).
- Trackers: MyAnimeList, AniList, Kitsu, MangaUpdates, Shikimori, Bangumi.
- Feed tab, automatic webtoon detection, recommendations, source migration, saved searches, autoscroll, merge manga, custom source categories, and local/cloud backups.

</details>

---

## Credits & Lineage

Project lineage:
- **HouriATVibe (HyoukanAT)** ← **[Houri](https://github.com/PineappleTwilight/komikku-pineapple)** (← Komikku ← TachiyomiSY ← Mihon ← Tachiyomi) **+** **[TachiyomiATVibe](https://github.com/KimreneOuk/TachiyomiATVibe)** (← TachiyomiAT ← Mihon ← Tachiyomi).

Credits to Javier Tomás, the Mihon, Komikku, TachiyomiSY, TachiyomiAT, Houri, and TachiyomiATVibe teams and contributors. See [NOTICE](NOTICE) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) (where present) for third-party attribution and model weight licenses.

## Disclaimer

The developer(s) of this application have no affiliation with any content providers, and this application hosts zero content. Users are responsible for the sources and content they choose to access.

## License

    Copyright 2015 Javier Tomás

    Licensed under the Apache License, Version 2.0 (the "License");
    you may not use this file except in compliance with the License.
    You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.
