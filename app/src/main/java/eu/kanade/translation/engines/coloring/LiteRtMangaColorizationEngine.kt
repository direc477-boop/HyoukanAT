package eu.kanade.translation.engines.coloring

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.Keep
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.TranslationPreferences
import java.io.File

/**
 * Universal fast on-device MCV2 colorizer via LiteRT XNNPACK W8A8 (`576x576` square letterbox).
 * Runs ~3.8x faster and uses ~2.75x less RAM than ONNX CPU dynamic INT8 while keeping ~31 dB visual parity.
 */
@Keep
internal class LiteRtMangaColorizationEngine(
    private val context: Context,
    private val preferences: TranslationPreferences? = null,
) : PageColorizationEngine {

    private var environment: Environment? = null
    private var model: CompiledModel? = null
    private var inputBuffer: TensorBuffer? = null
    private var outputBuffer: TensorBuffer? = null
    private var initialized = false
    private var initError: String? = null
    private var stamp: String? = null

    @Synchronized
    override fun isAvailable(): Boolean {
        if (initialized) return model != null
        initialized = true
        return try {
            val t0 = System.nanoTime()
            val modelFile = extractModel(context)
            val env = Environment.create(context.applicationContext)
            val compiled = CompiledModel.create(
                modelFile.absolutePath,
                CompiledModel.Options(Accelerator.CPU),
                env,
            )
            val inBufs = compiled.createInputBuffers()
            val outBufs = compiled.createOutputBuffers()
            check(inBufs.isNotEmpty() && outBufs.isNotEmpty()) {
                "LiteRT MCV2 model exposed empty I/O buffers"
            }
            environment = env
            model = compiled
            inputBuffer = inBufs[0]
            outputBuffer = outBufs[0]
            stamp = STAMP
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            logcat(LogPriority.INFO) {
                "LiteRtMangaColorization ready in ${elapsedMs}ms (litert ${MODEL_WIDTH}x${MODEL_HEIGHT})"
            }
            true
        } catch (failure: Throwable) {
            if (failure.isFatal()) throw failure
            initError = failure.message ?: failure.javaClass.simpleName
            logcat(LogPriority.ERROR, failure) { "LiteRtMangaColorization initialization failed" }
            closeRuntime()
            false
        }
    }

    override fun initializationError(): String? = initError

    @Synchronized
    override fun currentStamp(): String? = model?.let {
        stamp + MangaColorizationPreprocessor.STAMP_SUFFIX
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
        return colorizeSingleFrame(source)
    }

    private fun colorizeSingleFrame(source: Bitmap): Bitmap {
        val activeModel = checkNotNull(model) { initError ?: "LiteRtMangaColorization unavailable" }
        val inBuf = checkNotNull(inputBuffer) { "LiteRT input buffer missing" }
        val outBuf = checkNotNull(outputBuffer) { "LiteRT output buffer missing" }

        val startedAt = System.nanoTime()
        val letterbox = MangaColorizationLetterbox.fit(source.width, source.height, MODEL_WIDTH, MODEL_HEIGHT)
        val preprocessed = MangaColorizationPreprocessor.grayPlane(source, letterbox.width, letterbox.height)
        logcat(LogPriority.INFO) {
            "ScreentoneSmooth score=${preprocessed.score} smoothed=${preprocessed.smoothingApplied}"
        }
        val input = MangaColorizationPreprocessor.grayNchwFromGrayPlane(
            preprocessed.plane,
            letterbox,
            MODEL_WIDTH,
            MODEL_HEIGHT,
        )
        val afterPreprocess = System.nanoTime()

        inBuf.writeFloat(input)
        activeModel.run(listOf(inBuf), listOf(outBuf))
        val rawOutput = outBuf.readFloat()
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
        val coloredWork = MangaColorizationImageProcessing.interleavedRgb01ToBitmap(
            cropped,
            letterbox.width,
            letterbox.height,
        )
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
            val totalMs = (now - startedAt) / 1_000_000.0
            "LiteRtMangaColorization page done in ${totalMs}ms " +
                "(litert ${MODEL_WIDTH}x${MODEL_HEIGHT} content=${letterbox.width}x${letterbox.height}, " +
                "preprocessMs=$preprocessMs, inferMs=$inferMs, postprocessMs=$postprocessMs, totalMs=$totalMs)"
        }
        return colored
    }

    @Synchronized
    override fun close() {
        closeRuntime()
        initialized = false
    }

    private fun closeRuntime() {
        runCatching { inputBuffer?.close() }
        runCatching { outputBuffer?.close() }
        runCatching { model?.close() }
        runCatching { environment?.close() }
        inputBuffer = null
        outputBuffer = null
        model = null
        environment = null
        stamp = null
    }

    private fun currentPostParams(): ColorizationPostParams {
        val prefs = preferences ?: return ColorizationPostParams()
        return ColorizationPostParams(
            saturation = prefs.colorizationSaturation().get().coerceIn(0.5f, 1.5f),
            warmth = prefs.colorizationWarmth().get().coerceIn(-0.5f, 0.5f),
            protectPaperMargins = prefs.colorizationProtectPaperMargins().get(),
        )
    }

    private fun extractModel(context: Context): File {
        val dir = File(context.noBackupFilesDir, MODEL_CACHE_DIR)
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create LiteRT colorization cache dir" }
        val destination = File(dir, MODEL_FILE_NAME)
        val prefs = context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val appUpdateTime = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        val assetLength = runCatching {
            context.assets.openFd(MODEL_ASSET).use { it.length }
        }.getOrNull()
        val cacheValid = destination.isFile &&
            destination.length() > 0L &&
            prefs.getLong(KEY_APP_UPDATE_TIME, -1L) == appUpdateTime &&
            prefs.getLong(KEY_EXTRACTED_SIZE, -1L) == destination.length() &&
            (assetLength == null || destination.length() == assetLength)
        if (cacheValid) return destination

        val temp = File(dir, "$MODEL_FILE_NAME.tmp")
        try {
            MangaColorizationModelStore.copyAssetWithDigest(context, MODEL_ASSET, temp)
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
        const val CACHE_PREFS = "mcv2_litert_w8a8_cache"
        const val KEY_APP_UPDATE_TIME = "app_update_time"
        const val KEY_EXTRACTED_SIZE = "extracted_size"
        const val MODEL_WIDTH = 512
        const val MODEL_HEIGHT = 768
        const val STAMP = "MC_V2_LITERT_HQ_512x768"
    }
}
