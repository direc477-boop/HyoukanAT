package eu.kanade.translation.processing

/** Time limits for page operations owned by [TranslationProcessor]. */
internal object TranslationProcessingTimeouts {
    const val SINGLE_PAGE_TIMEOUT_MS = 120_000L
    const val ONNX_PHASE_TIMEOUT_MS = 90_000L
    const val NATIVE_STALL_THRESHOLD_MS = ONNX_PHASE_TIMEOUT_MS

    /**
     * Extra single-page budget when colorization is on: the 20-step diffusion
     * pass can exceed the whole translate+inpaint budget on CPU demotion.
     */
    const val COLORING_PHASE_TIMEOUT_MS = 240_000L

    /**
     * Single-page budget extension for optional super-resolution upscaling (QuickSRNetLarge).
     */
    const val UPSCALING_PHASE_TIMEOUT_MS = 60_000L

    /**
     * Extra budget when FumetoTranslate has not yet downloaded/loaded its ~455 MB
     * on-demand ONNX models on first use.
     */
    const val FUMETO_DOWNLOAD_TIMEOUT_MS = 600_000L
}
