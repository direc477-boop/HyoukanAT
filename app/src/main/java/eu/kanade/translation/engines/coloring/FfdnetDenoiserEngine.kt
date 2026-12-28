package eu.kanade.translation.engines.coloring

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.google.ai.edge.litert.Environment
import eu.kanade.translation.engines.runtime.litert.LiteRtVisionRunner
import eu.kanade.translation.engines.runtime.onnx.DeviceCapability
import eu.kanade.translation.engines.runtime.onnx.OnnxModelStore
import eu.kanade.translation.engines.runtime.onnx.OnnxRuntimeProvider
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * On-device FFDNet denoising engine for pre-colorization screentone removal.
 * Matches upstream `qweasdd/manga-colorization-v2` (`denoising/denoiser.py`):
 * area-downscales images above [MAX_DENOISE_LONG_SIDE] (`1200 px`) before running FFDNet (`sigma=25` baked)
 * so coarse screentone dots fall inside FFDNet's receptive field and dissolve cleanly.
 *
 * Runtime priority:
 * 1. Generic static-tile LiteRT W8A8 (`ffdnet_512_w8a8.tflite`: Qualcomm/MediaTek NPU UINT8 I/O -> GPU -> CPU XNNPACK).
 * 2. Generic static-tile LiteRT FP16 (`ffdnet_512_fp16.tflite`: GPU OpenCL/GLES).
 * 3. Dynamic-shape ONNX FP16 (`ffdnet_fp16.onnx`: CPU fallback).
 */
