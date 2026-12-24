package tachiyomi.domain.translation

/**
 * Bundled on-device super-resolution models for manga, manhwa, and comic pages.
 *
 * Each model is packaged as a compact FP32 ONNX artifact under `assets/models/upscaling/`
 * (with optional `.tflite` FP16 LiteRT GPU/NPU acceleration when present).
 */
enum class UpscalingModel(
    val prefValue: String,
    val scale: Int,
    val onnxAssetPath: String,
    val tfliteAssetPath: String,
    val fileNameStem: String,
) {
    ANIMEJANAI_HD_V3_COMPACT_2X(
        prefValue = "ANIMEJANAI_HD_V3_COMPACT_2X",
        scale = 2,
        onnxAssetPath = "models/upscaling/2x_animejanai_hd_v3_compact.onnx",
        tfliteAssetPath = "models/upscaling/2x_animejanai_hd_v3_compact_w8a8.tflite",
        fileNameStem = "2x_animejanai_hd_v3_compact",
    ),
    MODERN_SPANIMATION_V1_2X(
        prefValue = "MODERN_SPANIMATION_V1_2X",
        scale = 2,
        onnxAssetPath = "models/upscaling/2x_modern_spanimation_v1.onnx",
        tfliteAssetPath = "models/upscaling/2x_modern_spanimation_v1_w8a16.tflite",
        fileNameStem = "2x_modern_spanimation_v1",
    ),
    ANI4K_V2_COMPACT_2X(
        prefValue = "ANI4K_V2_COMPACT_2X",
        scale = 2,
        onnxAssetPath = "models/upscaling/2x_ani4k_v2_compact.onnx",
        tfliteAssetPath = "models/upscaling/2x_ani4k_v2_compact_w8a8.tflite",
        fileNameStem = "2x_ani4k_v2_compact",
    ),
    REALESRGAN_ANIMEVIDEO_V2_2X(
        prefValue = "REALESRGAN_ANIMEVIDEO_V2_2X",
        scale = 2,
        onnxAssetPath = "models/upscaling/2x_realesrgan_animevideo_xsx2.onnx",
        tfliteAssetPath = "models/upscaling/2x_realesrgan_animevideo_xsx2_w8a8.tflite",
        fileNameStem = "2x_realesrgan_animevideo_xsx2",
    ),
    REALESRGAN_ANIMEVIDEO_V3_4X(
        prefValue = "REALESRGAN_ANIMEVIDEO_V3_4X",
        scale = 4,
        onnxAssetPath = "models/upscaling/4x_realesr_animevideov3.onnx",
        tfliteAssetPath = "models/upscaling/4x_realesr_animevideov3_w8a8.tflite",
        fileNameStem = "4x_realesr_animevideov3",
    ),
    QUICKSRNET_LARGE_4X(
        prefValue = "QUICKSRNET_LARGE_4X",
        scale = 4,
        onnxAssetPath = "models/upscaling/4x_quicksrnetlarge.onnx",
        tfliteAssetPath = "models/upscaling/4x_quicksrnetlarge_w8a8.tflite",
        fileNameStem = "4x_quicksrnetlarge",
    ),
    ;

    companion object {
        val DEFAULT = ANIMEJANAI_HD_V3_COMPACT_2X

        fun fromPrefOrNull(value: String?): UpscalingModel? =
            entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) }
    }
}
