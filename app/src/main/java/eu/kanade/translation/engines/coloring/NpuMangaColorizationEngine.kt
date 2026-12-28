package eu.kanade.translation.engines.coloring

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.annotation.Keep
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.google.ai.edge.litert.TensorType
import eu.kanade.translation.engines.runtime.onnx.DeviceCapability
import logcat.LogPriority
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.ColorizationQualityPreset
import tachiyomi.domain.translation.TranslationPreferences
import java.io.File
import java.io.FileNotFoundException
import kotlin.math.ceil
import kotlin.math.max

/** Universal Snapdragon Hexagon NPU MCV2 W8A8 route (JIT + compilation cache, no fallback). */
@Keep
internal class NpuMangaColorizationEngine(
    private val deps: Dependencies,
    private val ffdnetEngine: FfdnetDenoiserEngine? = null,
    private val preferFfdnetDenoising: () -> Boolean = { false },
    private val postParamsProvider: () -> ColorizationPostParams = { ColorizationPostParams() },
    private val enableAutoPaletteHints: Boolean = false,
    private val qualityPresetProvider: () -> ColorizationQualityPreset = { ColorizationQualityPreset.QUALITY },
) : PageColorizationEngine {

    /** Production wiring: the Android context drives artifact, pre-check, and LiteRT. */
    constructor(
        context: Context,
        preferences: TranslationPreferences? = null,
        ffdnetEngine: FfdnetDenoiserEngine? = null,
    ) : this(
        deps = Dependencies.from(context),
        ffdnetEngine = ffdnetEngine ?: FfdnetDenoiserEngine(context),
        preferFfdnetDenoising = {
            ((preferences?.preferFfdnetDenoising() as? Preference<*>)?.get() as? Boolean) ?: true
        },
        postParamsProvider = {
            if (preferences == null) {
                ColorizationPostParams()
            } else {
                val baseSat = ((preferences.colorizationSaturation() as? Preference<*>)?.get() as? Float) ?: 1.0f
                val warmth = ((preferences.colorizationWarmth() as? Preference<*>)?.get() as? Float) ?: 0.0f
                val protect = ((preferences.colorizationProtectPaperMargins() as? Preference<*>)?.get() as? Boolean) ?: true
                ColorizationPostParams(
                    saturation = baseSat.coerceIn(0.5f, 1.5f),
                    warmth = warmth.coerceIn(-0.5f, 0.5f),
                    protectPaperMargins = protect,
                )
            }
        },
        qualityPresetProvider = {
            ((preferences?.colorizationQualityPreset() as? Preference<*>)?.get() as? ColorizationQualityPreset)
                ?: ColorizationQualityPreset.QUALITY
        },
    )

    constructor(context: Context) : this(context, null, null)

    /** One live compiled model with its bound buffers and owning environment. */
    private class Session(
        val runtime: Dependencies.Session,
        val artifactSha256: String,
    )

    private var session: Session? = null
    private var initialized = false
    private var initFailure: String? = null
    private var stamp: String? = null
    private val paletteHints = ChapterColorPaletteHints()

    @Synchronized
    override fun isAvailable(): Boolean {
        if (initialized) return session != null
        initialized = true
        return try {
            val precheck = deps.precheck()
            check(precheck == null) { precheck ?: "Qualcomm NPU runtime unavailable" }
            val artifact = deps.artifact() ?: error("MCV2 NPU artifact is not present in app assets")
            check(artifact.sha256 == EXPECTED_ARTIFACT_SHA256) {
                "MCV2 NPU artifact hash ${artifact.sha256} does not match the compiled contract " +
                    "($EXPECTED_ARTIFACT_SHA256); refusing to run an unverified artifact on the NPU"
            }
            val runtime = deps.openSession(artifact)
            session = Session(runtime, artifact.sha256)
            stamp = "${STAMP_PREFIX}_${artifact.sha256}"
            logcat(LogPriority.INFO) {
                "[Mcv2NpuColor] NPU ready (W8A16 ${INPUT_HEIGHT}x${INPUT_WIDTH} apply_plugin, sha256=${artifact.sha256})"
            }
            true
        } catch (failure: Throwable) {
            if (failure.isFatal()) throw failure
            initFailure = failure.message ?: failure.javaClass.simpleName
            logcat(LogPriority.ERROR, failure) { "[Mcv2NpuColor] NPU initialization failed (no fallback on this route)" }
            closeRuntime()
            false
        }
    }

    override fun initializationError(): String? = initFailure

    /** Stamp is pipeline-config identity: the suffix marks the built-in screentone smoothing stage
     *  that always runs on this route — never a per-page outcome. */
    @Synchronized
    override fun currentStamp(): String? {
        val base = stamp ?: return null
        val ffdnetActive = preferFfdnetDenoising() && (ffdnetEngine == null || ffdnetEngine.isAvailable())
        val smoothSuffix = if (ffdnetActive) {
            MangaColorizationPreprocessor.STAMP_FFDNET_SUFFIX
        } else {
            MangaColorizationPreprocessor.STAMP_SUFFIX
        }
        val ultraSuffix = if (qualityPresetProvider() == ColorizationQualityPreset.ULTRA) {
            MangaColorizationUltraRefiner.STAMP_ULTRA_SUFFIX
        } else {
            ""
        }
        return base + smoothSuffix + ultraSuffix
    }

    @Synchronized
    override fun colorize(source: Bitmap, seed: Long): Bitmap {
        if (session == null) {
            throw IllegalStateException(
                initFailure?.let { "MCV2 NPU colorization unavailable (no fallback): $it" }
                    ?: "MCV2 NPU colorization unavailable (no fallback)",
            )
        }
        if (source.height > source.width * 2 && source.width >= MINIMUM_CONTENT_DIMENSION) {
            return MangaColorizationImageProcessing.colorizeTallStripTiled(source) { tile ->
                colorizeSingleFrame(tile)
            }
        }
        if (MangaColorizationImageProcessing.shouldTileWideSpread(source.width, source.height, MINIMUM_CONTENT_DIMENSION)) {
            return MangaColorizationImageProcessing.colorizeWideSpreadTiled(source) { tile ->
                colorizeSingleFrame(tile)
            }
        }
        return colorizeSingleFrame(source)
    }

    private fun colorizeSingleFrame(source: Bitmap): Bitmap {
        // seed is unused: the generator is deterministic.
        val active = session ?: throw IllegalStateException(
            initFailure?.let { "MCV2 NPU colorization unavailable (no fallback): $it" }
                ?: "MCV2 NPU colorization unavailable (no fallback)",
        )
        val initialLetterbox = MangaColorizationLetterbox.fit(source.width, source.height, INPUT_WIDTH, INPUT_HEIGHT)
        if (initialLetterbox.requiresCpuFallback) {
            val (paddedW, paddedH) = computePaddedDimensions(source.width, source.height)
            val padded = Bitmap.createBitmap(paddedW, paddedH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(padded)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(source, 0f, 0f, null)
            return try {
                val coloredPadded = colorizeSingleFrameInternal(active, padded)
                try {
                    Bitmap.createBitmap(coloredPadded, 0, 0, source.width, source.height)
                } finally {
                    if (coloredPadded !== padded && !coloredPadded.isRecycled) coloredPadded.recycle()
                }
            } finally {
                if (!padded.isRecycled) padded.recycle()
            }
        }
        return colorizeSingleFrameInternal(active, source)
    }

    private fun colorizeSingleFrameInternal(active: Session, source: Bitmap): Bitmap {
        val preset = qualityPresetProvider()
        if (MangaColorizationUltraRefiner.shouldUseUltraRefinement(source.width, source.height, preset)) {
            val stitchedWork = MangaColorizationUltraRefiner.colorizeStitchedWorkBitmap(
                source = source,
                targetWidth = INPUT_WIDTH,
                targetHeight = INPUT_HEIGHT,
                useFfdnet = preferFfdnetDenoising(),
                ffdnetEngine = ffdnetEngine,
                logPrefix = "[Mcv2NpuColor]",
                runModelNhwc = { nhwcInput ->
                    val out = active.runtime.run(nhwcInput)
                    check(out.size == OUTPUT_FLOAT_COUNT) {
                        "MCV2 NPU returned ${out.size} floats; expected $OUTPUT_FLOAT_COUNT"
                    }
                    check(out.all { it.isFinite() }) { "MCV2 NPU returned non-finite values" }
                    check(out.any { it != 0f }) { "MCV2 NPU returned an all-zero image" }
                    out
                },
            )
            return try {
                MangaColorizationImageProcessing.combineColoredWithSource(source, stitchedWork, postParamsProvider())
            } finally {
                stitchedWork.recycle()
            }
        }

        val letterbox = MangaColorizationLetterbox.fit(source.width, source.height, INPUT_WIDTH, INPUT_HEIGHT)
        check(!letterbox.requiresCpuFallback) {
            "MCV2 NPU colorization does not support pages below " +
                "${MINIMUM_CONTENT_DIMENSION}px content (got ${letterbox.width}x${letterbox.height}); " +
                "this route has no fallback by design"
        }
        val ffdnetMaxSide = if (preset == ColorizationQualityPreset.FAST) {
            MangaColorizationUltraRefiner.FAST_DENOISE_MAX_LONG_SIDE
        } else {
            FfdnetDenoiserEngine.MAX_DENOISE_LONG_SIDE
        }
        // Quality-only preprocessing on the aspect-preserved content rect; padding
        // is applied strictly after, and stage failures degrade to the plain downsample.
        val preprocessed = MangaColorizationPreprocessor.preprocessWorkGray(
            source = source,
            workWidth = letterbox.width,
            workHeight = letterbox.height,
            useFfdnet = preferFfdnetDenoising(),
            ffdnetEngine = ffdnetEngine,
            logPrefix = "[Mcv2NpuColor]",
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
            targetWidth = INPUT_WIDTH,
            targetHeight = INPUT_HEIGHT,
            hints = hints,
        )
        val output = active.runtime.run(input)
        val expectedOutputCount = OUTPUT_FLOAT_COUNT
        check(output.size == expectedOutputCount) {
            "MCV2 NPU returned ${output.size} floats; expected $expectedOutputCount"
        }
        check(output.all { it.isFinite() }) { "MCV2 NPU returned non-finite values" }
        check(output.any { it != 0f }) { "MCV2 NPU returned an all-zero image" }

        val cropped = MangaColorizationImageProcessing.cropRgb01Letterbox(output, letterbox, INPUT_WIDTH, INPUT_HEIGHT)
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
        return try {
            MangaColorizationImageProcessing.combineColoredWithSource(source, coloredWork, postParamsProvider())
        } finally {
            coloredWork.recycle()
        }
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
        session?.let { runCatching { it.runtime.close() } }
        session = null
        stamp = null
        ffdnetEngine?.let { runCatching { it.close() } }
    }

    /** Test seam separating engine policy from Android/LiteRT plumbing; tests substitute fakes. */
    internal class Dependencies(
        /** Extracts and hashes the staged artifact, or null when it is absent. */
        val artifact: () -> Artifact?,
        /** Non-null typed reason when the device cannot support this route. */
        val precheck: () -> String?,
        /** Full native bring-up; throws a descriptive failure on any problem. */
        val openSession: (Artifact) -> Session,
    ) {
        internal class Artifact(val file: File, val sha256: String)

        internal interface Session : AutoCloseable {
            /** Runs one inference; returns the interleaved RGB output. */
            fun run(input: FloatArray): FloatArray
        }

        internal companion object {
            fun from(context: Context): Dependencies {
                val nativeLibraryDir = context.applicationInfo.nativeLibraryDir
                return Dependencies(
                    artifact = { extractModel(context) },
                    precheck = { dispatchPrecheck(File(nativeLibraryDir)) },
                    openSession = { artifact -> LiteRtSession.open(context, artifact) },
                )
            }

            /** Typed pre-check before native calls: absent libs otherwise fail opaquely (debug CheckJNI aborts). */
            internal fun dispatchPrecheck(
                nativeLibraryDir: File,
                isMediaTek: Boolean = DeviceCapability.isMediaTek,
            ): String? {
                if (isMediaTek) {
                    val missing = MEDIATEK_REQUIRED_LIBRARIES.filterNot { File(nativeLibraryDir, it).isFile }
                    if (missing.isNotEmpty()) {
                        return "MediaTek NPU dispatch libraries missing from ${nativeLibraryDir.absolutePath}: " +
                            missing.joinToString(", ")
                    }
                    return null
                }
                val missing = REQUIRED_LIBRARIES.filterNot { File(nativeLibraryDir, it).isFile }
                if (missing.isNotEmpty()) {
                    return "Qualcomm NPU dispatch libraries missing from ${nativeLibraryDir.absolutePath}: " +
                        missing.joinToString(", ")
                }
                val systemLib = File(nativeLibraryDir, "libQnnSystem.so")
                if (systemLib.length() == 2_689_368L) {
                    return "Qualcomm QNN system library is the outdated 1.7.0 version; requires QNN >= 1.14"
                }
                return null
            }

            /** Streams the asset into a version-stamped cache, hashing as it copies. */
            private fun extractModel(context: Context): Artifact? {
                val assetPath = MODEL_ASSET
                val fileName = MODEL_FILE_NAME
                val destination = File(context.noBackupFilesDir, "$MODEL_CACHE_DIR/$fileName")
                val assetExists = try {
                    context.assets.open(assetPath).use { }
                    true
                } catch (_: FileNotFoundException) {
                    false
                }
                if (!assetExists) {
                    return if (destination.isFile && destination.length() > 0L) {
                        Artifact(destination, MangaColorizationModelStore.sha256Of(destination))
                    } else {
                        null
                    }
                }

                val assetLength = runCatching {
                    context.assets.openFd(assetPath).use { it.length }
                }.getOrNull()
                destination.parentFile?.mkdirs()
                val preferences = context.getSharedPreferences(MODEL_CACHE_PREFERENCES, Context.MODE_PRIVATE)
                val appUpdateTime = runCatching {
                    context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
                }.getOrDefault(0L)
                val cachedHash = preferences.getString(KEY_SHA256 + fileName, null)
                val cacheIsValid = destination.isFile &&
                    destination.length() > 0L &&
                    preferences.getLong(KEY_APP_UPDATE_TIME + fileName, -1L) == appUpdateTime &&
                    preferences.getLong(KEY_EXTRACTED_SIZE + fileName, -1L) == destination.length() &&
                    (assetLength == null || destination.length() == assetLength) &&
                    cachedHash?.matches(SHA256_PATTERN) == true
                // The pinned hash must judge the file's real bytes, never the
                // recorded one - recompute even on a cache hit so a corrupted
                // cache fails visibly instead of reaching the device.
                if (cacheIsValid) return Artifact(destination, MangaColorizationModelStore.sha256Of(destination))

                val temporary = File(destination.parentFile, "$fileName.tmp")
                return try {
                    val sha256 = MangaColorizationModelStore.copyAssetWithDigest(context, assetPath, temporary)
                    if (!temporary.renameTo(destination)) {
                        temporary.copyTo(destination, overwrite = true)
                        temporary.delete()
                    }
                    preferences.edit()
                        .putLong(KEY_APP_UPDATE_TIME + fileName, appUpdateTime)
                        .putLong(KEY_EXTRACTED_SIZE + fileName, destination.length())
                        .putString(KEY_SHA256 + fileName, sha256)
                        .apply()
                    Artifact(destination, sha256)
                } catch (failure: Throwable) {
                    temporary.delete()
                    if (destination.isFile && destination.length() > 0L) {
                        val sha256 = MangaColorizationModelStore.sha256Of(destination)
                        return Artifact(destination, sha256)
                    }
                    if (failure.isFatal()) throw failure
                    throw IllegalStateException("Failed to extract $assetPath: ${failure.message}", failure)
                }
            }
        }
    }

    /** Bring-up configuration: DispatchLibraryDir + plain NPU options. */
    private class LiteRtSession private constructor(
        private val environment: Environment,
        private val model: CompiledModel,
        private val input: TensorBuffer,
        private val output: TensorBuffer,
    ) : Dependencies.Session {

        override fun run(input: FloatArray): FloatArray {
            this.input.writeFloat(input)
            model.run(listOf(this.input), listOf(this.output))
            return output.readFloat()
        }

        override fun close() {
            runCatching { input.close() }
            runCatching { output.close() }
            runCatching { model.close() }
            runCatching { environment.close() }
        }

        companion object {
            fun open(context: Context, artifact: Dependencies.Artifact): LiteRtSession {
                val nativeLibDir = context.applicationInfo.nativeLibraryDir
                val environment = Environment.create(
                    context.applicationContext,
                    mapOf(
                        Environment.Option.DispatchLibraryDir to nativeLibDir,
                        Environment.Option.CompilerPluginLibraryDir to nativeLibDir,
                    ),
                    true,
                )
                var model: CompiledModel? = null
                var input: TensorBuffer? = null
                var output: TensorBuffer? = null
                try {
                    model = CompiledModel.create(
                        artifact.file.absolutePath,
                        CompiledModel.Options(Accelerator.NPU),
                        environment,
                    )
                    input = model.createInputBuffers()[0]
                    output = model.createOutputBuffers()[0]
                    return LiteRtSession(environment, model, input, output)
                } catch (failure: Throwable) {
                    input?.let { runCatching { it.close() } }
                    output?.let { runCatching { it.close() } }
                    model?.let { runCatching { it.close() } }
                    runCatching { environment.close() }
                    throw failure
                }
            }
        }
    }

    internal companion object {
        const val MODEL_ASSET = "models/coloring/manga_colorize_litert_npu_w8a16.tflite"
        const val MODEL_CACHE_DIR = "tachiyomi-models/coloring"
        const val MODEL_CACHE_PREFERENCES = "mcv2_npu_w8a16_model_cache"
        const val MODEL_FILE_NAME = "manga_colorize_litert_npu_w8a16.tflite"
        const val KEY_APP_UPDATE_TIME = "app_update_time_"
        const val KEY_EXTRACTED_SIZE = "extracted_size_"
        const val KEY_SHA256 = "sha256_"

        const val EXPECTED_ARTIFACT_SHA256 = "073c03623d9c32995cbc1b42ca1473debf9f204a7f6e3fc095be76e9921a8a58"

        const val STAMP_PREFIX = "MC_V2_LITERT_NPU_W8A16_768x512"

        const val SIGNATURE = "serving_default"
        const val INPUT_NAME = "input"
        const val OUTPUT_NAME = "rgb"
        const val INPUT_WIDTH = 512
        const val INPUT_HEIGHT = 768
        const val OUTPUT_FLOAT_COUNT = INPUT_WIDTH * INPUT_HEIGHT * 3

        const val MINIMUM_CONTENT_DIMENSION = 192
        private const val LETTERBOX_MIN_CONTENT_DIMENSION = 256

        /**
         * Computes minimal white-padded dimensions `(paddedW, paddedH)` so thin strips
         * (e.g. 1125x100) satisfy `MangaColorizationLetterbox.fit(...).requiresCpuFallback == false`.
         */
        internal fun computePaddedDimensions(srcWidth: Int, srcHeight: Int): Pair<Int, Int> {
            val targetMin = LETTERBOX_MIN_CONTENT_DIMENSION
            val minW = max(
                srcWidth,
                max(
                    targetMin,
                    ceil(srcHeight.toDouble() * targetMin / INPUT_HEIGHT).toInt(),
                ),
            )
            val minH = max(
                srcHeight,
                max(
                    targetMin,
                    ceil(srcWidth.toDouble() * targetMin / INPUT_WIDTH).toInt(),
                ),
            )
            return minW to minH
        }

        val REQUIRED_LIBRARIES = listOf(
            "libQnnHtp.so",
            "libQnnSystem.so",
            "libQnnHtpPrepare.so",
            "libLiteRtCompilerPlugin_Qualcomm.so",
            "libLiteRtDispatch_Qualcomm.so",
        )
        val MEDIATEK_REQUIRED_LIBRARIES = listOf(
            "libLiteRtCompilerPlugin_MediaTek.so",
            "libLiteRtDispatch_MediaTek.so",
        )
        val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")
    }
}
