# Third-Party Notices

This file records provenance and licensing status for:
1. Machine-learning model weights provisioned into `app/src/main/assets/models/` via [scripts/fetch_models.py](scripts/fetch_models.py) and [scripts/models.manifest](scripts/models.manifest) (or downloaded on demand).
2. Fonts bundled by the Android application.
3. Third-party native/binary runtime SDKs packaged in the APK.

The root application source code license is in [LICENSE](LICENSE) (Apache License 2.0). **Model weights, comic fonts, and proprietary runtime SDKs are NOT covered by Apache-2.0**; their individual upstream terms apply. SHA-256 digests identify exact bytes and do not establish redistribution permission. See [docs/MODEL_SOURCES.md](docs/MODEL_SOURCES.md) for full upstream URLs, byte sizes, and conversion recipes.

---

## 1. Machine-Learning Model Weights (Default Build — 42 Manifest Assets + WebGPU ArtCNN)

| Asset file (`app/src/main/assets/models/...`) | SHA-256 | Original model, provenance, and license status |
| --- | --- | --- |
| `detection/detector-v4-s_int8.onnx` | `5fe9e4f576e49d4e7e8b0e029d6d3cdc252abd4694113e1cae120e62c931ea79` | Pinned [ogkalu/comic-text-and-bubble-detector](https://huggingface.co/ogkalu/comic-text-and-bubble-detector) ([RT-DETR](https://github.com/lyuwenyu/RT-DETR)). Apache-2.0 declared upstream. |
| `detection/manga_panel_detector_int8.onnx` | `d7dcc9efbc0908f388697c9f8128374fbde5a2598bd2896ee87473ea4ff9bba7` | Derived from [leoxs22/manga-panel-detector-yolo26n](https://huggingface.co/leoxs22/manga-panel-detector-yolo26n) ([Ultralytics YOLO](https://github.com/ultralytics/ultralytics)). **Treated as AGPL-3.0** under Ultralytics' trained YOLO licensing terms (HF model card labels it Apache-2.0). See caveat below. |
| `detection/litert/panel_detector_fp16.tflite` | `0261045eeb252c65151f62c80f0c4b7db6e7447642184a279178b2d70bd99fd4` | LiteRT FP16 conversion of [leoxs22/manga-panel-detector-yolo26n](https://huggingface.co/leoxs22/manga-panel-detector-yolo26n) (provisioned via `litert-npu-models-v1` release asset). **Same AGPL-3.0 treatment** as the ONNX derivative above. |
| `segmentation/manga109_bubble_int8.onnx` | `a398f6482cbd9d8b2573763c91fbb858e3d4cd195b2c3be85c85f5802f9ddce9` | Derived from [huyvux3005/manga109-segmentation-bubble](https://huggingface.co/huyvux3005/manga109-segmentation-bubble) ([Ultralytics YOLO11-seg](https://github.com/ultralytics/ultralytics) · [Manga109](http://www.manga109.org/)). Model card declares Apache-2.0, but **Ultralytics AGPL-3.0 terms and Manga109 dataset terms remain unresolved**. |
| `segmentation/litert/bubble_segmenter_fp16.tflite` | `2d922f5aabd1bec13d09f7aa6dfbdb661eea8c13e63ef8cf08d12b0e5767343f` | LiteRT FP16 conversion of [huyvux3005/manga109-segmentation-bubble](https://huggingface.co/huyvux3005/manga109-segmentation-bubble) (provisioned via `litert-npu-models-v1` release asset). **Same unresolved Ultralytics AGPL-3.0 / Manga109 status** as above. |
| `inpainting/manga_lama_fused_fp16.tflite` | `cb37f4edc40f7df953f6f599a2dbb467fc1654d99b4fc42758be1cac0252365f` | LiteRT FP16 inpainting asset from [KimreneOuk/TachiyomiATVibe (`inpainting-fp16-v1`)](https://github.com/KimreneOuk/TachiyomiATVibe/releases/tag/inpainting-fp16-v1) (original architecture/models: [advimman/lama](https://github.com/advimman/lama) & [zyddnys/manga-image-translator](https://github.com/zyddnys/manga-image-translator)). Upstream model cards vary (Apache-2.0 / MIT) without a standalone license file; **checkpoint redistribution grant unverified**. |
| `inpainting/aot_512_regen_gap_fp16.tflite` | `da17c1cb341d994d54ca5a88a02cf59ef129e2081bff879fa3136b391b2e0087` | LiteRT FP16 AOT-GAN 512 asset from [KimreneOuk/TachiyomiATVibe (`inpainting-fp16-v1`)](https://github.com/KimreneOuk/TachiyomiATVibe/releases/tag/inpainting-fp16-v1) (original architecture/models: [researchmm/AOT-GAN-for-Inpainting](https://github.com/researchmm/AOT-GAN-for-Inpainting) & [zyddnys/manga-image-translator](https://github.com/zyddnys/manga-image-translator)). Upstream card declares MIT, but original `manga-image-translator` code is GPL-3.0; **checkpoint redistribution grant unverified**. |
| `ocr/charspot-v2/charspot_v2_small.onnx` | `8b1c47c01ae7bdf3504f358a3e170b69bb1a7e2d93e7374391d7d71b8ac112c0` | Pinned [muscgab/manga-ocr-charspot-v2-small](https://huggingface.co/muscgab/manga-ocr-charspot-v2-small) (`model_fast.onnx`, project: [muscgab/manga-ocr-charspot](https://github.com/muscgab/manga-ocr-charspot)). Apache-2.0 declared upstream. |
| `ocr/charspot-v2/charspot_v2_nano.onnx` | `32517d96e431a46f666a9ce57a7f183ebf3bbdd6f6f78eda414db06a32b7e3e8` | Pinned [muscgab/manga-ocr-charspot-v2-nano](https://huggingface.co/muscgab/manga-ocr-charspot-v2-nano) (`model.onnx`, project: [muscgab/manga-ocr-charspot](https://github.com/muscgab/manga-ocr-charspot)). Apache-2.0 declared upstream. |
| `ocr/charspot-v2/vocab.json` | `9f72fc7852b1432bcb61b3b94b2e4cd8abef52b01e9051550a6a3070e2b314d5` | Pinned [muscgab/manga-ocr-charspot-v2-small](https://huggingface.co/muscgab/manga-ocr-charspot-v2-small) vocabulary (`vocab.json`). Apache-2.0 declared upstream. |
| `ocr/ocr-48px-ctc/mit48pxctc_ocr_int8.onnx` | `d93b300ae032f1ee747db8322d7d6e5d05d15f7dc8c29f4d88fc9bc6cad9afa6` | Converted via `scripts/converters/convert_ocr48px_int8.py` from [banned404/mit48pxctc-ocr-onnx](https://huggingface.co/banned404/mit48pxctc-ocr-onnx) (`mit48pxctc_ocr.onnx`, original model: [zyddnys/manga-image-translator](https://github.com/zyddnys/manga-image-translator), GPL-3.0 code). **Checkpoint redistribution grant unverified.** |
| `ocr/ocr-48px-ctc/alphabet-all-v5.txt` | `c1295ae1962e69e35b5b225a0405d1f3432e368c9941d23bfd3acda12654da33` | Character dictionary paired with `mit48pxctc_ocr_int8.onnx` from [banned404/mit48pxctc-ocr-onnx](https://huggingface.co/banned404/mit48pxctc-ocr-onnx) / [zyddnys/manga-image-translator](https://github.com/zyddnys/manga-image-translator). |
| `ocr/paddle-v6-small/inference.onnx` | `ecf4156045b2e87d45158768852afeb210c5f2e8fc4dbfdb4bb4e5836b136c8d` | Pinned [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 FP16 recognition model ([PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR)). Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/det/inference.onnx` | `97c434ae8deaad83513fb132b605d5085a3af8ffac2cb15e2aa096815c206172` | Pinned [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 FP32 detection model ([PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR)). Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/PP-OCRv6_small_rec.txt` | `4f0f8971ecb95e3a4d278985d6eaac154413e81fda0b4c941db17389580e9e9b` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 character dictionary (`ppocrv6_dict.txt`, 19,053 symbols). Apache-2.0. |
| `ocr/paddle-v6-small/litert/manga_det_960_fp16.tflite` | `0d618c5f4bee316dd04d91a30eb3a484b8d73b1ebdade2f6dc232fb7ac7c93a9` | Optimized LiteRT FP16 PP-OCRv6 v0.3 detector converted from [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3. Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_160_fp16.tflite` | `d240053b135ca52f0277f76a797dd31cc79af5158d11400e1863de59732f8302` | Optimized LiteRT FP16 PP-OCRv6 v0.3 recognizer (160px bucket) from [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga). Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_320_fp16.tflite` | `466fe53a89fce7cd3734c768d4c849967f243d4b4c268acf783028ccb0e52346` | Optimized LiteRT FP16 PP-OCRv6 v0.3 recognizer (320px bucket) from [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga). Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_480_fp16.tflite` | `126c2e147a3db4134336861a2a022e4ab7397aed0084d4829da7d97b9b476a4e` | Optimized LiteRT FP16 PP-OCRv6 v0.3 recognizer (480px bucket) from [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga). Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_640_fp16.tflite` | `d703ed4791e91cf94170246716218a32374a7a6ad460952190f534fa7e4ac69e` | Optimized LiteRT FP16 PP-OCRv6 v0.3 recognizer (640px bucket) from [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga). Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/manga_rec_1600_fp16.tflite` | `982db4cc562457772c66cc1e276b6cb92ea52b04e5682020a4937bafe80fd6a6` | Optimized LiteRT FP16 PP-OCRv6 v0.3 recognizer (1600px bucket) from [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga). Apache-2.0 declared upstream. |
| `ocr/paddle-v6-small/litert/PP-OCRv6_small_rec.txt` | `4f0f8971ecb95e3a4d278985d6eaac154413e81fda0b4c941db17389580e9e9b` | [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 character dictionary copy for LiteRT bundle. Apache-2.0. |
| `coloring/manga_colorize_litert_w8a8.tflite` | `b8d2ed64eebea223f22467e9cd9c7e0b738f0ea91058c625b10d80602bdbd470` | Converted via `scripts/converters/convert_colorizer_litert.py --mode w8_dynamic` (native NHWC 512×768) from [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx) (original model: [qweasdd/manga-colorization-v2](https://github.com/qweasdd/manga-colorization-v2)). **Checkpoint license / redistribution terms unverified.** |
| `coloring/manga_colorize_litert_fp16.tflite` | `95bb6d0a3727f34f1aec4586fad35679bc7a14305408c9c137705c9ced0633d1` | Converted via `scripts/converters/convert_colorizer_litert.py --mode fp16` (native NHWC 512×768) from [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx) (original model: [qweasdd/manga-colorization-v2](https://github.com/qweasdd/manga-colorization-v2)). **Checkpoint license / redistribution terms unverified.** |
| `coloring/manga_colorize_litert_npu_w8a16.tflite` | `073c03623d9c32995cbc1b42ca1473debf9f204a7f6e3fc095be76e9921a8a58` | Converted via `scripts/converters/convert_colorizer_litert.py --mode w8a16` (native NHWC 512×768, 16-bit activations) from [Faridzar/manga-colorization-v2-onnx](https://huggingface.co/Faridzar/manga-colorization-v2-onnx) (original model: [qweasdd/manga-colorization-v2](https://github.com/qweasdd/manga-colorization-v2)). **Checkpoint license / redistribution terms unverified.** |
| `coloring/ffdnet_{fp16.onnx,512_fp16.tflite,512_w8a8.tflite}` | see `docs/MODEL_SOURCES.md` | Converted via `scripts/converters/convert_ffdnet.py` (`sigma=25`) from [cszn/KAIR (`ffdnet_color.pth`)](https://github.com/cszn/KAIR/releases/tag/v1.0) (original model: [cszn/FFDNet](https://github.com/cszn/FFDNet)). Apache-2.0 (`cszn/KAIR`). |
| `upscaling/2x_animejanai_hd_v3_compact{.onnx,_w8a8.tflite}` | see `docs/MODEL_SOURCES.md` | Derived from [the-database/mpv-upscale-2x_animejanai](https://github.com/the-database/mpv-upscale-2x_animejanai) (`v3.0.0`). Check upstream release terms. |
| `upscaling/2x_modern_spanimation_v1{.onnx,_w8a16.tflite}` | see `docs/MODEL_SOURCES.md` | Derived from [TNTwise/Models (`2x_ModernSpanimationV1`)](https://github.com/TNTwise/Models/releases/tag/2x_ModernSpanimationV1) (architecture: [hongyuanyu/SPAN](https://github.com/hongyuanyu/SPAN)). Check upstream release terms. |
| `upscaling/2x_ani4k_v2_compact{.onnx,_w8a8.tflite}` | see `docs/MODEL_SOURCES.md` | Derived from [Sirosky/Upscale-Hub (`Ani4K-v2`)](https://github.com/Sirosky/Upscale-Hub/releases/tag/Ani4K-v2). Check upstream release terms. |
| `upscaling/{2x_realesrgan_animevideo_xsx2,4x_realesr_animevideov3}*` | see `docs/MODEL_SOURCES.md` | Derived from [xinntao/Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) (`v0.2.3.0` / `v0.2.5.0`). BSD-3-Clause. |
| `upscaling/4x_quicksrnetlarge{.onnx,_fp32.tflite,_w8a8.tflite}` | see `docs/MODEL_SOURCES.md` | Extracted from [Qualcomm AI Hub — QuickSRNetLarge](https://aihub.qualcomm.com/models/quicksrnetlarge) ([quic/aimet-model-zoo](https://github.com/quic/aimet-model-zoo)). BSD-3-Clause. |
| Embedded WGSL shader (`UpscalerArtCnn.kt`) | source-embedded | Regenerated 8×8 WGSL compute shader from [Artoriuz/ArtCNN (`ArtCNN_C4F16`)](https://github.com/Artoriuz/ArtCNN) in `external/webgpuviewer-houri`. Check upstream license terms. |

---

## 2. Optional / On-Demand Model Weights (Excluded from Default APK — 4 Assets)

Excluded by default unless compiled with `-PincludeFumeto=true`; downloaded on demand at runtime by `FumetoModelDownloader` with SHA-256 verification.

| Asset file (`app/src/main/assets/models/...`) | SHA-256 | Provenance and license status |
| --- | --- | --- |
| `fumeto/encoder.int8.onnx` | `55f914d801a3b5259b5ce556017dc2ba8a8d692fb8d6d6005d7dbed6c1387c0e` | Pinned [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator) (INT8 encoder). Check upstream Hugging Face model card terms before redistributing. |
| `fumeto/decoder.int8.onnx` | `f49ca242e7bf58d32a8603c834c7763653df74b9c2babc51f30112ea23034bbf` | Pinned [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator) (INT8 decoder). Check upstream model card terms before redistributing. |
| `fumeto/enc-vocab.tsv` | `5f4df73aae37f9e330d028fc48f3a3574189d9699b043fca8859c610b3e107ed` | Extracted from [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator) `tokenizer.json` via `scripts/converters/extract_unigram_vocab.py`. |
| `fumeto/spm-pieces.txt` | `88c9bdf70758536dea94450ae14aaa2ab79197b0813095c02d9179c02bc67c5a` | Extracted from [fumetodev/fumetotranslate-manga-ja-translator](https://huggingface.co/fumetodev/fumetotranslate-manga-ja-translator) `decoder-spm.model` via `scripts/converters/extract_spm_pieces.py`. |

---

## 3. Bundled Fonts

### Comic / Translation Overlay Font (`app/src/main/res/font/`)

| Asset file | SHA-256 | Provenance and license status |
| --- | --- | --- |
| `app/src/main/res/font/comic_neue_bold.ttf` | `3e7e5fccfd7e0788f317b43312151c1bd5cf058c9697a8d83eac3939050bd61e` | Comic Neue Bold (Copyright 2014 The Comic Neue Project Authors, `google/fonts/ofl/comicneue`). Licensed under **SIL Open Font License 1.1**; full license text bundled at `app/src/main/assets/licenses/comicneue-OFL.txt`. Replaces the former unverified personal-use fonts (`animeace.ttf`, `comic_book.otf`, `manga_master_bb.ttf`). |

### Novel / EPUB Reader Fonts (`app/src/main/assets/novel-fonts/`)

All 16 bundled novel fonts (`atkinsonhyperlegiblenext.ttf`, `bitter.ttf`, `caveat.ttf`, `crimsonpro.ttf`, `inter.ttf`, `jetbrainsmono.ttf`, `karla.ttf`, `literata.ttf`, `lora.ttf`, `opensans.ttf`, `playfairdisplay.ttf`, `rubik.ttf`, `sourcecodepro.ttf`, `sourcesans3.ttf`, `sourceserif4.ttf`, `vollkorn.ttf`) are licensed under the **SIL Open Font License 1.1**; their full license texts are bundled verbatim under `app/src/main/assets/novel-fonts/licenses/*-OFL.txt`.

---

## 4. Third-Party Native & Binary Runtime SDKs

The following native/binary dependencies are packaged in the APK under their own terms (separate from Apache-2.0):

| Dependency | Version | License / Terms | Notes |
| --- | --- | --- | --- |
| `com.qualcomm.qti:qnn-runtime` | `2.52.0` | **Proprietary (Qualcomm)** | Bundles `libQnnHtp*.so`, `libQnnGpu.so`, `libQnnSystem.so`, and Hexagon HTP skels. Subject to Qualcomm QNN SDK license terms. |
| `com.google.ai.edge.litert:litert-npu-runtime-qualcomm` | `2.3.2` | **Proprietary / Non-FOSS (Google / Qualcomm)** | Qualcomm NPU delegate runtime for LiteRT. |
| `com.google.ai.edge.litert:litert-npu-runtime-mediatek` | `2.3.2` | **Proprietary / Non-FOSS (Google / MediaTek)** | MediaTek NeuroPilot NPU delegate runtime for LiteRT. |
| `com.google.mlkit:text-recognition*` & `translate` | `16.0.1` / `17.0.3` | **Proprietary (Google ML Kit Terms of Service)** | On-device OCR and translation libraries. |
| `com.google.ai.edge.litert:litert` & `litert-gpu` | `2.3.2` | Apache-2.0 | Core LiteRT CPU/GPU runtimes. |
| `com.microsoft.onnxruntime:onnxruntime-android-qnn` | `1.28.0` | MIT | ONNX Runtime mobile library with QNN EP bindings. |
| `org.opencv:opencv` | `4.9.0` | Apache-2.0 | Computer vision / classical inpainting primitives. |
| `ca.mpreg:imagedecoder` | `18` | LGPL-2.1 (libvips / native decoders) | Dynamically linked native library (`libimagedecoder.so`) for AVIF/JXL/HEIF/WebP decoding. |
| `net.zetetic:sqlcipher-android` (`sylibs.sqlcipher`) | pinned in `gradle/` | BSD-style | Encrypted SQLite support. |

---

## 5. Key Compliance Caveats

1. **Panel Detector (AGPL-3.0):** `manga_panel_detector_int8.onnx` and `panel_detector_fp16.tflite` are derived from `leoxs22/manga-panel-detector-yolo26n`. Although the Hugging Face card labels the checkpoint Apache-2.0, Ultralytics' published licensing terms treat trained YOLO models as **AGPL-3.0** by default. This repository records that AGPL-3.0 determination; redistributing these weights in a public APK requires AGPL-3.0 compliance or replacing/excluding them.
2. **Bubble Segmenter (Ultralytics + Manga109):** `manga109_bubble_int8.onnx` and `bubble_segmenter_fp16.tflite` have unresolved Ultralytics YOLO licensing status and Manga109 dataset terms (historically academic/non-commercial).
3. **Inpainting, Colorization, and MIT-48px Checkpoints:** Upstream model cards lack standalone redistribution license files for the trained weights. Do not assume Apache-2.0 redistribution rights for public APK releases without upstream verification.
