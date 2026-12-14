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
- **Multi-Engine OCR**:
  - **MangaOCR** (ONNX, prioritized default for Japanese vertical manga)
  - **PaddleOCR v6 small** (LiteRT GPU across 5 width buckets 160–1600 + ONNX fallback with R8 ProGuard protection for `PaddleOcrV6BatchExecutor`)
  - **OCR 48px CTC INT8** (ONNX)
  - **ML Kit OCR**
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
| **OCR (JP Default)** | `encoder.onnx` + `decoder_init/step.onnx` (MangaOCR) | ONNX CPU | — |
| **OCR (Multi-lang)** | `manga_rec_{160..1600}_fp16.tflite` (PaddleOCR v6) | LiteRT GPU | `inference.onnx` (ONNX CPU) |
| **OCR (Alt)** | `mit48pxctc_ocr_int8.onnx` / ML Kit OCR | ONNX CPU / ML Kit | — |
| **Inpainting** | `manga_lama_fused_fp16.tflite` / `aot_512_regen_gap_fp16.tflite` | LiteRT GPU + flat bypass | LiteRT CPU → Classical `FAST` |
| **Colorization** | `manga_colorize_litert_npu_w8a8.tflite` | **LiteRT NPU** (Qualcomm / MediaTek) | `manga_colorize_litert_w8a8.tflite` / `manga_colorize_int8.onnx` |
| **Offline NMT (Optional)** | Fumeto | On-demand download (`SHA-256`) | Optional `-PincludeFumeto=true` |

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
