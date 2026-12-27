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
- **NPU-accelerated models** (with automatic GPU/CPU and original `.onnx` fallbacks):
  - **Manga Colorization W8A8** (`512×768`, ~1.13 s/page avg on Snapdragon 7s Gen 2 / Hexagon HTP V73)
  - **PaddleOCR v6 Line Detector 960 FP16**
  - **YOLO Panel Detector FP16**
  - **YOLO11 Bubble Segmenter FP16**

### Multi-Model Detection Fusion & OCR
- **RT-DETR + NPU Detection Fusion (`DetectionFusion`)**:
  - Demotes INT8 RT-DETR (`detector-v4-s_int8.onnx`) and ONNX PaddleDet from `QUALCOMM_QNN_GPU` to `CPU_XNNPACK` to prevent QNN GPU numerical degradation.
  - Fuses RT-DETR detections with NPU **YOLO11 bubble masks** and **PaddleOCR text lines**, respecting **panel** and **bubble** boundaries to prevent cross-panel over-merging while filtering isolated single-line SFX noise.
- **Multi-Engine OCR** (`OcrModelCatalog`):
  - **CharSpot v2 Small & Nano** (`muscgab/manga-ocr-charspot`, Apache-2.0, ONNX CPU): **CharSpot v2 Small** (`model_fast.onnx`, 41.9 MB) is the **default OCR for Japanese**, paired with **CharSpot v2 Nano** (`model.onnx`, 7.8 MB) as a faster lightweight option. Includes on-disk ORT optimized graph caching, confidence filtering, mild unsharp mask on downscaled crops, large horizontal paragraph splitting, background ASCII noise filtering, and Japanese manga dakuten/heart normalization.
  - **MangaOCR** (ONNX CPU, Japanese alternative)
  - **OCR 48px CTC** (ONNX INT8 CPU with `+24 px` right-edge padding to prevent trailing character clipping + optional **LiteRT FP16 CPU `litert_xnnpack`** static-width buckets `192/384/768/1536` via `scripts/converters/convert_ocr48px_litert.py`). Available across all 12 OCR languages (`alphabet-all-v5.txt`, 19,264 tokens).
  - **PaddleOCR v6 small** (LiteRT GPU across 5 width buckets 160–1600 + ONNX fallback with R8 ProGuard protection for `PaddleOcrV6BatchExecutor`; supports Chinese, Japanese, and English)
  - **ML Kit OCR** (default across all non-Japanese languages)
- **Overlap & Layout Hardening**: `BoxGeometry.findSpanningStripContainerIndices` suppresses spurious extreme-aspect-ratio vertical detector strips that cut across multiple speech bubbles, and `TextLayoutPlanner` evaluates both horizontal and vertical obstacle slicing to prevent vertically stacked chat bubbles from colliding.
- **Automatic Script Detection**: detects page script (`ScriptLanguageDetector`) both for translation and for `AUTO` reading order (`RTL` vs `LTR`), so untagged Japanese titles (without `[Japanese]` in the folder name) still get proper manga RTL panel ordering.

### Translation, Inpainting & Typesetting
- **Translators**: **Google Translate** (with hardened `OkHttpClient` lifecycle so closing an instance never shuts down the shared executor), **ML Kit** (on-device), DeepL, and AI providers (Gemini, OpenRouter, DeepSeek, OpenAI-compatible, LM Studio).
- **On-Demand Fumeto**: the offline Fumeto neural translator is excluded from the default APK (~495 MB `arm64-v8a` preview APK) and can be downloaded on demand with SHA-256 verification (`FumetoModelDownloader`) or bundled at build time via `-PincludeFumeto=true`.
- **Neural Inpainting + Flat-Bubble Bypass**:
  - Runs **Manga LaMa FP16** and **AOT-GAN 512 FP16** on LiteRT GPU (with LiteRT CPU fallback and classical `FAST` mode via `BubbleMedianDiffusionFill` + OpenCV Telea).
  - **Flat-bubble fast-fill bypass** (`PushPullGradient.detectUniformRingFillColor`) in both `inpaintMaskedSquare` and `fillPatchesInPlace` fills solid white/cream/colored bubbles in <1 ms with zero neural gray haze.
