package eu.kanade.translation.engines.upscaling

import android.content.Context
import tachiyomi.domain.translation.UpscalingModel

/**
 * Gate and factory for on-device manga/anime page upscaling engines.
 *
 * Defaults to [MultiModelUpscalingEngine] using the user-selected [UpscalingModel]
 * (2x AnimeJaNai HD V3 Compact, 2x ModernSpanimationV1 SPAN, 2x Ani4K v2 Compact,
 * 2x RealESRGANv2 AnimeVideo, or 4x RealESR AnimeVideo v3).
 */
object UpscalingModelCatalog {

    /** Operational with bundled ONNX / optional LiteRT FP16 super-resolution models. */
    var operational: Boolean = true

    /**
     * Instantiates the active upscaling engine for [model].
     * When [operational] is false, returns an [UnprovisionedUpscalingEngine] that
     * surfaces an explicit visible error if invoked, preventing any silent fallback.
     */
    fun createEngine(
        context: Context,
        model: UpscalingModel = UpscalingModel.DEFAULT,
    ): PageUpscalingEngine {
        return if (operational) {
            MultiModelUpscalingEngine(context, model)
        } else {
            UnprovisionedUpscalingEngine(
                "Upscaling is unprovisioned (disabled in UpscalingModelCatalog)",
            )
        }
    }
}
