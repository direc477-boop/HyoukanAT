package eu.kanade.translation.engines.coloring

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.Keep
import logcat.LogPriority
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.ColorizationQualityPreset
import tachiyomi.domain.translation.TranslationPreferences
import kotlin.math.min

/**
 * Deterministic MCV2 ONNX CPU engine; prefers dynamic INT8 weights + FP32 activations.
 * Upgraded with universal FFDNet pre-denoising, wide-spread/webtoon tiling, sparse chapter-palette
 * hint conditioning (`ch1..ch4`), and 8 MP Joint Bilateral AGSL chroma combine.
 */
@Keep
class OnnxMangaColorizationEngine internal constructor(
    context: Context,
    private val preferences: TranslationPreferences? = null,
    private val ffdnetEngine: FfdnetDenoiserEngine? = FfdnetDenoiserEngine(context),
) : PageColorizationEngine {

    constructor(context: Context, preferences: TranslationPreferences? = null) : this(
        context = context,
        preferences = preferences,
        ffdnetEngine = FfdnetDenoiserEngine(context),
    )

    constructor(context: Context) : this(context, null, FfdnetDenoiserEngine(context))

    private val runtime = MangaColorizationOnnxSession(
        context,
        MangaColorizationModelRequirement.PREFER_INT8,
    )
    private val paletteHints = ChapterColorPaletteHints()

    override fun isAvailable(): Boolean = runtime.isAvailable()

    /** Stamp is pipeline-config identity: reflects active FFDNet vs bilateral screentone smoothing stage. */
    @Synchronized
    override fun currentStamp(): String? {
        val base = runtime.currentStamp() ?: return null
        val ffdnetActive = isFfdnetPreferred() && ffdnetEngine?.isAvailable() == true
        return base + if (ffdnetActive) {
            MangaColorizationPreprocessor.STAMP_FFDNET_SUFFIX
        } else {
            MangaColorizationPreprocessor.STAMP_SUFFIX
        }
    }

    @Synchronized
    override fun colorize(source: Bitmap, seed: Long): Bitmap {
        if (source.height > (source.width * 5) / 2 && source.width >= 192) {
            return MangaColorizationImageProcessing.colorizeTallStripTiled(source) { tile ->
                colorizeSingleFrame(tile)
            }
        }
        if (source.width > source.height * 2 && source.height >= 192) {
            return MangaColorizationImageProcessing.colorizeWideSpreadTiled(source) { tile ->
                colorizeSingleFrame(tile)
            }
        }
        return colorizeSingleFrame(source)
    }

    private fun colorizeSingleFrame(source: Bitmap): Bitmap {
        val startedAt = System.nanoTime()
        val (workWidth, workHeight) = workDimensions(source.width, source.height)
        val preprocessed = MangaColorizationPreprocessor.preprocessWorkGray(
            source = source,
            workWidth = workWidth,
            workHeight = workHeight,
            useFfdnet = isFfdnetPreferred(),
            ffdnetEngine = ffdnetEngine,
            logPrefix = "[OnnxColor]",
        )
        val hints = paletteHints.selectSparseHints(preprocessed.plane, workWidth, workHeight)
        val input = MangaColorizationPreprocessor.packDirectNchwWithHints(
            gray = preprocessed.plane,
            workWidth = workWidth,
            workHeight = workHeight,
            hints = hints,
        )
        val afterPreprocess = System.nanoTime()
        val output = runtime.run(input, workHeight, workWidth)
        val afterInfer = System.nanoTime()
        paletteHints.recordPagePalette(
            grayPlane = preprocessed.plane,
            coloredRgb01 = output,
            width = workWidth,
            height = workHeight,
            interleavedRgb = false,
        )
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
                ", hints=" + hints.size +
                ", preprocessMs=" + preprocessMs + ", inferMs=" + inferMs +
                ", postprocessMs=" + postprocessMs + ", totalMs=" + elapsedMs + ")"
        }
        return colored
    }

    @Synchronized
    override fun resetChapterPalette() {
        paletteHints.reset()
    }

    @Synchronized
    override fun close() {
        runtime.close()
        runCatching { ffdnetEngine?.close() }
        paletteHints.reset()
    }

    private fun isFfdnetPreferred(): Boolean =
        ((preferences?.preferFfdnetDenoising() as? Preference<*>)?.get() as? Boolean) == true

    private fun currentPostParams(): ColorizationPostParams {
        val prefs = preferences ?: return ColorizationPostParams()
        val sat = ((prefs.colorizationSaturation() as? Preference<*>)?.get() as? Float) ?: 1.0f
        val warmth = ((prefs.colorizationWarmth() as? Preference<*>)?.get() as? Float) ?: 0.0f
        val protect = ((prefs.colorizationProtectPaperMargins() as? Preference<*>)?.get() as? Boolean) ?: true
        return ColorizationPostParams(
            saturation = sat.coerceIn(0.5f, 1.5f),
            warmth = warmth.coerceIn(-0.5f, 0.5f),
            protectPaperMargins = protect,
        )
    }

    private fun workDimensions(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
        val preset = ((preferences?.colorizationQualityPreset() as? Preference<*>)?.get() as? ColorizationQualityPreset)
            ?: ColorizationQualityPreset.DEFAULT
        val targetShortSide = preset.shortSidePx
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
        const val WORK_LONG_SIDE_MAX = 1536
    }
}
