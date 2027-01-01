package eu.kanade.translation.engines.upscaling

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.google.ai.edge.litert.Environment
import eu.kanade.translation.engines.coloring.MangaColorizationModelStore
import eu.kanade.translation.engines.coloring.isFatal
import eu.kanade.translation.engines.runtime.litert.LiteRtVisionRunner
import eu.kanade.translation.engines.runtime.onnx.DeviceCapability
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.UpscalingModel
import java.io.File
import java.io.FileNotFoundException
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Multi-model on-device super-resolution engine supporting 2x and 4x manga/anime upscalers
 * (`SRVGGNetCompact` and `SPAN` architectures) with 2D halo tiling.
 *
 * Runtime priority per model:
 * 1. Optional quantized LiteRT `.tflite` W8A8/W8A16 (`LiteRtVisionRunner`: NPU/GPU -> CPU XNNPACK) when bundled.
 * 2. Bundled ONNX Runtime `.onnx` FP32 (CPU XNNPACK via [OnnxRuntimeProvider]).
 */
internal class MultiModelUpscalingEngine(
    private val model: UpscalingModel,
    private val deps: Dependencies,
) : PageUpscalingEngine {

    constructor(context: Context, model: UpscalingModel) : this(model, Dependencies.from(context, model))

    override val scale: Int = model.scale

    private var session: Dependencies.TileSession? = null
    private var initialized = false
    private var initFailure: String? = null

    @Synchronized
    override fun isAvailable(): Boolean {
        if (initialized) return session != null
        initialized = true
        return try {
            val active = deps.openSession()
            session = active
            logcat(LogPriority.INFO) {
                "[Upscaler] Ready model=${model.prefValue} scale=${scale}x backend=${active.backendLabel}"
            }
            true
        } catch (failure: Throwable) {
            if (failure.isFatal()) throw failure
            initFailure = failure.message ?: failure.javaClass.simpleName
            logcat(LogPriority.ERROR, failure) {
                "[Upscaler] Initialization failed for ${model.prefValue}"
            }
            closeSession()
            false
        }
    }

    override fun initializationError(): String? = initFailure

    internal data class Slice(
        val inStart: Int,
        val inEnd: Int,
        val cropStart: Int,
        val cropEnd: Int,
        val dstStart: Int,
        val dstEnd: Int,
    )

    internal fun computeSlices(dimSize: Int): List<Slice> {
        require(dimSize > 0) { "Dimension size must be positive: $dimSize" }
        if (dimSize <= TILE_SIDE) {
            return listOf(
                Slice(
                    inStart = 0,
                    inEnd = dimSize,
                    cropStart = 0,
                    cropEnd = dimSize,
                    dstStart = 0,
                    dstEnd = dimSize * scale,
                ),
            )
        }
        val slices = ArrayList<Slice>()
        var pos = 0
        while (pos < dimSize) {
            val inStart = pos
            val inEnd = min(pos + TILE_SIDE, dimSize)
            val tileLen = inEnd - inStart
            val cropStart = if (pos == 0) 0 else HALO
            val cropEnd = if (inEnd == dimSize) tileLen else (TILE_SIDE - HALO)
            val dstStart = (inStart + cropStart) * scale
            val dstEnd = (inStart + cropEnd) * scale
            slices.add(Slice(inStart, inEnd, cropStart, cropEnd, dstStart, dstEnd))
            if (inEnd == dimSize) break
            pos += STEP
        }
        return slices
    }

    @Synchronized
    override fun upscalePage(source: Bitmap): Bitmap {
        val active = session ?: throw IllegalStateException(
            initFailure?.let { "Upscaling unavailable (${model.prefValue}): $it" }
                ?: "Upscaling unavailable (${model.prefValue})",
        )
        require(!source.isRecycled) { "Source bitmap is already recycled" }
        val rawSrcW = source.width
        val rawSrcH = source.height
        require(rawSrcW > 0 && rawSrcH > 0) { "Source bitmap dimensions must be positive (${rawSrcW}x$rawSrcH)" }

        val (srcW, srcH) = computeWorkingInputSize(rawSrcW, rawSrcH, scale)
        val workingSource = if (srcW != rawSrcW || srcH != rawSrcH) {
            logcat(LogPriority.INFO) {
                "[Upscaler] Pre-scaling wide/large page ${rawSrcW}x$rawSrcH -> ${srcW}x$srcH before ${scale}x super-resolution"
            }
            Bitmap.createScaledBitmap(source, srcW, srcH, true)
        } else {
            source
        }

        val outW = srcW * scale
        val outH = srcH * scale
        val outPixels = outW.toLong() * outH.toLong()
        if (outPixels > PageUpscalingEngine.MAX_OUTPUT_PIXELS) {
            if (workingSource !== source && !workingSource.isRecycled) workingSource.recycle()
            throw IllegalArgumentException(
                "Upscaled output ${outW}x$outH ($outPixels px) exceeds limit ${PageUpscalingEngine.MAX_OUTPUT_PIXELS} px",
            )
        }

        val xSlices = computeSlices(srcW)
        val ySlices = computeSlices(srcH)

        val tileOutSide = TILE_SIDE * scale
        val tilePixels = IntArray(TILE_SIDE * TILE_SIDE)
        val tileInput = if (active.isUint8) null else FloatArray(TILE_SIDE * TILE_SIDE * 3)
        val tileInputBytes = if (active.isUint8) ByteArray(TILE_SIDE * TILE_SIDE * 3) else null
        val cropBuffer = IntArray(tileOutSide * tileOutSide)
        val outputBitmap = try {
            Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            if (workingSource !== source && !workingSource.isRecycled) workingSource.recycle()
            throw t
        }

        try {
            for (ys in ySlices) {
                val tileH = ys.inEnd - ys.inStart
                val outCropH = (ys.cropEnd - ys.cropStart) * scale
                for (xs in xSlices) {
                    val tileW = xs.inEnd - xs.inStart
                    val outCropW = (xs.cropEnd - xs.cropStart) * scale

                    workingSource.getPixels(tilePixels, 0, tileW, xs.inStart, ys.inStart, tileW, tileH)
                    if (active.isUint8) {
                        val bytesIn = requireNotNull(tileInputBytes)
                        packTileInputNhwcBytes(tilePixels, tileW, tileH, bytesIn)
                        val bytesOut = active.runTileBytes(bytesIn)
                        extractCroppedArgbNhwcBytes(
                            tileOutput = bytesOut,
                            tileOutSide = tileOutSide,
                            cropStartX = xs.cropStart,
                            cropStartY = ys.cropStart,
                            outCropW = outCropW,
                            outCropH = outCropH,
                            destArgb = cropBuffer,
                        )
                    } else {
                        val floatsIn = requireNotNull(tileInput)
                        if (active.isNchw) {
                            packTileInputNchw(tilePixels, tileW, tileH, floatsIn)
                        } else {
                            packTileInputNhwc(tilePixels, tileW, tileH, floatsIn)
                        }

                        val tileOut = active.runTile(floatsIn)
                        if (active.isNchw) {
                            extractCroppedArgbNchw(
                                tileOutput = tileOut,
                                tileOutSide = tileOutSide,
                                cropStartX = xs.cropStart,
                                cropStartY = ys.cropStart,
                                outCropW = outCropW,
                                outCropH = outCropH,
                                destArgb = cropBuffer,
                            )
                        } else {
                            extractCroppedArgbNhwc(
                                tileOutput = tileOut,
                                tileOutSide = tileOutSide,
                                cropStartX = xs.cropStart,
                                cropStartY = ys.cropStart,
                                outCropW = outCropW,
                                outCropH = outCropH,
                                destArgb = cropBuffer,
                            )
                        }
                    }

                    outputBitmap.setPixels(
                        cropBuffer,
                        0,
                        outCropW,
                        xs.dstStart,
                        ys.dstStart,
                        outCropW,
                        outCropH,
                    )
                }
            }
            return outputBitmap
        } catch (failure: Throwable) {
            outputBitmap.recycle()
            throw failure
        } finally {
            if (workingSource !== source && !workingSource.isRecycled) {
                workingSource.recycle()
            }
        }
    }

    @Synchronized
    override fun close() {
        closeSession()
        initialized = false
        initFailure = null
    }

    private fun closeSession() {
        session?.let { runCatching { it.close() } }
        session = null
    }

    internal fun packTileInputNchw(pixels: IntArray, width: Int, height: Int, dest: FloatArray) {
        val plane = TILE_SIDE * TILE_SIDE
        for (y in 0 until TILE_SIDE) {
            val srcY = min(y, height - 1)
            val srcRow = srcY * width
            val dstRow = y * TILE_SIDE
            for (x in 0 until TILE_SIDE) {
                val argb = pixels[srcRow + min(x, width - 1)]
                val idx = dstRow + x
                dest[idx] = ((argb shr 16) and 0xFF) / 255f
                dest[plane + idx] = ((argb shr 8) and 0xFF) / 255f
                dest[2 * plane + idx] = (argb and 0xFF) / 255f
            }
        }
    }

    internal fun packTileInputNhwc(pixels: IntArray, width: Int, height: Int, dest: FloatArray) {
        for (y in 0 until TILE_SIDE) {
            val srcY = min(y, height - 1)
            val srcRow = srcY * width
            val dstRow = y * TILE_SIDE
            for (x in 0 until TILE_SIDE) {
                val argb = pixels[srcRow + min(x, width - 1)]
                val dst = (dstRow + x) * 3
                dest[dst] = ((argb shr 16) and 0xFF) / 255f
                dest[dst + 1] = ((argb shr 8) and 0xFF) / 255f
                dest[dst + 2] = (argb and 0xFF) / 255f
            }
        }
    }

    internal fun extractCroppedArgbNchw(
        tileOutput: FloatArray,
        tileOutSide: Int,
        cropStartX: Int,
        cropStartY: Int,
        outCropW: Int,
        outCropH: Int,
        destArgb: IntArray,
    ) {
        val plane = tileOutSide * tileOutSide
        val srcBaseY = cropStartY * scale
        val srcBaseX = cropStartX * scale
        for (y in 0 until outCropH) {
            val srcRow = (srcBaseY + y) * tileOutSide
            val dstRow = y * outCropW
            for (x in 0 until outCropW) {
                val idx = srcRow + srcBaseX + x
                val r = (tileOutput[idx].coerceIn(0f, 1f) * 255f).toInt()
                val g = (tileOutput[plane + idx].coerceIn(0f, 1f) * 255f).toInt()
                val b = (tileOutput[2 * plane + idx].coerceIn(0f, 1f) * 255f).toInt()
                destArgb[dstRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    internal fun extractCroppedArgbNhwc(
        tileOutput: FloatArray,
        tileOutSide: Int,
        cropStartX: Int,
        cropStartY: Int,
        outCropW: Int,
        outCropH: Int,
        destArgb: IntArray,
    ) {
        val srcBaseY = cropStartY * scale
        val srcBaseX = cropStartX * scale
        for (y in 0 until outCropH) {
            val srcRow = (srcBaseY + y) * tileOutSide
            val dstRow = y * outCropW
            for (x in 0 until outCropW) {
                val src = (srcRow + srcBaseX + x) * 3
                val r = (tileOutput[src].coerceIn(0f, 1f) * 255f).toInt()
                val g = (tileOutput[src + 1].coerceIn(0f, 1f) * 255f).toInt()
                val b = (tileOutput[src + 2].coerceIn(0f, 1f) * 255f).toInt()
                destArgb[dstRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    internal fun packTileInputNhwcBytes(pixels: IntArray, width: Int, height: Int, dest: ByteArray) {
        for (y in 0 until TILE_SIDE) {
            val srcY = min(y, height - 1)
            val srcRow = srcY * width
            val dstRow = y * TILE_SIDE
            for (x in 0 until TILE_SIDE) {
                val argb = pixels[srcRow + min(x, width - 1)]
                val dst = (dstRow + x) * 3
                dest[dst] = ((argb shr 16) and 0xFF).toByte()
                dest[dst + 1] = ((argb shr 8) and 0xFF).toByte()
                dest[dst + 2] = (argb and 0xFF).toByte()
            }
        }
    }

    internal fun extractCroppedArgbNhwcBytes(
        tileOutput: ByteArray,
        tileOutSide: Int,
        cropStartX: Int,
        cropStartY: Int,
        outCropW: Int,
        outCropH: Int,
        destArgb: IntArray,
    ) {
        val srcBaseY = cropStartY * scale
        val srcBaseX = cropStartX * scale
        for (y in 0 until outCropH) {
            val srcRow = (srcBaseY + y) * tileOutSide
            val dstRow = y * outCropW
            for (x in 0 until outCropW) {
                val src = (srcRow + srcBaseX + x) * 3
                var r = tileOutput[src].toInt() and 0xFF
                var g = tileOutput[src + 1].toInt() and 0xFF
                var b = tileOutput[src + 2].toInt() and 0xFF
                // Subtle white-point snap for W8A8 quantized upscalers: restores
                // pure white manga margins (~249-254 neutral) without altering pastels.
                if (r >= 249 && g >= 249 && b >= 249) {
                    val maxC = maxOf(r, g, b)
                    val minC = minOf(r, g, b)
                    if (maxC - minC <= 4) {
                        r = 255
                        g = 255
                        b = 255
                    }
                }
                destArgb[dstRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    internal class Dependencies(
        val openSession: () -> TileSession,
    ) {
        internal interface TileSession : AutoCloseable {
            val isNchw: Boolean
            val isUint8: Boolean get() = false
            val backendLabel: String
            fun runTile(input: FloatArray): FloatArray
            fun runTileBytes(input: ByteArray): ByteArray =
                throw UnsupportedOperationException("UINT8 tile execution not supported by $backendLabel")
        }

        internal companion object {
            fun from(context: Context, model: UpscalingModel): Dependencies {
                val appContext = context.applicationContext
                return Dependencies(
                    openSession = { openBestSession(appContext, model) },
                )
            }

            private fun openBestSession(context: Context, model: UpscalingModel): TileSession {
                val tfliteFileName = model.tfliteAssetPath.substringAfterLast('/')
                val tfliteFile = extractAssetIfPresent(
                    context = context,
                    assetPath = model.tfliteAssetPath,
                    destFile = File(context.noBackupFilesDir, "$MODEL_CACHE_DIR/$tfliteFileName"),
                )
                if (tfliteFile != null) {
                    val litertSession = runCatching {
                        LiteRtTileSession.open(context, tfliteFile)
                    }.onFailure { err ->
                        logcat(LogPriority.WARN, err) {
                            "[Upscaler] LiteRT init failed for ${model.prefValue}; falling back to ONNX"
                        }
                    }.getOrNull()
                    if (litertSession != null) return litertSession
                }

                val onnxFile = extractAssetIfPresent(
                    context = context,
                    assetPath = model.onnxAssetPath,
                    destFile = File(context.noBackupFilesDir, "$MODEL_CACHE_DIR/${model.fileNameStem}.onnx"),
                ) ?: error("Upscaling model artifact not found in assets: ${model.onnxAssetPath}")

                return OnnxTileSession.open(onnxFile)
            }

            private fun extractAssetIfPresent(context: Context, assetPath: String, destFile: File): File? {
                val assetExists = try {
                    context.assets.open(assetPath).use { }
                    true
                } catch (_: FileNotFoundException) {
                    false
                }
                if (!assetExists) {
                    return if (destFile.isFile && destFile.length() > 0L) destFile else null
                }
                if (destFile.isFile && destFile.length() > 0L) {
                    // Re-extract only if file size differs from asset or missing.
                    val expectedLen = runCatching { context.assets.openFd(assetPath).use { it.length } }.getOrNull()
                    if (expectedLen != null && expectedLen == destFile.length()) {
                        return destFile
                    }
                }
                destFile.parentFile?.mkdirs()
                val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
                return try {
                    MangaColorizationModelStore.copyAssetWithDigest(context, assetPath, tmp)
                    if (!tmp.renameTo(destFile)) {
                        tmp.copyTo(destFile, overwrite = true)
                        tmp.delete()
                    }
                    destFile
                } catch (failure: Throwable) {
                    tmp.delete()
                    if (failure.isFatal()) throw failure
                    throw IllegalStateException("Failed extracting $assetPath: ${failure.message}", failure)
                }
            }
        }
    }

    private class LiteRtTileSession private constructor(
        private val env: Environment,
        private val runner: LiteRtVisionRunner,
        override val isUint8: Boolean,
    ) : Dependencies.TileSession {

        override val isNchw: Boolean = false
        override val backendLabel: String get() = runner.executionProviderLabel

        override fun runTile(input: FloatArray): FloatArray {
            return runner.runWithCpuRetry {
                runner.writeInputFloats(0, input)
                runner.runInference()
                runner.readOutputFloats(0)
            }
        }

        override fun runTileBytes(input: ByteArray): ByteArray {
            return runner.runWithCpuRetry {
                runner.writeInputBytes(0, input)
                runner.runInference()
                runner.readOutputBytes(0)
            }
        }

        override fun close() {
            runCatching { runner.close() }
            runCatching { env.close() }
        }

        companion object {
            fun open(context: Context, modelFile: File): LiteRtTileSession {
                val nativeLibDir = context.applicationInfo.nativeLibraryDir
                val env = Environment.create(
                    context.applicationContext,
                    mapOf(
                        Environment.Option.DispatchLibraryDir to nativeLibDir,
                        Environment.Option.CompilerPluginLibraryDir to nativeLibDir,
                    ),
                )
                return try {
                    val runner = LiteRtVisionRunner(
                        modelFile = modelFile,
                        inputCount = 1,
                        outputCount = 1,
                        preferGpu = true,
                        numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
                        onGpuFallback = {},
                        env = env,
                        preferNpu = DeviceCapability.supportsLiteRtNpu,
                    )
                    val isUint8 = modelFile.name.contains("w8a8", ignoreCase = true)
                    LiteRtTileSession(env, runner, isUint8)
                } catch (failure: Throwable) {
                    runCatching { env.close() }
                    throw failure
                }
            }
        }
    }

    private class OnnxTileSession private constructor(
        private val env: OrtEnvironment,
        private val session: OrtSession,
        private val inputName: String,
    ) : Dependencies.TileSession {

        override val isNchw: Boolean = true
        override val backendLabel: String = "onnx_cpu_xnnpack"

        private val inputShape = longArrayOf(1L, 3L, TILE_SIDE.toLong(), TILE_SIDE.toLong())

        override fun runTile(input: FloatArray): FloatArray {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(input), inputShape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { results ->
                    val outputTensor = results[0] as OnnxTensor
                    val fb = outputTensor.floatBuffer
                    val out = FloatArray(fb.remaining())
                    fb.get(out)
                    return out
                }
            }
        }

        override fun close() {
            runCatching { session.close() }
        }

        companion object {
            fun open(modelFile: File): OnnxTileSession {
                val env = OrtEnvironment.getEnvironment()
                val options = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    runCatching { addXnnpack(emptyMap()) }
                }
                val session = try {
                    env.createSession(modelFile.absolutePath, options)
                } finally {
                    runCatching { options.close() }
                }
                val inputName = session.inputNames.firstOrNull()
                    ?: error("ONNX upscaling model ${modelFile.name} has no input tensor")
                return OnnxTileSession(env, session, inputName)
            }
        }
    }

    internal companion object {
        const val MODEL_CACHE_DIR = "tachiyomi-models/upscaling"
        const val TILE_SIDE = 128
        const val HALO = 16
        const val STEP = TILE_SIDE - 2 * HALO // 96

        fun maxInputDimensionForScale(scale: Int): Int =
            if (scale <= 2) 4096 else PageUpscalingEngine.MAX_INPUT_DIMENSION

        /**
         * Computes aspect-preserving working input dimensions bounded by both
         * [maxInputDimensionForScale] and [PageUpscalingEngine.MAX_OUTPUT_PIXELS],
         * so wide double-page spreads (e.g. 2770x1500, 3000x1500) are smoothly
         * pre-scaled (e.g. -> 2048x1024 -> 8192x4096 at 4x) instead of failing.
         */
        fun computeWorkingInputSize(srcW: Int, srcH: Int, scale: Int): Pair<Int, Int> {
            require(srcW > 0 && srcH > 0) { "Source dimensions must be positive (${srcW}x$srcH)" }
            require(scale > 0) { "Scale must be positive ($scale)" }
            val maxDim = maxInputDimensionForScale(scale)
            val maxInputPixels = PageUpscalingEngine.MAX_OUTPUT_PIXELS / (scale.toLong() * scale.toLong())
            val dimRatio = maxDim.toDouble() / max(srcW, srcH).toDouble()
            val srcPixels = srcW.toLong() * srcH.toLong()
            val pixelRatio = if (srcPixels > maxInputPixels) {
                sqrt(maxInputPixels.toDouble() / srcPixels.toDouble())
            } else {
                1.0
            }
            val factor = min(1.0, min(dimRatio, pixelRatio))
            if (factor >= 1.0) return srcW to srcH
            val workW = (srcW * factor).roundToInt().coerceIn(1, maxDim)
            val workH = (srcH * factor).roundToInt().coerceIn(1, maxDim)
            return workW to workH
        }
    }
}
