package eu.kanade.translation.engines.coloring

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.Keep
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.ColorizationQualityPreset
import tachiyomi.domain.translation.TranslationPreferences
import kotlin.math.min

/** Deterministic MCV2 ONNX CPU fallback; prefers dynamic INT8 weights, fp32-widened only when INT8 is missing. */
@Keep
class OnnxMangaColorizationEngine(
    context: Context,
    private val preferences: TranslationPreferences? = null,
) : PageColorizationEngine {

    constructor(context: Context) : this(context, null)

    private val runtime = MangaColorizationOnnxSession(
        context,
        MangaColorizationModelRequirement.PREFER_INT8,
    )

    override fun isAvailable(): Boolean = runtime.isAvailable()

    /** Stamp is pipeline-config identity: the suffix marks the built-in screentone smoothing stage
     *  that always runs on this route — never a per-page outcome. */
    @Synchronized
    override fun currentStamp(): String? =
        runtime.currentStamp()?.plus(MangaColorizationPreprocessor.STAMP_SUFFIX)

    @Synchronized
    override fun colorize(source: Bitmap, seed: Long): Bitmap {
        // seed is unused: the generator is deterministic (no sampler).
        val startedAt = System.nanoTime()
        val (workWidth, workHeight) = workDimensions(source.width, source.height)
        val preprocessed = MangaColorizationPreprocessor.grayPlane(source, workWidth, workHeight)
        logcat(LogPriority.INFO) {
            "ScreentoneSmooth score=" + preprocessed.score + " smoothed=" + preprocessed.smoothingApplied
        }
        val input = FloatArray(CHANNELS * workWidth * workHeight)
        System.arraycopy(preprocessed.plane, 0, input, 0, preprocessed.plane.size)
        val afterPreprocess = System.nanoTime()
        val output = runtime.run(input, workHeight, workWidth)
        val afterInfer = System.nanoTime()
        val coloredWork = MangaColorizationImageProcessing.planarRgb01ToBitmap(output, workWidth, workHeight)
        val postParams = currentPostParams()
        val colored = try {
            MangaColorizationImageProcessing.combineColoredWithSource(source, coloredWork, postParams)
        } finally {
            coloredWork.recycle()
        }
        logcat(LogPriority.INFO) {
            val now = System.nanoTime()
            val preprocessMs = (afterPreprocess - startedAt) / 1_000_000.0
            val inferMs = (afterInfer - afterPreprocess) / 1_000_000.0
            val postprocessMs = (now - afterInfer) / 1_000_000.0
            val elapsedMs = (now - startedAt) / 1_000_000.0
            val precision = if (runtime.currentStamp()?.contains("INT8") == true) "int8" else "fp32"
            "OnnxMangaColorization page done in " + elapsedMs + "ms " +
                "(cpu " + precision + ", work=" + workWidth + "x" + workHeight +
                ", preprocessMs=" + preprocessMs + ", inferMs=" + inferMs +
                ", postprocessMs=" + postprocessMs + ", totalMs=" + elapsedMs + ")"
        }
        return colored
    }

    @Synchronized
    override fun close() {
        runtime.close()
    }

    private fun currentPostParams(): ColorizationPostParams {
        val prefs = preferences ?: return ColorizationPostParams()
        return ColorizationPostParams(
            saturation = prefs.colorizationSaturation().get().coerceIn(0.5f, 1.5f),
            warmth = prefs.colorizationWarmth().get().coerceIn(-0.5f, 0.5f),
            protectPaperMargins = prefs.colorizationProtectPaperMargins().get(),
        )
    }

    private fun workDimensions(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
        val targetShortSide = (preferences?.colorizationQualityPreset()?.get() ?: ColorizationQualityPreset.DEFAULT).shortSidePx
        val shortSide = min(sourceWidth, sourceHeight).coerceAtLeast(1)
        var scale = targetShortSide.toFloat() / shortSide
        val longSide = maxOf(sourceWidth, sourceHeight)
        if (longSide * scale > WORK_LONG_SIDE_MAX) {
            scale = WORK_LONG_SIDE_MAX.toFloat() / longSide
        }
        val width = ((sourceWidth * scale).toInt() / 32) * 32
        val height = ((sourceHeight * scale).toInt() / 32) * 32
        return Pair(width.coerceAtLeast(32), height.coerceAtLeast(32))
    }

    private companion object {
        const val CHANNELS = 5
        const val WORK_SHORT_SIDE = 512
        const val WORK_LONG_SIDE_MAX = 1536
    }
}