- **Oval `BubbleMaskRle` Wrapping**: `TextLayoutPlanner.fitTextInMask` validates per-line centered strips against curved speech-bubble masks so text fits naturally at larger font sizes inside oval balloons.

### On-Device Manga Colorization & Format Support
- **3 Colorization Backends**: **LiteRT NPU W8A8** (fast), **LiteRT HQ**, and **ONNX CPU INT8** (fallback), with **PageColorDetector** to automatically skip already-colored pages while colorizing monochrome and sepia/cream comics, plus AGSL/CPU chroma combining and bilateral smoothing.
- **Native AVIF / JXL / HEIF Support in Translation & WebGPU**: `PageDecode` and `WebGpuTranslation` automatically fall back to `ca.mpreg.imagedecoder.ImageDecoder` (libvips) whenever Android `BitmapFactory` cannot decode `.avif`, `.jxl`, or `.heif` pages.

---

## Bundled Models Overview (Default APK, without Fumeto)

| Stage | Model | Runtime / Backend | Fallback |
|---|---|---|---|
| **Page Text Detection** | `detector-v4-s_int8.onnx` (RT-DETR) | ONNX `CPU_XNNPACK` | — |
| **Panel Detection** | `panel_detector_fp16.tflite` (YOLO) | **LiteRT NPU** (Qualcomm / MediaTek) | `manga_panel_detector_int8.onnx` |
| **Bubble Segmentation** | `bubble_segmenter_fp16.tflite` (YOLO11-seg) | **LiteRT NPU** (Qualcomm / MediaTek) | `manga109_bubble_int8.onnx` |
| **Text Line Detection** | `manga_det_960_fp16.tflite` (PaddleDet) | **LiteRT NPU** (Qualcomm / MediaTek) | `det/inference.onnx` (`CPU_XNNPACK`) |
| **OCR (JP Default)** | `charspot_v2_small.onnx` / `charspot_v2_nano.onnx` + `vocab.json` (CharSpot v2) | ONNX CPU (ORT disk cache) | `MangaOCR` (`encoder/decoder_*.onnx`) |
| **OCR (JP Alt)** | `encoder.onnx` + `decoder_init/step.onnx` (MangaOCR) | ONNX CPU | — |
| **OCR (Multi-lang)** | `manga_rec_{160..1600}_fp16.tflite` (PaddleOCR v6) | LiteRT GPU | `inference.onnx` (ONNX CPU) |
| **OCR (Alt / Secondary)** | `mit48pxctc_ocr_int8.onnx` / ML Kit OCR | ONNX CPU (`+24 px` pad) / ML Kit | Optional LiteRT FP16 CPU (`models/ocr-48px-ctc/litert/`) |
| **Inpainting** | `manga_lama_fused_fp16.tflite` / `aot_512_regen_gap_fp16.tflite` | LiteRT GPU + flat bypass | LiteRT CPU → Classical `FAST` |
| **Colorization** | `manga_colorize_litert_npu_w8a16.tflite` / `manga_colorize_litert_fp16.tflite` | **LiteRT NPU W8A16** (48.72 dB) / **LiteRT GPU FP16** | `manga_colorize_litert_w8a8.tflite` (41.99 dB) / `manga_colorize_int8.onnx` |
| **Offline NMT (Optional)** | Fumeto | On-demand download (`SHA-256`) | Optional `-PincludeFumeto=true` |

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
| **MangaOCR Recognition (JP)** | ONNX CPU (40-page JP avg / dense 10-page avg) | ~1.04 s / ~2.61 s |
| **OCR 48px CTC INT8 (ZH / EN / JP)** | ONNX CPU (`+24 px` pad, 30-page trilingual avg) | ~5.39 – 10.17 s |
| **Manga Colorization W8A8 (512×768)** | **LiteRT NPU** (`litert_npu_qualcomm`, 30-page avg) | ~1.13 – 1.23 s |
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
# Clean preview APK (arm64-v8a, without Fumeto, ~495 MB)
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