internal class FfdnetDenoiserEngine(
    private val deps: Dependencies,
) : AutoCloseable {

    constructor(context: Context) : this(Dependencies.from(context))

    private var session: Dependencies.Session? = null
    private var initialized = false
    private var initError: String? = null

    @Synchronized
    fun isAvailable(): Boolean {
        if (initialized) return session != null
        initialized = true
        return try {
            val modelFile = deps.resolveModel()
            check(modelFile.isFile && modelFile.length() > 0L) {
                "FFDNet model file is missing or empty: ${modelFile.absolutePath}"
            }
            session = deps.openSession(modelFile)
            initError = null
            true
        } catch (failure: Throwable) {
            if (failure.isFatal()) throw failure
            initError = failure.message ?: failure.javaClass.simpleName
            logcat(LogPriority.ERROR, failure) { "FFDNet initialization failed" }
            runCatching { session?.close() }
            session = null
            false
        }
    }

    internal class DenoisedPlane(
        val gray: ByteArray,
        val width: Int,
        val height: Int,
    )

    fun initializationError(): String? = initError

    /**
     * Denoises [source] at upstream MCV2 scale (`max(width, height) <= 1200` via exact `INTER_AREA`),
     * returning the denoised uint8 grayscale plane at its working dimensions without redundant upscaling.
     */
    @Synchronized
    fun denoiseToPlane(
        source: Bitmap,
        maxLongSide: Int = MAX_DENOISE_LONG_SIDE,
    ): DenoisedPlane {
        val active = session ?: run {
            check(isAvailable()) { initError ?: "FFDNet denoiser session unavailable" }
            checkNotNull(session)
        }
        val width = source.width
        val height = source.height
        require(width > 0 && height > 0) { "invalid source bitmap dimensions: ${width}x$height" }
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        val srcGray = MangaColorizationPreprocessor.grayLFromArgb(pixels)
        return denoiseGrayPlane(active, srcGray, width, height, maxLongSide)
    }

    /** Denoises [source] and returns a row-major unsigned uint8 grayscale byte array at native [source] dims. */
    @Synchronized
    fun denoise(source: Bitmap): ByteArray {
        val denoised = denoiseToPlane(source)
        if (denoised.width == source.width && denoised.height == source.height) {
            return denoised.gray
        }
        return AreaResampler.resample(denoised.gray, denoised.width, denoised.height, source.width, source.height)
    }

    /**
     * Pure JVM-testable grayscale plane denoise with `INTER_AREA` downscale to [maxLongSide] (`1200 px`),
     * matching `FFDNetDenoiser.get_denoised_image(im, resize=True)` in `qweasdd/manga-colorization-v2`.
     */
    internal fun denoiseGrayPlane(
        activeSession: Dependencies.Session,
        srcGray: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        maxLongSide: Int = MAX_DENOISE_LONG_SIDE,
    ): DenoisedPlane {
        require(srcWidth > 0 && srcHeight > 0) { "invalid dimensions: ${srcWidth}x$srcHeight" }
        require(srcGray.size == srcWidth * srcHeight) { "gray buffer size mismatch" }
        require(maxLongSide >= 2) { "maxLongSide must be >= 2" }

        val longSide = max(srcWidth, srcHeight)
        val workW: Int
        val workH: Int
        val workGray: ByteArray
        if (longSide > maxLongSide) {
            val scale = maxLongSide.toDouble() / longSide.toDouble()
            workW = (srcWidth * scale).roundToInt().coerceAtLeast(2)
            workH = (srcHeight * scale).roundToInt().coerceAtLeast(2)
            workGray = AreaResampler.resample(srcGray, srcWidth, srcHeight, workW, workH)
        } else {
            workW = srcWidth
            workH = srcHeight
            workGray = srcGray
        }

        val padW = workW % 2 != 0
        val padH = workH % 2 != 0
        val evenW = if (padW) workW + 1 else workW
        val evenH = if (padH) workH + 1 else workH
        val planeSize = evenW * evenH

        val input = FloatArray(3 * planeSize)
        val gOffset = planeSize
        val bOffset = 2 * planeSize

        for (y in 0 until workH) {
            val srcRow = y * workW
            val dstRow = y * evenW
            for (x in 0 until workW) {
                val v = (workGray[srcRow + x].toInt() and 0xFF) / 255f
                val dstIdx = dstRow + x
                input[dstIdx] = v
                input[dstIdx + gOffset] = v
                input[dstIdx + bOffset] = v
            }
            if (padW) {
                val lastV = input[dstRow + (workW - 1)]
                val padIdx = dstRow + workW
                input[padIdx] = lastV
                input[padIdx + gOffset] = lastV
                input[padIdx + bOffset] = lastV
            }
        }
        if (padH) {
            val lastRow = (workH - 1) * evenW
            val padRow = workH * evenW
            for (x in 0 until evenW) {
                val lastV = input[lastRow + x]
                input[padRow + x] = lastV
                input[padRow + x + gOffset] = lastV
                input[padRow + x + bOffset] = lastV
            }
        }

        val output = activeSession.run(input, evenHeight = evenH, evenWidth = evenW)
        check(output.size >= planeSize) { "FFDNet output smaller than expected plane size $planeSize" }

        val outGray = ByteArray(workW * workH)
        for (y in 0 until workH) {
            val outRow = y * evenW
            val grayRow = y * workW
            for (x in 0 until workW) {
                val v = output[outRow + x]
                outGray[grayRow + x] = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
            }
        }
        return DenoisedPlane(outGray, workW, workH)
    }

    /** Pure pixel array denoise, testable without Bitmap allocations. */
    internal fun denoisePixels(
        activeSession: Dependencies.Session,
        pixels: IntArray,
        width: Int,
        height: Int,
    ): ByteArray {
        val padW = width % 2 != 0
        val padH = height % 2 != 0
        val evenW = if (padW) width + 1 else width
        val evenH = if (padH) height + 1 else height
        val planeSize = evenW * evenH

        // NCHW [1, 3, evenH, evenW] input float array
        val input = FloatArray(3 * planeSize)
        val gOffset = planeSize
        val bOffset = 2 * planeSize

        // Unpack ARGB into normalized float planes [0f, 1f]
        for (y in 0 until height) {
            val srcRow = y * width
            val dstRow = y * evenW
            for (x in 0 until width) {
                val p = pixels[srcRow + x]
                val dstIdx = dstRow + x
                input[dstIdx] = ((p shr 16) and 0xFF) / 255f
                input[dstIdx + gOffset] = ((p shr 8) and 0xFF) / 255f
                input[dstIdx + bOffset] = (p and 0xFF) / 255f
            }
            if (padW) {
                val lastIdx = dstRow + (width - 1)
                val padIdx = dstRow + width
                input[padIdx] = input[lastIdx]
                input[padIdx + gOffset] = input[lastIdx + gOffset]
                input[padIdx + bOffset] = input[lastIdx + bOffset]
            }
        }
        if (padH) {
            val lastRow = (height - 1) * evenW
            val padRow = height * evenW
            for (x in 0 until evenW) {
                input[padRow + x] = input[lastRow + x]
                input[padRow + x + gOffset] = input[lastRow + x + gOffset]
                input[padRow + x + bOffset] = input[lastRow + x + bOffset]
            }
        }

        val output = activeSession.run(input, evenHeight = evenH, evenWidth = evenW)
        check(output.size >= planeSize) { "FFDNet output smaller than expected plane size $planeSize" }

        // Extract channel 0 (R) cropped back to native width x height
        val gray = ByteArray(width * height)
        for (y in 0 until height) {
            val outRow = y * evenW
            val grayRow = y * width
            for (x in 0 until width) {
                val v = output[outRow + x]
                gray[grayRow + x] = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
            }
        }
        return gray
    }

    @Synchronized
    override fun close() {
        session?.let { runCatching { it.close() } }
        session = null
        initialized = false
    }

    internal class Dependencies(
        val resolveModel: () -> File,
        val openSession: (File) -> Session,
    ) {
        internal interface Session : AutoCloseable {
            fun run(input: FloatArray, evenHeight: Int, evenWidth: Int): FloatArray
        }

        internal companion object {
            fun from(context: Context): Dependencies {
                val appContext = context.applicationContext
                val store = OnnxModelStore(appContext)
                return Dependencies(
                    resolveModel = {
                        // Prefer tiled LiteRT W8A8 universally (NPU ~0.7s -> 4-thread INT8 XNNPACK CPU ~1.2s, ~500 MB RAM),
                        // then LiteRT FP16 (GPU OpenCL/GLES), falling back to dynamic ONNX CPU (~5.5s).
                        store.ensureFfdnetLiteRtW8a8()
                            ?: store.ensureFfdnetLiteRt()
                            ?: store.ensureFfdnetDenoising()
                    },
                    openSession = { file ->
                        if (file.extension.equals("tflite", ignoreCase = true)) {
                            runCatching {
                                LiteRtFfdnetSession.open(appContext, file)
                            }.getOrElse { failure ->
                                if (failure.isFatal()) throw failure
                                logcat(LogPriority.WARN, failure) {
                                    "FFDNet LiteRT init failed; falling back to ONNX CPU"
                                }
                                OrtFfdnetSession.open(store.ensureFfdnetDenoising())
                            }
                        } else {
                            OrtFfdnetSession.open(file)
                        }
                    },
                )
            }

            internal fun openOnnxSession(modelFile: File): Session = OrtFfdnetSession.open(modelFile)
        }
    }

    internal class LiteRtFfdnetSession private constructor(
        private val env: Environment,
        private val runner: LiteRtVisionRunner,
        private val isUint8: Boolean,
    ) : Dependencies.Session {

        private val tileInputNhwc = if (isUint8) null else FloatArray(TILE_SIDE * TILE_SIDE * 3)
        private val tileInputNhwcBytes = if (isUint8) ByteArray(TILE_SIDE * TILE_SIDE * 3) else null

        override fun run(input: FloatArray, evenHeight: Int, evenWidth: Int): FloatArray {
            val planeSize = evenHeight * evenWidth
            val gOffset = planeSize
            val bOffset = 2 * planeSize
            val outputPlane = FloatArray(planeSize)

            val ySlices = computeTileSlices(evenHeight)
            val xSlices = computeTileSlices(evenWidth)

            for (ys in ySlices) {
                for (xs in xSlices) {
                    val tileH = ys.inEnd - ys.inStart
                    val tileW = xs.inEnd - xs.inStart
                    val cropW = xs.cropEnd - xs.cropStart
                    val cropH = ys.cropEnd - ys.cropStart
                    if (isUint8) {
                        val bytesIn = requireNotNull(tileInputNhwcBytes)
                        packNchwSubregionToNhwcTileBytes(
                            inputNchw = input,
                            srcWidth = evenWidth,
                            gOffset = gOffset,
                            bOffset = bOffset,
                            startX = xs.inStart,
                            startY = ys.inStart,
                            tileW = tileW,
                            tileH = tileH,
                            destNhwc = bytesIn,
                        )
                        val tileOutBytes = runner.runWithCpuRetry {
                            runner.writeInputBytes(0, bytesIn)
                            runner.runInference()
                            runner.readOutputBytes(0)
                        }
                        for (y in 0 until cropH) {
                            val srcRow = (ys.cropStart + y) * TILE_SIDE + xs.cropStart
                            val dstRow = (ys.dstStart + y) * evenWidth + xs.dstStart
                            for (x in 0 until cropW) {
                                val off = (srcRow + x) * 3
                                val r = tileOutBytes[off].toInt() and 0xFF
                                val g = tileOutBytes[off + 1].toInt() and 0xFF
                                val b = tileOutBytes[off + 2].toInt() and 0xFF
                                outputPlane[dstRow + x] = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                            }
                        }
                    } else {
                        val floatsIn = requireNotNull(tileInputNhwc)
                        packNchwSubregionToNhwcTile(
                            inputNchw = input,
                            srcWidth = evenWidth,
                            gOffset = gOffset,
                            bOffset = bOffset,
                            startX = xs.inStart,
                            startY = ys.inStart,
                            tileW = tileW,
                            tileH = tileH,
                            destNhwc = floatsIn,
                        )
                        val tileOut = runner.runWithCpuRetry {
                            runner.writeInputFloats(0, floatsIn)
                            runner.runInference()
                            runner.readOutputFloats(0)
                        }
                        for (y in 0 until cropH) {
                            val srcRow = (ys.cropStart + y) * TILE_SIDE + xs.cropStart
                            val dstRow = (ys.dstStart + y) * evenWidth + xs.dstStart
                            for (x in 0 until cropW) {
                                val off = (srcRow + x) * 3
                                outputPlane[dstRow + x] =
                                    0.299f * tileOut[off] + 0.587f * tileOut[off + 1] + 0.114f * tileOut[off + 2]
                            }
                        }
                    }
                }
            }
            return outputPlane
        }

        override fun close() {
            runCatching { runner.close() }
            runCatching { env.close() }
        }

        internal data class TileSlice(
            val inStart: Int,
            val inEnd: Int,
            val cropStart: Int,
            val cropEnd: Int,
            val dstStart: Int,
        )

        companion object {
            const val TILE_SIDE = 512
            const val HALO = 24
            const val STEP = TILE_SIDE - 2 * HALO // 464

            internal fun computeTileSlices(dimSize: Int): List<TileSlice> {
                if (dimSize <= TILE_SIDE) {
                    return listOf(
                        TileSlice(
                            inStart = 0,
                            inEnd = dimSize,
                            cropStart = 0,
                            cropEnd = dimSize,
                            dstStart = 0,
                        ),
                    )
                }
                val slices = ArrayList<TileSlice>()
                var pos = 0
                while (pos < dimSize) {
                    val inStart = pos
                    val inEnd = min(pos + TILE_SIDE, dimSize)
                    val tileLen = inEnd - inStart
                    val cropStart = if (pos == 0) 0 else HALO
                    val cropEnd = if (inEnd == dimSize) tileLen else (TILE_SIDE - HALO)
                    slices.add(
                        TileSlice(
                            inStart = inStart,
                            inEnd = inEnd,
                            cropStart = cropStart,
                            cropEnd = cropEnd,
                            dstStart = inStart + cropStart,
                        ),
                    )
                    if (inEnd == dimSize) break
                    pos += STEP
                }
                return slices
            }

            internal fun packNchwSubregionToNhwcTile(
                inputNchw: FloatArray,
                srcWidth: Int,
                gOffset: Int,
                bOffset: Int,
                startX: Int,
                startY: Int,
                tileW: Int,
                tileH: Int,
                destNhwc: FloatArray,
            ) {
                for (y in 0 until TILE_SIDE) {
                    val sy = startY + min(y, tileH - 1)
                    val srcRow = sy * srcWidth
                    val dstRow = y * TILE_SIDE
                    for (x in 0 until TILE_SIDE) {
                        val sx = startX + min(x, tileW - 1)
                        val srcIdx = srcRow + sx
                        val dstIdx = (dstRow + x) * 3
                        destNhwc[dstIdx] = inputNchw[srcIdx]
                        destNhwc[dstIdx + 1] = inputNchw[gOffset + srcIdx]
                        destNhwc[dstIdx + 2] = inputNchw[bOffset + srcIdx]
                    }
                }
            }

            internal fun packNchwSubregionToNhwcTileBytes(
                inputNchw: FloatArray,
                srcWidth: Int,
                gOffset: Int,
                bOffset: Int,
                startX: Int,
                startY: Int,
                tileW: Int,
                tileH: Int,
                destNhwc: ByteArray,
            ) {
                for (y in 0 until TILE_SIDE) {
                    val sy = startY + min(y, tileH - 1)
                    val srcRow = sy * srcWidth
                    val dstRow = y * TILE_SIDE
                    for (x in 0 until TILE_SIDE) {
                        val sx = startX + min(x, tileW - 1)
                        val srcIdx = srcRow + sx
                        val dstIdx = (dstRow + x) * 3
                        destNhwc[dstIdx] = (inputNchw[srcIdx].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                        destNhwc[dstIdx + 1] = (inputNchw[gOffset + srcIdx].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                        destNhwc[dstIdx + 2] = (inputNchw[bOffset + srcIdx].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                    }
                }
            }

            fun open(context: Context, modelFile: File): LiteRtFfdnetSession {
                val nativeLibDir = context.applicationInfo.nativeLibraryDir
                val isUint8 = modelFile.name.contains("w8a8", ignoreCase = true)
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
                        preferGpu = !isUint8,
                        numThreads = MANGA_COLORIZATION_ONNX_THREADS,
                        onGpuFallback = {},
                        env = env,
                        preferNpu = DeviceCapability.supportsLiteRtNpu,
                    )
                    logcat(LogPriority.INFO) {
                        "FFDNet LiteRT ready: backend=${runner.executionProviderLabel} uint8=$isUint8"
                    }
                    LiteRtFfdnetSession(env, runner, isUint8)
                } catch (failure: Throwable) {
                    runCatching { env.close() }
                    throw failure
                }
            }
        }
    }

    private class OrtFfdnetSession(
        private val session: OrtSession,
    ) : Dependencies.Session {

        override fun run(input: FloatArray, evenHeight: Int, evenWidth: Int): FloatArray {
            val shape = longArrayOf(1L, 3L, evenHeight.toLong(), evenWidth.toLong())
            val directInput = ByteBuffer.allocateDirect(input.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(input)
                    flip()
                }
            val tensor = OnnxTensor.createTensor(
                OnnxRuntimeProvider.environment,
                directInput,
                shape,
            )
            val results = try {
                session.run(mapOf(INPUT_NAME to tensor))
            } finally {
                tensor.close()
            }
            return try {
                val outTensor = results[0] as OnnxTensor
                val fb = outTensor.floatBuffer
                val count = fb.capacity()
                val raw = FloatArray(count).also {
                    fb.position(0)
                    fb.get(it)
                }
                val planeSize = evenHeight * evenWidth
                if (count >= planeSize * 3) {
                    FloatArray(planeSize) { idx ->
                        0.299f * raw[idx] + 0.587f * raw[planeSize + idx] + 0.114f * raw[2 * planeSize + idx]
                    }
                } else {
                    raw
                }
            } finally {
                results.close()
            }
        }

        override fun close() {
            session.close()
        }

        companion object {
            private const val INPUT_NAME = "input"

            fun open(modelFile: File): OrtFfdnetSession {
                val options = OnnxRuntimeProvider.createSessionOptions(useAccelerator = false) {
                    it.setIntraOpNumThreads(MANGA_COLORIZATION_ONNX_THREADS)
                }
                val built = try {
                    OnnxRuntimeProvider.environment.createSession(modelFile.absolutePath, options)
                } finally {
                    options.close()
                }
                return OrtFfdnetSession(built)
            }
        }
    }

    internal companion object {
        /** Upstream `qweasdd/manga-colorization-v2` FFDNet spatial cap (`max(H, W) <= 1200`). */
        const val MAX_DENOISE_LONG_SIDE = 1200
    }
}
