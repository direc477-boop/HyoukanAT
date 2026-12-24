package tachiyomi.domain.translation

/** MANGA_COLORIZATION_V2_LITERT_INT8 = MCV2 LiteRT XNNPACK W8A8 (universal fast CPU ~3.8x),
 *  MANGA_COLORIZATION_V2_NPU_W8A8 = MCV2 Generic NPU W8A8 (Qualcomm/MediaTek JIT NPU, fallback),
 *  MANGA_COLORIZATION_V2_ONNX_CPU = MCV2 ONNX CPU INT8/FP32 (universal ARM64). */
enum class ColorizationModel(val prefValue: String) {
    MANGA_COLORIZATION_V2_LITERT_INT8("MANGA_COLORIZATION_V2_LITERT_INT8"),
    MANGA_COLORIZATION_V2_NPU_W8A8("MANGA_COLORIZATION_V2_NPU_W8A8"),
    MANGA_COLORIZATION_V2_ONNX_CPU("MANGA_COLORIZATION_V2_ONNX_CPU"),
    ;

    companion object {
        val DEFAULT = MANGA_COLORIZATION_V2_ONNX_CPU

        fun fromPrefOrNull(value: String?): ColorizationModel? =
            entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) }
    }
}

/** Resolution preset for CPU/ONNX colorization work dimensions. */
enum class ColorizationQualityPreset(val prefValue: String, val shortSidePx: Int) {
    FAST("FAST", 384),
    BALANCED("BALANCED", 448),
    QUALITY("QUALITY", 512),
    ;

    companion object {
        val DEFAULT = QUALITY
    }
}
