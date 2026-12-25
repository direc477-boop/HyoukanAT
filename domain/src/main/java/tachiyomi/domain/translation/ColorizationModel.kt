package tachiyomi.domain.translation

/** MANGA_COLORIZATION_V2_LITERT_INT8 = MCV2 LiteRT XNNPACK W8 Dynamic-Range (universal fast CPU ~41 dB),
 *  MANGA_COLORIZATION_V2_LITERT_GPU_FP16 = MCV2 LiteRT GPU Delegate FP16 (>50 dB full-precision parity, CPU fallback),
 *  MANGA_COLORIZATION_V2_NPU_W8A8 = MCV2 Generic NPU W8A16 HQ (Qualcomm/MediaTek JIT NPU ~43+ dB, GPU/CPU fallback),
 *  MANGA_COLORIZATION_V2_ONNX_CPU = MCV2 ONNX CPU INT8/FP32 (dynamic resolution ARM64). */
enum class ColorizationModel(val prefValue: String) {
    MANGA_COLORIZATION_V2_LITERT_INT8("MANGA_COLORIZATION_V2_LITERT_INT8"),
    MANGA_COLORIZATION_V2_LITERT_GPU_FP16("MANGA_COLORIZATION_V2_LITERT_GPU_FP16"),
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
