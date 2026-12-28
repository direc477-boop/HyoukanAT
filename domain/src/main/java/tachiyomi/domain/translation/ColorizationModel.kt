package tachiyomi.domain.translation

/** MANGA_COLORIZATION_V2_LITERT_INT8 = MCV2 LiteRT XNNPACK W8 Dynamic-Range (universal fast CPU ~42 dB),
 *  MANGA_COLORIZATION_V2_LITERT_GPU_FP16 = MCV2 LiteRT GPU Delegate FP16 (>50 dB full-precision parity, CPU fallback),
 *  MANGA_COLORIZATION_V2_NPU_W8A8 = MCV2 Generic NPU W8A16 HQ (Qualcomm/MediaTek JIT NPU ~44 dB, GPU/CPU fallback). */
enum class ColorizationModel(val prefValue: String) {
    MANGA_COLORIZATION_V2_LITERT_INT8("MANGA_COLORIZATION_V2_LITERT_INT8"),
    MANGA_COLORIZATION_V2_LITERT_GPU_FP16("MANGA_COLORIZATION_V2_LITERT_GPU_FP16"),
    MANGA_COLORIZATION_V2_NPU_W8A8("MANGA_COLORIZATION_V2_NPU_W8A8"),
    ;

    companion object {
        val DEFAULT = MANGA_COLORIZATION_V2_LITERT_GPU_FP16

        fun fromPrefOrNull(value: String?): ColorizationModel? =
            entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) }
    }
}

/** Quality/resolution preset for LiteRT MCV2 colorization (`FAST` single-pass fast denoise,
 *  `QUALITY` standard `512x768`, `ULTRA` 2-stage hint-guided `2x2` panel-aware HD refinement). */
enum class ColorizationQualityPreset(val prefValue: String, val shortSidePx: Int) {
    FAST("FAST", 384),
    BALANCED("BALANCED", 448),
    QUALITY("QUALITY", 512),
    ULTRA("ULTRA", 1024),
    ;

    companion object {
        val DEFAULT = QUALITY
    }
}
