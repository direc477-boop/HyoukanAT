package eu.kanade.presentation.translation

import androidx.compose.runtime.Composable
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.components.SelectorOption
import eu.kanade.translation.engines.translator.AiTranslatorKind
import eu.kanade.translation.engines.translator.StandardTranslatorKind
import tachiyomi.domain.translation.AiEngine
import tachiyomi.domain.translation.ColorizationModel
import tachiyomi.domain.translation.ColorizationQualityPreset
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.OcrModel
import tachiyomi.domain.translation.StandardEngine
import tachiyomi.domain.translation.UpscalingModel
import tachiyomi.i18n.at.ATMR
import tachiyomi.presentation.core.i18n.stringResource

/** Option lists shared by the reader translation sheet and the batch dialog. */

internal val standardEngineOptions: List<SelectorOption<StandardEngine>> =
    StandardTranslatorKind.entries.map { kind ->
        SelectorOption(
            value = StandardEngine.valueOf(kind.name),
            label = kind.label,
        )
    }

internal val aiProviderOptions: List<SelectorOption<AiEngine>> =
    AiTranslatorKind.entries.map { kind ->
        SelectorOption(
            value = kind.engine,
            label = kind.label,
        )
    }

@Composable
internal fun ocrModelOptions(): List<SelectorOption<OcrModel>> = listOf(
    SelectorOption(
        value = OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL,
        label = "CharSpot v2 Small",
        subtitle = "Manga JA alta precisión (1 pasada, sin bucles)",
    ),
    SelectorOption(
        value = OcrModel.MANGA_OCR_CHARSPOT_V2_NANO,
        label = "CharSpot v2 Nano",
        subtitle = "Manga JA ultrarrápido (~7.8 MB, 1 pasada)",
    ),
    SelectorOption(
        value = OcrModel.PADDLEOCR_V6_SMALL,
        label = "PaddleOCR v6",
        subtitle = stringResource(ATMR.strings.reader_translation_ocr_paddle_summary),
    ),
    SelectorOption(
        value = OcrModel.OCR_48PX_CTC,
        label = "OCR 48px CTC",
        subtitle = "Manga CJK/EN CTC (sin bucles)",
    ),
    SelectorOption(
        value = OcrModel.MANGAOCR,
        label = "Manga-OCR",
        subtitle = stringResource(ATMR.strings.reader_translation_ocr_mangaocr_summary),
    ),
    SelectorOption(
        value = OcrModel.MLKIT,
        label = "Google MLKit",
        subtitle = stringResource(ATMR.strings.reader_translation_ocr_mlkit_summary),
    ),
)

@Composable
internal fun neuralInpaintOptions(): List<SelectorOption<NeuralInpaintModel>> = listOf(
    SelectorOption(NeuralInpaintModel.AOT_GAN, "AOT-GAN", "512px High Speed (Default)"),
    SelectorOption(NeuralInpaintModel.LAMA_LITERT_GPU, "Manga LaMa", "LiteRT GPU Accelerated"),
)

/** Selectable colorization models — single source shared by reader sheet and settings screens. */
internal val colorizationModelValues: List<ColorizationModel> = listOf(
    ColorizationModel.MANGA_COLORIZATION_V2_NPU_W8A8,
    ColorizationModel.MANGA_COLORIZATION_V2_LITERT_GPU_FP16,
    ColorizationModel.MANGA_COLORIZATION_V2_LITERT_INT8,
    ColorizationModel.MANGA_COLORIZATION_V2_ONNX_CPU,
)

@Composable
internal fun colorizationModelOptions(): List<SelectorOption<ColorizationModel>> =
    colorizationModelValues.map { value ->
        when (value) {
            ColorizationModel.MANGA_COLORIZATION_V2_ONNX_CPU -> SelectorOption(
                value = value,
                label = "MCV2 Original (ONNX CPU)",
                subtitle = "Resolución dinámica · Pesos W8 + Activaciones FP32",
            )
            ColorizationModel.MANGA_COLORIZATION_V2_LITERT_INT8 -> SelectorOption(
                value = value,
                label = "MCV2 LiteRT CPU HQ",
                subtitle = "512×768 XNNPACK W8 + FP32 (~41 dB · Rápido y bajo consumo RAM)",
            )
            ColorizationModel.MANGA_COLORIZATION_V2_LITERT_GPU_FP16 -> SelectorOption(
                value = value,
                label = "MCV2 LiteRT GPU (FP16 Ultra)",
                subtitle = "512×768 GPU OpenCL/GLES FP16 (>50 dB máxima fidelidad · Fallback CPU)",
            )
            ColorizationModel.MANGA_COLORIZATION_V2_NPU_W8A8 -> SelectorOption(
                value = value,
                label = "MCV2 LiteRT NPU (W8A16 HQ)",
                subtitle = "512×768 Activaciones 16-bit (Snapdragon / MediaTek NPU · Fallback GPU/CPU)",
            )
        }
    }

@Composable
internal fun upscalingModelOptions(): List<SelectorOption<UpscalingModel>> = listOf(
    SelectorOption(
        value = UpscalingModel.ANIMEJANAI_HD_V3_COMPACT_2X,
        label = stringResource(ATMR.strings.pref_upscaling_model_animejanai_2x),
        subtitle = "SRVGGNetCompact · Líneas nítidas y webtoon (Por defecto)",
    ),
    SelectorOption(
        value = UpscalingModel.MODERN_SPANIMATION_V1_2X,
        label = stringResource(ATMR.strings.pref_upscaling_model_spanimation_2x),
        subtitle = "SPAN · Alta fidelidad en líneas y tramas",
    ),
    SelectorOption(
        value = UpscalingModel.ANI4K_V2_COMPACT_2X,
        label = stringResource(ATMR.strings.pref_upscaling_model_ani4k_2x),
        subtitle = "SRVGGNetCompact · Restauración equilibrada de scans",
    ),
    SelectorOption(
        value = UpscalingModel.REALESRGAN_ANIMEVIDEO_V2_2X,
        label = stringResource(ATMR.strings.pref_upscaling_model_realesrgan_2x),
        subtitle = "Real-ESRGAN Compact · Oficial 2× ligero",
    ),
    SelectorOption(
        value = UpscalingModel.REALESRGAN_ANIMEVIDEO_V3_4X,
        label = stringResource(ATMR.strings.pref_upscaling_model_realesrgan_4x),
        subtitle = "Real-ESRGAN Compact · 4× para scans de muy baja resolución",
    ),
    SelectorOption(
        value = UpscalingModel.QUICKSRNET_LARGE_4X,
        label = stringResource(ATMR.strings.pref_upscaling_model_quicksrnet_4x),
        subtitle = "QuickSRNetLarge · Genérico 4× acelerado por LiteRT NPU / GPU (fallback ONNX)",
    ),
)
