package eu.kanade.translation.engines.coloring

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.Keep
import com.google.ai.edge.litert.Environment
import eu.kanade.translation.engines.runtime.litert.LiteRtVisionRunner
import logcat.LogPriority
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.ColorizationQualityPreset
import tachiyomi.domain.translation.TranslationPreferences
import java.io.File

/**
 * Universal on-device MCV2 colorizer via LiteRT (`512x768` native NHWC, zero-GATHER/zero-TRANSPOSE):
 * - [Mode.CPU_W8_DYNAMIC]: XNNPACK dynamic-range W8 weights + FP32 activations (~41+ dB, low RAM).
 * - [Mode.GPU_FP16]: LiteRT GPU Delegate FP16 (>50 dB full-precision parity) with automatic XNNPACK CPU fallback.
 *
 * Includes universal FFDNet pre-denoising, horizontal double-page spread tiling, vertical webtoon tiling,
 * sparse chapter-palette hint conditioning (`ch1..ch4`), and 8 MP Joint Bilateral AGSL chroma combine.
 */
@Keep
internal class LiteRtMangaColorizationEngine(
    private val context: Context,
    private val preferences: TranslationPreferences? = null,
    private val mode: Mode = Mode.CPU_W8_DYNAMIC,
    private val ffdnetEngine: FfdnetDenoiserEngine? = FfdnetDenoiserEngine(context),
    private val enableAutoPaletteHints: Boolean = false,
    private val qualityPresetOverride: ColorizationQualityPreset? = null,
) : PageColorizationEngine {

    @Keep
    enum class Mode(
        val assetPath: String,
        val fileName: String,
        val cachePrefs: String,
        val stampBase: String,
        val preferGpu: Boolean,
    ) {
        CPU_W8_DYNAMIC(
            assetPath = MODEL_ASSET,
            fileName = MODEL_FILE_NAME,
            cachePrefs = CACHE_PREFS,
            stampBase = STAMP,
            preferGpu = false,
        ),
        GPU_FP16(
            assetPath = GPU_FP16_MODEL_ASSET,
            fileName = GPU_FP16_MODEL_FILE_NAME,
            cachePrefs = GPU_FP16_CACHE_PREFS,
            stampBase = GPU_FP16_STAMP,
            preferGpu = true,
        ),
    }

    constructor(context: Context, preferences: TranslationPreferences? = null) : this(
        context = context,
        preferences = preferences,
        mode = Mode.CPU_W8_DYNAMIC,
        ffdnetEngine = FfdnetDenoiserEngine(context),
    )

    private var environment: Environment? = null
    private var runner: LiteRtVisionRunner? = null
    private var initialized = false
    private var initError: String? = null
    private var stamp: String? = null
    private val paletteHints = ChapterColorPaletteHints()

    @Synchronized
    override fun isAvailable(): Boolean {
        if (initialized) return runner != null
        initialized = true
        return try {
            val t0 = System.nanoTime()
            val modelFile = extractModel(context, mode)
            val env = Environment.create(context.applicationContext)
            val createdRunner = try {
                LiteRtVisionRunner(
                    modelFile = modelFile,
                    inputCount = 1,
                    outputCount = 1,
                    preferGpu = mode.preferGpu,
                    numThreads = MANGA_COLORIZATION_ONNX_THREADS,
                    onGpuFallback = {},
                    env = env,
                    preferNpu = false,
                )
            } catch (failure: Throwable) {
                runCatching { env.close() }
                throw failure
            }
            environment = env
            runner = createdRunner
            stamp = mode.stampBase
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            logcat(LogPriority.INFO) {
                "LiteRtMangaColorization ready in ${elapsedMs}ms " +
                    "(mode=${mode.name} provider=${createdRunner.executionProviderLabel} ${MODEL_WIDTH}x${MODEL_HEIGHT})"
            }
            true
        } catch (failure: Throwable) {
            if (failure.isFatal()) throw failure
            initError = failure.message ?: failure.javaClass.simpleName
            logcat(LogPriority.ERROR, failure) { "LiteRtMangaColorization initialization failed (${mode.name})" }
            closeRuntime()
            false
        }
    }

    override fun initializationError(): String? = initError

    @Synchronized
    override fun currentStamp(): String? {
        val base = stamp ?: return null
        val ffdnetActive = isFfdnetPreferred() && ffdnetEngine?.isAvailable() == true
        val smoothSuffix = if (ffdnetActive) {
            MangaColorizationPreprocessor.STAMP_FFDNET_SUFFIX
        } else {
            MangaColorizationPreprocessor.STAMP_SUFFIX
        }
        val ultraSuffix = if (currentQualityPreset() == ColorizationQualityPreset.ULTRA) {
            MangaColorizationUltraRefiner.STAMP_ULTRA_SUFFIX
        } else {
            ""
        }
        return base + smoothSuffix + ultraSuffix
    }

    @Synchronized
    override fun colorize(source: Bitmap, seed: Long): Bitmap {
        if (!initialized) {
            check(isAvailable()) { initError ?: "LiteRtMangaColorization unavailable" }
        }
        if (source.height > source.width * 2 && source.width >= 192) {
            return MangaColorizationImageProcessing.colorizeTallStripTiled(source) { tile ->
                colorizeSingleFrame(tile)
            }
        }
        if (MangaColorizationImageProcessing.shouldTileWideSpread(source.width, source.height)) {
            return MangaColorizationImageProcessing.colorizeWideSpreadTiled(source) { tile ->
                colorizeSingleFrame(tile)
            }
        }
        return colorizeSingleFrame(source)
    }

    private fun colorizeSingleFrame(source: Bitmap): Bitmap {
        val activeRunner = checkNotNull(runner) { initError ?: "LiteRtMangaColorization unavailable" }
        val startedAt = System.nanoTime()
        val preset = currentQualityPreset()
        val useFfdnet = isFfdnetPreferred()
        val postParams = currentPostParams()

        if (MangaColorizationUltraRefiner.shouldUseUltraRefinement(source.width, source.height, preset)) {
            val stitchedWork = MangaColorizationUltraRefiner.colorizeStitchedWorkBitmap(
                source = source,
                targetWidth = MODEL_WIDTH,
                targetHeight = MODEL_HEIGHT,
                useFfdnet = useFfdnet,
                ffdnetEngine = ffdnetEngine,
                logPrefix = "[LiteRtColor:${mode.name}]",
                runModelNhwc = { nhwcInput ->
                    activeRunner.runWithCpuRetry {
                        activeRunner.writeInputFloats(0, nhwcInput)
                        activeRunner.runInference()
                        activeRunner.readOutputFloats(0)
                    }
                },
            )
            val afterInfer = System.nanoTime()
            val colored = try {
                MangaColorizationImageProcessing.combineColoredWithSource(source, stitchedWork, postParams)
            } finally {
                stitchedWork.recycle()
            }
            logcat(LogPriority.INFO) {
                val now = System.nanoTime()
                val inferTotalMs = (afterInfer - startedAt) / 1_000_000.0
                val postMs = (now - afterInfer) / 1_000_000.0
                val totalMs = (now - startedAt) / 1_000_000.0
                "LiteRtMangaColorization ULTRA page done in ${totalMs}ms " +
                    "(mode=${mode.name} provider=${activeRunner.executionProviderLabel} " +
                    "stitched=${stitchedWork.width}x${stitchedWork.height} " +
                    "inferTotalMs=$inferTotalMs, postprocessMs=$postMs)"
            }
            return colored
        }

        val letterbox = MangaColorizationLetterbox.fit(source.width, source.height, MODEL_WIDTH, MODEL_HEIGHT)
        val ffdnetMaxSide = if (preset == ColorizationQualityPreset.FAST) {
            MangaColorizationUltraRefiner.FAST_DENOISE_MAX_LONG_SIDE
        } else {
            FfdnetDenoiserEngine.MAX_DENOISE_LONG_SIDE
        }
        val preprocessed = MangaColorizationPreprocessor.preprocessWorkGray(
            source = source,
            workWidth = letterbox.width,
            workHeight = letterbox.height,
            useFfdnet = useFfdnet,
            ffdnetEngine = ffdnetEngine,
            logPrefix = "[LiteRtColor:${mode.name}]",
            ffdnetMaxLongSide = ffdnetMaxSide,
        )
        val hints = if (enableAutoPaletteHints) {
            paletteHints.selectSparseHints(preprocessed.plane, letterbox.width, letterbox.height)
        } else {
            emptyList()
        }
        val input = MangaColorizationPreprocessor.grayNhwcFromGrayPlane(
            gray = preprocessed.plane,
            content = letterbox,
            targetWidth = MODEL_WIDTH,
            targetHeight = MODEL_HEIGHT,
            hints = hints,
        )
        val afterPreprocess = System.nanoTime()

        val rawOutput = activeRunner.runWithCpuRetry {
            activeRunner.writeInputFloats(0, input)
            activeRunner.runInference()
            activeRunner.readOutputFloats(0)
        }
        val afterInfer = System.nanoTime()

        check(rawOutput.size == MODEL_WIDTH * MODEL_HEIGHT * 3) {
            "LiteRT MCV2 returned ${rawOutput.size} floats; expected ${MODEL_WIDTH * MODEL_HEIGHT * 3}"
        }
        val cropped = MangaColorizationImageProcessing.cropRgb01Letterbox(
            rawOutput,
            letterbox,
            MODEL_WIDTH,
            MODEL_HEIGHT,
        )
        if (enableAutoPaletteHints) {
            paletteHints.recordPagePalette(
                grayPlane = preprocessed.plane,
                coloredRgb01 = cropped,
                width = letterbox.width,
                height = letterbox.height,
                interleavedRgb = true,
            )
        }
        val coloredWork = MangaColorizationImageProcessing.interleavedRgb01ToBitmap(
            cropped,
            letterbox.width,
            letterbox.height,
        )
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
            val totalMs = (now - startedAt) / 1_000_000.0
            "LiteRtMangaColorization page done in ${totalMs}ms " +
                "(mode=${mode.name} provider=${activeRunner.executionProviderLabel} ${MODEL_WIDTH}x${MODEL_HEIGHT} " +
                "content=${letterbox.width}x${letterbox.height} hints=${hints.size}, " +
                "preprocessMs=$preprocessMs, inferMs=$inferMs, postprocessMs=$postprocessMs, totalMs=$totalMs)"
        }
        return colored
    }

    @Synchronized
    override fun resetChapterPalette() {
        paletteHints.reset()
    }

    @Synchronized
    override fun close() {
        closeRuntime()
        paletteHints.reset()
        initialized = false
    }

    private fun closeRuntime() {
        runCatching { runner?.close() }
        runCatching { environment?.close() }
        runCatching { ffdnetEngine?.close() }
        runner = null
        environment = null
        stamp = null
    }

    private fun isFfdnetPreferred(): Boolean =
        ((preferences?.preferFfdnetDenoising() as? Preference<*>)?.get() as? Boolean) ?: true

    private fun currentQualityPreset(): ColorizationQualityPreset =
        qualityPresetOverride
            ?: ((preferences?.colorizationQualityPreset() as? Preference<*>)?.get() as? ColorizationQualityPreset)
            ?: ColorizationQualityPreset.QUALITY

    private fun currentPostParams(): ColorizationPostParams {
        val prefs = preferences ?: return ColorizationPostParams()
        val baseSat = ((prefs.colorizationSaturation() as? Preference<*>)?.get() as? Float) ?: 1.0f
        val warmth = ((prefs.colorizationWarmth() as? Preference<*>)?.get() as? Float) ?: 0.0f
        val protect = ((prefs.colorizationProtectPaperMargins() as? Preference<*>)?.get() as? Boolean) ?: true
        return ColorizationPostParams(
            saturation = baseSat.coerceIn(0.5f, 1.5f),
            warmth = warmth.coerceIn(-0.5f, 0.5f),
            protectPaperMargins = protect,
        )
    }

    private fun extractModel(context: Context, targetMode: Mode): File {
        val dir = File(context.noBackupFilesDir, MODEL_CACHE_DIR)
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create LiteRT colorization cache dir" }
        val destination = File(dir, targetMode.fileName)
        val prefs = context.getSharedPreferences(targetMode.cachePrefs, Context.MODE_PRIVATE)
        val appUpdateTime = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        val assetLength = runCatching {
            context.assets.openFd(targetMode.assetPath).use { it.length }
        }.getOrNull()
        val cacheValid = destination.isFile &&
            destination.length() > 0L &&
            prefs.getLong(KEY_APP_UPDATE_TIME, -1L) == appUpdateTime &&
            prefs.getLong(KEY_EXTRACTED_SIZE, -1L) == destination.length() &&
            (assetLength == null || destination.length() == assetLength)
        if (cacheValid) return destination

        val temp = File(dir, "${targetMode.fileName}.tmp")
        try {
            MangaColorizationModelStore.copyAssetWithDigest(context, targetMode.assetPath, temp)
            if (!temp.renameTo(destination)) {
                temp.copyTo(destination, overwrite = true)
                temp.delete()
            }
            prefs.edit()
                .putLong(KEY_APP_UPDATE_TIME, appUpdateTime)
                .putLong(KEY_EXTRACTED_SIZE, destination.length())
                .apply()
            return destination
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    internal companion object {
        const val MODEL_ASSET = "models/coloring/manga_colorize_litert_w8a8.tflite"
        const val MODEL_CACHE_DIR = "tachiyomi-models/coloring"
        const val MODEL_FILE_NAME = "manga_colorize_litert_w8a8.tflite"
        const val CACHE_PREFS = "mcv2_litert_w8_nhwc_cache"
        const val GPU_FP16_MODEL_ASSET = "models/coloring/manga_colorize_litert_fp16.tflite"
        const val GPU_FP16_MODEL_FILE_NAME = "manga_colorize_litert_fp16.tflite"
        const val GPU_FP16_CACHE_PREFS = "mcv2_litert_fp16_nhwc_cache"
        const val KEY_APP_UPDATE_TIME = "app_update_time"
        const val KEY_EXTRACTED_SIZE = "extracted_size"
        const val MODEL_WIDTH = 512
        const val MODEL_HEIGHT = 768
        const val STAMP = "MC_V2_LITERT_HQ_512x768"
        const val GPU_FP16_STAMP = "MC_V2_LITERT_GPU_FP16_512x768"

        fun createGpuFp16(
            context: Context,
            preferences: TranslationPreferences? = null,
            ffdnetEngine: FfdnetDenoiserEngine? = FfdnetDenoiserEngine(context),
        ): LiteRtMangaColorizationEngine = LiteRtMangaColorizationEngine(
            context = context,
            preferences = preferences,
            mode = Mode.GPU_FP16,
            ffdnetEngine = ffdnetEngine,
        )
    }
}
