package eu.kanade.translation.engines.vision.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import eu.kanade.translation.engines.runtime.onnx.DeviceCapability
import eu.kanade.translation.engines.runtime.onnx.OnnxRuntimeProvider
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.pools.DirectBufferPool
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

data class Ocr48pxCtcTiming(
    val preprocessMs: Double,
    val neuralForwardMs: Double,
    val ctcDecodeMs: Double,
    val totalMs: Double,
)

/**
 * Recognizer for `manga-image-translator`'s non-autoregressive `ocr_48px_ctc` model
 * (`mit48pxctc_ocr_int8.onnx` or static-width LiteRT FP16 `.tflite` buckets + `alphabet-all-v5.txt`).
 *
 * Reads horizontal text lines at fixed height 48 px in a single CTC forward pass,
 * eliminating autoregressive repetition loops on CJK/EN manga text.
 * Supports both ONNX Runtime CPU and LiteRT (NPU → GPU → CPU XNNPACK) backends.
 */
class Ocr48pxCtcEngine : RoiOcrEngine {

    override val prefersHorizontalText: Boolean = true

    override var executionProviderLabel: String = "uninitialized"
        private set

    var requestedProviderLabel: String = "automatic"
        private set

    @Volatile
    var lastTiming: Ocr48pxCtcTiming? = null
        private set

    private var session: OrtSession? = null
    private var inputName: String = "image"
    private var alphabet: List<String> = emptyList()
    private var pixelsScratch = IntArray(0)

    // LiteRT backend state
    private var liteRtModelFiles: Map<Int, File> = emptyMap()
    private var liteRtWidthsSorted: List<Int> = emptyList()
    private var liteRtPreferNpu: Boolean = false
    private var liteRtPreferGpu: Boolean = true
    private var liteRtAllowXnnpackFallback: Boolean = true
    private var liteRtNumThreads: Int = DEFAULT_LITERT_CPU_THREADS
    private var liteRtFallbackInitializer: (() -> Unit)? = null
    private var liteRtEnvironment: Environment? = null
    private val liteRtLock = Any()
    private val liteRtRunners = LinkedHashMap<Int, Ocr48pxCtcLiteRtRunner>(4, 0.75f, true)

    internal val isLiteRtActive: Boolean
        get() = liteRtModelFiles.isNotEmpty()

    private val inputBufferPool = DirectBufferPool(
        MAX_BATCH_SIZE * 3 * TARGET_HEIGHT * MAX_WIDTH * 4,
        maxPoolSize = 2,
    )

    fun initialize(modelFile: File, dictionaryFile: File) {
        closeBackends()
        requestedProviderLabel = "cpu"
        alphabet = BufferedReader(InputStreamReader(dictionaryFile.inputStream(), Charsets.UTF_8)).use { reader ->
            parseAlphabet(reader.lineSequence())
        }
        val created = try {
            OnnxRuntimeProvider.createSessionWithFallback(
                modelPath = modelFile.absolutePath,
                useAccelerator = false,
                configure = { opts ->
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    opts.setIntraOpNumThreads(4)
                    opts.setInterOpNumThreads(1)
                },
                providerSink = { executionProviderLabel = it },
            )
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "ocr_48px_ctc ALL_OPT failed, retrying BASIC_OPT" }
            OnnxRuntimeProvider.createSessionWithFallback(
                modelPath = modelFile.absolutePath,
                useAccelerator = false,
                configure = { opts ->
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                    opts.setIntraOpNumThreads(4)
                    opts.setInterOpNumThreads(1)
                },
                providerSink = { executionProviderLabel = it },
            )
        }
        session = created
        inputName = created.inputNames.firstOrNull() ?: "image"
        logcat(LogPriority.INFO) {
            "ocr_48px_ctc init OK: provider=$executionProviderLabel input=$inputName vocab=${alphabet.size}"
        }
    }

    /**
     * Opt-in LiteRT backend for static-width NHWC FP16 FlatBuffers (`mit48pxctc_<W>_fp16.tflite`).
     * Defaults to CPU XNNPACK (`litert_xnnpack`): on-device SM7435 benchmarks showed
     * `litert_gpu_delegate` FP16 degrades CJK accuracy and `litert_npu_qualcomm` FP16 is
     * ~10x slower without static quantization, whereas `litert_xnnpack` preserves ~99% FP32 parity.
     */
    fun initializeLiteRt(
        modelFilesByWidth: Map<Int, File>,
        dictionaryFile: File,
        context: Context? = null,
        preferNpu: Boolean = false,
        preferGpu: Boolean = false,
        allowXnnpackFallback: Boolean = true,
        numThreads: Int = DEFAULT_LITERT_CPU_THREADS,
        fallbackInitializer: (() -> Unit)? = null,
    ) {
        require(modelFilesByWidth.isNotEmpty()) {
            "LiteRT OCR 48px CTC requires at least one width bucket model"
        }
        modelFilesByWidth.forEach { (width, file) ->
            require(width > 0 && width % 4 == 0) {
                "LiteRT OCR 48px CTC width bucket must be a positive multiple of 4: $width"
            }
            require(file.exists() && file.isFile) {
                "LiteRT OCR 48px CTC model for width $width does not exist: ${file.absolutePath}"
            }
        }
        require(dictionaryFile.exists() && dictionaryFile.isFile) {
            "LiteRT OCR 48px CTC dictionary does not exist: ${dictionaryFile.absolutePath}"
        }

        closeBackends()

        val useNpu = preferNpu && context != null
        liteRtModelFiles = modelFilesByWidth
        liteRtWidthsSorted = modelFilesByWidth.keys.sorted()
        liteRtPreferNpu = useNpu
        liteRtPreferGpu = preferGpu
        liteRtAllowXnnpackFallback = allowXnnpackFallback
        liteRtNumThreads = numThreads
        liteRtFallbackInitializer = fallbackInitializer

        requestedProviderLabel = when {
            useNpu -> DeviceCapability.liteRtNpuProviderLabel
            preferGpu -> "litert_gpu_delegate"
            else -> "litert_xnnpack"
        }

        alphabet = BufferedReader(InputStreamReader(dictionaryFile.inputStream(), Charsets.UTF_8)).use { reader ->
            parseAlphabet(reader.lineSequence())
        }

        liteRtEnvironment = if (useNpu) {
            val nativeLibDir = context!!.applicationInfo.nativeLibraryDir
            Environment.create(
                context.applicationContext,
                mapOf(
                    Environment.Option.DispatchLibraryDir to nativeLibDir,
                    Environment.Option.CompilerPluginLibraryDir to nativeLibDir,
                ),
                true,
            )
        } else {
            Environment.create()
        }
        executionProviderLabel = "litert_uninitialized"

        logcat(LogPriority.INFO) {
            "ocr_48px_ctc LiteRT configured: widths=$liteRtWidthsSorted preferNpu=$useNpu " +
                "preferGpu=$preferGpu allowXnnpackFallback=$allowXnnpackFallback threads=$numThreads vocab=${alphabet.size}"
        }
    }

    override suspend fun recognize(crop: Bitmap): String = recognizeWithConf(crop).first

    override suspend fun recognizeWithConf(crop: Bitmap): Pair<String, Float> {
        if (crop.width <= 0 || crop.height <= 0 || alphabet.isEmpty()) return "" to 0f

        if (liteRtModelFiles.isNotEmpty()) {
            try {
                return recognizeWithConfLiteRt(crop)
            } catch (liteRtError: Throwable) {
                val fallbackInitializer = synchronized(liteRtLock) {
                    val fallback = liteRtFallbackInitializer
                    liteRtFallbackInitializer = null
                    liteRtModelFiles = emptyMap()
                    liteRtWidthsSorted = emptyList()
                    fallback
                } ?: throw liteRtError

                closeLiteRtRunners()
                logcat(LogPriority.WARN, liteRtError) {
                    "LiteRT ocr_48px_ctc failed; switching to ONNX fallback"
                }
                try {
                    fallbackInitializer()
                } catch (fallbackError: Throwable) {
                    fallbackError.addSuppressed(liteRtError)
                    throw fallbackError
                }
                return recognizeWithConf(crop)
            }
        }

        val activeSession = session ?: return "" to 0f
        val totalStart = System.nanoTime()

        val targetW = computeTargetWidth(crop.width, crop.height)
        val paddedW = computeOnnxPaddedWidth(targetW)
        val scaled = if (crop.width == targetW && crop.height == TARGET_HEIGHT) {
            crop
        } else {
            Bitmap.createScaledBitmap(crop, targetW, TARGET_HEIGHT, true)
        }

        val floatBuf = inputBufferPool.acquire()
        try {
            val preStart = System.nanoTime()
            val cropPlane = TARGET_HEIGHT * targetW
            if (pixelsScratch.size < cropPlane) {
                pixelsScratch = IntArray(cropPlane)
            }
            scaled.getPixels(pixelsScratch, 0, targetW, 0, 0, targetW, TARGET_HEIGHT)
            val sharpened = applyMildUnsharpMask(pixelsScratch, targetW, TARGET_HEIGHT)

            val paddedPlane = TARGET_HEIGHT * paddedW
            floatBuf.clear()
            packOnnxNchwBgrWithRightPad(
                sharpenedPixels = sharpened,
                targetWidth = targetW,
                paddedWidth = paddedW,
                height = TARGET_HEIGHT,
                outNchw = floatBuf,
                batchBase = 0,
            )
            floatBuf.limit(3 * paddedPlane)
            floatBuf.position(0)
            val preMs = (System.nanoTime() - preStart) / 1_000_000.0

            val shape = longArrayOf(1L, 3L, TARGET_HEIGHT.toLong(), paddedW.toLong())
            OnnxTensor.createTensor(OnnxRuntimeProvider.environment, floatBuf, shape).use { tensor ->
                val fwdStart = System.nanoTime()
                activeSession.run(mapOf(inputName to tensor)).use { results ->
                    val fwdMs = (System.nanoTime() - fwdStart) / 1_000_000.0
                    val decStart = System.nanoTime()
                    val logitsTensor = results[0] as? OnnxTensor ?: return "" to 0f
                    val tensorShape = logitsTensor.info.shape
                    if (tensorShape.size < 3) return "" to 0f
                    val timeSteps = tensorShape[1].toInt()
                    val vocabSize = tensorShape[2].toInt()
                    val outBuf = logitsTensor.floatBuffer
                    val logits = FloatArray(timeSteps * vocabSize)
                    outBuf.get(logits)
                    val decoded = decodeCtcLogits(logits, timeSteps, vocabSize, alphabet)
                    val decMs = (System.nanoTime() - decStart) / 1_000_000.0
                    lastTiming = Ocr48pxCtcTiming(
                        preprocessMs = preMs,
                        neuralForwardMs = fwdMs,
                        ctcDecodeMs = decMs,
                        totalMs = (System.nanoTime() - totalStart) / 1_000_000.0,
                    )
                    return decoded
                }
            }
        } finally {
            inputBufferPool.release(floatBuf)
            if (scaled !== crop) {
                scaled.recycle()
            }
        }
    }

    private fun recognizeWithConfLiteRt(crop: Bitmap): Pair<String, Float> {
        val totalStart = System.nanoTime()
        val rawTargetW = computeTargetWidth(crop.width, crop.height)
        val bucketW = liteRtWidthBucketFor(rawTargetW, liteRtWidthsSorted)
        val targetW = min(bucketW, rawTargetW)

        val preStart = System.nanoTime()
        val scaled = if (crop.width == targetW && crop.height == TARGET_HEIGHT) {
            crop
        } else {
            Bitmap.createScaledBitmap(crop, targetW, TARGET_HEIGHT, true)
        }

        val sharpened: IntArray
        try {
            val cropPlane = TARGET_HEIGHT * targetW
            if (pixelsScratch.size < cropPlane) {
                pixelsScratch = IntArray(cropPlane)
            }
            scaled.getPixels(pixelsScratch, 0, targetW, 0, 0, targetW, TARGET_HEIGHT)
            sharpened = applyMildUnsharpMask(pixelsScratch, targetW, TARGET_HEIGHT)
        } finally {
            if (scaled !== crop) {
                scaled.recycle()
            }
        }

        val (decoded, preMs, fwdMs, decMs) = synchronized(liteRtLock) {
            val runner = liteRtRunners[bucketW] ?: run {
                while (liteRtRunners.size >= MAX_RESIDENT_LITERT_RUNNERS) {
                    val oldestWidth = liteRtRunners.entries.first().key
                    liteRtRunners.remove(oldestWidth)?.close()
                }
                createLiteRtRunner(bucketW).also { created ->
                    liteRtRunners[bucketW] = created
                }
            }

            preprocessLiteRtNhwcBgr(
                sharpenedPixels = sharpened,
                targetWidth = targetW,
                bucketWidth = bucketW,
                height = TARGET_HEIGHT,
                outNhwc = runner.inputFloats,
            )
            val preElapsedMs = (System.nanoTime() - preStart) / 1_000_000.0

            val fwdStart = System.nanoTime()
            val logits = runner.runInference()
            val fwdElapsedMs = (System.nanoTime() - fwdStart) / 1_000_000.0
            executionProviderLabel = runner.executionProviderLabel

            val decStart = System.nanoTime()
            val vocabSize = alphabet.size
            val totalTimeSteps = if (vocabSize > 0) logits.size / vocabSize else 0
            val activeTimeSteps = min(totalTimeSteps, max(1, targetW / 4 + 1))
            val result = decodeCtcLogits(logits, activeTimeSteps, vocabSize, alphabet)
            val decElapsedMs = (System.nanoTime() - decStart) / 1_000_000.0

            Quad(result, preElapsedMs, fwdElapsedMs, decElapsedMs)
        }

        lastTiming = Ocr48pxCtcTiming(
            preprocessMs = preMs,
            neuralForwardMs = fwdMs,
            ctcDecodeMs = decMs,
            totalMs = (System.nanoTime() - totalStart) / 1_000_000.0,
        )
        return decoded
    }

    private fun createLiteRtRunner(widthBucket: Int): Ocr48pxCtcLiteRtRunner {
        val modelFile = checkNotNull(liteRtModelFiles[widthBucket]) {
            "No LiteRT OCR 48px CTC model configured for width $widthBucket"
        }
        val env = checkNotNull(liteRtEnvironment) {
            "LiteRT Environment is not initialized"
        }
        return Ocr48pxCtcLiteRtRunner(
            modelFile = modelFile,
            expectedWidth = widthBucket,
            preferNpu = liteRtPreferNpu,
            preferGpu = liteRtPreferGpu,
            allowXnnpackFallback = liteRtAllowXnnpackFallback,
            numThreads = liteRtNumThreads,
            onNpuFallback = { liteRtPreferNpu = false },
            onGpuFallback = { liteRtPreferGpu = false },
            env = env,
        )
    }

    override suspend fun recognizeBatchWithConf(crops: List<Bitmap>): List<Pair<String, Float>> {
        if (crops.isEmpty() || alphabet.isEmpty()) return List(crops.size) { "" to 0f }
        if (crops.size == 1) return listOf(recognizeWithConf(crops[0]))

        if (liteRtModelFiles.isNotEmpty()) {
            val results = MutableList(crops.size) { "" to 0f }
            val byBucket = LinkedHashMap<Int, MutableList<Pair<Int, Bitmap>>>()
            for (i in crops.indices) {
                val crop = crops[i]
                if (crop.width <= 0 || crop.height <= 0) continue
                val targetW = computeTargetWidth(crop.width, crop.height)
                val bucketW = liteRtWidthBucketFor(targetW, liteRtWidthsSorted)
                byBucket.getOrPut(bucketW) { mutableListOf() }.add(i to crop)
            }
            for ((_, items) in byBucket) {
                for ((origIdx, crop) in items) {
                    results[origIdx] = recognizeWithConf(crop)
                }
            }
            return results
        }

        val activeSession = session ?: return List(crops.size) { "" to 0f }
        val results = MutableList(crops.size) { "" to 0f }
        val byBucket = LinkedHashMap<Int, MutableList<Pair<Int, Bitmap>>>()
        for (i in crops.indices) {
            val crop = crops[i]
            if (crop.width <= 0 || crop.height <= 0) continue
            val targetW = computeTargetWidth(crop.width, crop.height)
            val bucketW = widthBucketFor(computeOnnxPaddedWidth(targetW))
            byBucket.getOrPut(bucketW) { mutableListOf() }.add(i to crop)
        }

        for ((bucketW, items) in byBucket) {
            for (chunk in items.chunked(MAX_BATCH_SIZE)) {
                if (chunk.size == 1) {
                    val (origIdx, crop) = chunk[0]
                    results[origIdx] = recognizeWithConf(crop)
                    continue
                }
                val batchSize = chunk.size
                val planeSize = TARGET_HEIGHT * bucketW
                val itemFloats = 3 * planeSize
                val floatBuf = inputBufferPool.acquire()
                try {
                    floatBuf.clear()
                    for ((bIdx, pair) in chunk.withIndex()) {
                        val crop = pair.second
                        val targetW = min(bucketW, computeTargetWidth(crop.width, crop.height))
                        val scaled = if (crop.width == targetW && crop.height == TARGET_HEIGHT) {
                            crop
                        } else {
                            Bitmap.createScaledBitmap(crop, targetW, TARGET_HEIGHT, true)
                        }
                        try {
                            val cropPlane = TARGET_HEIGHT * targetW
                            if (pixelsScratch.size < cropPlane) {
                                pixelsScratch = IntArray(cropPlane)
                            }
                            scaled.getPixels(pixelsScratch, 0, targetW, 0, 0, targetW, TARGET_HEIGHT)
                            val sharpened = applyMildUnsharpMask(pixelsScratch, targetW, TARGET_HEIGHT)
                            val batchBase = bIdx * itemFloats
                            for (y in 0 until TARGET_HEIGHT) {
                                val srcRow = y * targetW
                                val dstRow = y * bucketW
                                val padPx = if (targetW > 0) sharpened[srcRow + targetW - 1] else 0xFFFFFFFF.toInt()
                                for (x in 0 until bucketW) {
                                    val px = if (x < targetW) sharpened[srcRow + x] else padPx
                                    val dstIdx = dstRow + x
                                    val b = (px and 0xFF)
                                    val g = (px ushr 8) and 0xFF
                                    val r = (px ushr 16) and 0xFF
                                    floatBuf.put(batchBase + dstIdx, (b - 127.5f) / 127.5f)
                                    floatBuf.put(batchBase + planeSize + dstIdx, (g - 127.5f) / 127.5f)
                                    floatBuf.put(batchBase + 2 * planeSize + dstIdx, (r - 127.5f) / 127.5f)
                                }
                            }
                        } finally {
                            if (scaled !== crop) {
                                scaled.recycle()
                            }
                        }
                    }
                    floatBuf.limit(batchSize * itemFloats)
                    floatBuf.position(0)

                    val shape = longArrayOf(batchSize.toLong(), 3L, TARGET_HEIGHT.toLong(), bucketW.toLong())
                    OnnxTensor.createTensor(OnnxRuntimeProvider.environment, floatBuf, shape).use { tensor ->
                        activeSession.run(mapOf(inputName to tensor)).use { ortRes ->
                            val logitsTensor = ortRes[0] as? OnnxTensor ?: return@use
                            val tensorShape = logitsTensor.info.shape
                            if (tensorShape.size < 3) return@use
                            val outBatch = tensorShape[0].toInt()
                            val timeSteps = tensorShape[1].toInt()
                            val vocabSize = tensorShape[2].toInt()
                            val itemLogitsSize = timeSteps * vocabSize
                            val allLogits = FloatArray(outBatch * itemLogitsSize)
                            logitsTensor.floatBuffer.get(allLogits)
                            for (bIdx in 0 until min(batchSize, outBatch)) {
                                val slice = allLogits.copyOfRange(bIdx * itemLogitsSize, (bIdx + 1) * itemLogitsSize)
                                val origIdx = chunk[bIdx].first
                                results[origIdx] = decodeCtcLogits(slice, timeSteps, vocabSize, alphabet)
                            }
                        }
                    }
                } finally {
                    inputBufferPool.release(floatBuf)
                }
            }
        }
        return results
    }

    private fun closeLiteRtRunners() {
        synchronized(liteRtLock) {
            liteRtRunners.values.forEach { runCatching { it.close() } }
            liteRtRunners.clear()
        }
    }

    private fun closeBackends() {
        try {
            session?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing ocr_48px_ctc session" }
        } finally {
            session = null
        }
        closeLiteRtRunners()
        liteRtModelFiles = emptyMap()
        liteRtWidthsSorted = emptyList()
        liteRtFallbackInitializer = null
        runCatching { liteRtEnvironment?.close() }
        liteRtEnvironment = null
    }

    override fun reclaimPooledMemory() {
        pixelsScratch = IntArray(0)
        inputBufferPool.clear()
        closeLiteRtRunners()
    }

    override fun forceReleaseNativeBuffers() {
        reclaimPooledMemory()
    }

    override fun close() {
        pixelsScratch = IntArray(0)
        inputBufferPool.clear()
        closeBackends()
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    internal companion object {
        const val TARGET_HEIGHT = 48
        const val MIN_WIDTH = 32
        const val MAX_WIDTH = 1536
        const val MAX_BATCH_SIZE = 4
        const val ONNX_RIGHT_PAD_PX = 24
        private const val DEFAULT_LITERT_CPU_THREADS = 4
        private const val MAX_RESIDENT_LITERT_RUNNERS = 3

        private val WIDTH_BUCKETS = intArrayOf(128, 256, 384, 512, 768, 1024, 1536)
        private val SPECIAL_IGNORED_TOKENS = setOf("<UNK>", "<S>", "</S>", "<PAD>", "<BLK>")

        fun parseAlphabet(lines: Sequence<String>): List<String> =
            lines.map { it.trimEnd('\r', '\n') }.toList()

        fun widthBucketFor(width: Int): Int {
            for (b in WIDTH_BUCKETS) {
                if (width <= b) return b
            }
            return MAX_WIDTH
        }

        /**
         * Adds a right-edge margin (`ONNX_RIGHT_PAD_PX`, multiple of 4, clamped to [MAX_WIDTH])
         * so the final glyph is never flush against the right tensor border during CTC decoding.
         */
        fun computeOnnxPaddedWidth(targetWidth: Int): Int {
            val padded = ((targetWidth + ONNX_RIGHT_PAD_PX + 3) / 4) * 4
            return min(MAX_WIDTH, max(MIN_WIDTH, padded))
        }

        /**
         * Packs sharpened ARGB pixels into NCHW `[1, 3, height, paddedWidth]` in BGR channel order
         * normalized to `[-1, 1]`, edge-padding columns `x in targetWidth until paddedWidth`.
         */
        fun packOnnxNchwBgrWithRightPad(
            sharpenedPixels: IntArray,
            targetWidth: Int,
            paddedWidth: Int,
            height: Int,
            outNchw: java.nio.FloatBuffer,
            batchBase: Int = 0,
        ) {
            val safeTargetW = min(targetWidth, paddedWidth)
            val planeSize = height * paddedWidth
            for (y in 0 until height) {
                val srcRow = y * targetWidth
                val dstRow = y * paddedWidth
                val padPx = if (safeTargetW > 0) sharpenedPixels[srcRow + safeTargetW - 1] else 0xFFFFFFFF.toInt()
                for (x in 0 until paddedWidth) {
                    val px = if (x < safeTargetW) sharpenedPixels[srcRow + x] else padPx
                    val dstIdx = dstRow + x
                    val b = (px and 0xFF)
                    val g = (px ushr 8) and 0xFF
                    val r = (px ushr 16) and 0xFF
                    outNchw.put(batchBase + dstIdx, (b - 127.5f) / 127.5f)
                    outNchw.put(batchBase + planeSize + dstIdx, (g - 127.5f) / 127.5f)
                    outNchw.put(batchBase + 2 * planeSize + dstIdx, (r - 127.5f) / 127.5f)
                }
            }
        }

        fun liteRtWidthBucketFor(targetWidth: Int, supportedWidthsSorted: List<Int>): Int {
            require(supportedWidthsSorted.isNotEmpty()) { "supportedWidthsSorted cannot be empty" }
            return supportedWidthsSorted.firstOrNull { targetWidth <= it } ?: supportedWidthsSorted.last()
        }

        /**
         * Packs sharpened ARGB pixels into NHWC `[1, height, bucketWidth, 3]` in BGR channel order
         * normalized to `[-1, 1]`, edge-padding columns `x in targetWidth until bucketWidth`.
         */
        fun preprocessLiteRtNhwcBgr(
            sharpenedPixels: IntArray,
            targetWidth: Int,
            bucketWidth: Int,
            height: Int,
            outNhwc: FloatArray,
        ) {
            val safeTargetW = min(targetWidth, bucketWidth)
            var outIdx = 0
            for (y in 0 until height) {
                val srcRow = y * targetWidth
                val padPx = if (safeTargetW > 0) sharpenedPixels[srcRow + safeTargetW - 1] else 0xFFFFFFFF.toInt()
                for (x in 0 until bucketWidth) {
                    val px = if (x < safeTargetW) sharpenedPixels[srcRow + x] else padPx
                    val b = (px and 0xFF)
                    val g = (px ushr 8) and 0xFF
                    val r = (px ushr 16) and 0xFF
                    outNhwc[outIdx++] = (b - 127.5f) / 127.5f
                    outNhwc[outIdx++] = (g - 127.5f) / 127.5f
                    outNhwc[outIdx++] = (r - 127.5f) / 127.5f
                }
            }
        }

        /**
         * Mild 4-neighbour unsharp mask over [pixels] (`[0 until width*height]`)
         * to sharpen faint UI/SNS strokes after downscaling to 48 px height.
         */
        fun applyMildUnsharpMask(
            pixels: IntArray,
            width: Int,
            height: Int,
            amount: Float = 0.45f,
        ): IntArray {
            if (width <= 2 || height <= 2 || pixels.size < width * height) return pixels
            val out = IntArray(width * height)
            for (y in 0 until height) {
                val row = y * width
                val rowUp = if (y > 0) row - width else row
                val rowDown = if (y < height - 1) row + width else row
                for (x in 0 until width) {
                    val idx = row + x
                    val c = pixels[idx]
                    val left = pixels[if (x > 0) idx - 1 else idx]
                    val right = pixels[if (x < width - 1) idx + 1 else idx]
                    val up = pixels[rowUp + x]
                    val down = pixels[rowDown + x]

                    val r0 = (c ushr 16) and 0xFF
                    val g0 = (c ushr 8) and 0xFF
                    val b0 = c and 0xFF

                    val rAvg = (((left ushr 16) and 0xFF) + ((right ushr 16) and 0xFF) + ((up ushr 16) and 0xFF) + ((down ushr 16) and 0xFF)) * 0.25f
                    val gAvg = (((left ushr 8) and 0xFF) + ((right ushr 8) and 0xFF) + ((up ushr 8) and 0xFF) + ((down ushr 8) and 0xFF)) * 0.25f
                    val bAvg = ((left and 0xFF) + (right and 0xFF) + (up and 0xFF) + (down and 0xFF)) * 0.25f

                    val rOut = (r0 + amount * (r0 - rAvg)).toInt().coerceIn(0, 255)
                    val gOut = (g0 + amount * (g0 - gAvg)).toInt().coerceIn(0, 255)
                    val bOut = (b0 + amount * (b0 - bAvg)).toInt().coerceIn(0, 255)
                    out[idx] = (c and -0x1000000) or (rOut shl 16) or (gOut shl 8) or bOut
                }
            }
            return out
        }

        fun computeTargetWidth(srcWidth: Int, srcHeight: Int): Int {
            if (srcWidth <= 0 || srcHeight <= 0) return MIN_WIDTH
            val proportional = ceil(srcWidth.toDouble() * TARGET_HEIGHT / srcHeight.toDouble()).toInt()
            val rounded = ((proportional + 3) / 4) * 4
            return min(MAX_WIDTH, max(MIN_WIDTH, rounded))
        }

        fun decodeCtcLogits(
            logits: FloatArray,
            timeSteps: Int,
            vocabSize: Int,
            alphabet: List<String>,
        ): Pair<String, Float> {
            if (timeSteps <= 0 || vocabSize <= 0 || alphabet.isEmpty()) return "" to 0f
            val sb = StringBuilder()
            var lastIdx = 0
            var confSum = 0.0
            var emittedCount = 0

            for (t in 0 until timeSteps) {
                val base = t * vocabSize
                var bestIdx = 0
                var bestVal = logits[base]
                for (v in 1 until vocabSize) {
                    val value = logits[base + v]
                    if (value > bestVal) {
                        bestVal = value
                        bestIdx = v
                    }
                }
                if (bestIdx != 0 && bestIdx != lastIdx) {
                    val token = alphabet.getOrNull(bestIdx).orEmpty()
                    if (token.isNotEmpty() && token !in SPECIAL_IGNORED_TOKENS) {
                        sb.append(if (token == "<SP>") " " else token)
                        var expSum = 0.0
                        for (v in 0 until vocabSize) {
                            expSum += exp((logits[base + v] - bestVal).toDouble())
                        }
                        val prob = if (expSum > 0.0) (1.0 / expSum) else 0.0
                        confSum += prob
                        emittedCount++
                    }
                }
                lastIdx = bestIdx
            }

            val avgConf = if (emittedCount > 0) (confSum / emittedCount).toFloat().coerceIn(0f, 1f) else 0f
            return sb.toString().trim() to avgConf
        }
    }
}

private class Ocr48pxCtcLiteRtRunner(
    private val modelFile: File,
    private val expectedWidth: Int,
    private val preferNpu: Boolean,
    private val preferGpu: Boolean,
    private val allowXnnpackFallback: Boolean,
    private val numThreads: Int,
    private val onNpuFallback: () -> Unit,
    private val onGpuFallback: () -> Unit,
    private val env: Environment,
) : AutoCloseable {

    private var model: CompiledModel? = null
    private var inputBuffer: TensorBuffer? = null
    private var outputBuffer: TensorBuffer? = null
    private var npuActive: Boolean = false
    private var gpuActive: Boolean = false

    val inputFloats: FloatArray = FloatArray(1 * Ocr48pxCtcEngine.TARGET_HEIGHT * expectedWidth * 3)

    var executionProviderLabel: String = "litert_uninitialized"
        private set

    init {
        try {
            when {
                preferNpu -> {
                    try {
                        initializeNpu()
                    } catch (failure: Throwable) {
                        closeModel()
                        if (!preferGpu && !allowXnnpackFallback) throw failure
                        onNpuFallback()
                        logcat(LogPriority.WARN, failure) {
                            "ocr_48px_ctc LiteRT NPU init failed for width=$expectedWidth; falling back"
                        }
                        initGpuOrCpu()
                    }
                }
                preferGpu -> initGpuOrCpu()
                else -> initializeCpu()
            }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    private fun initGpuOrCpu() {
        if (preferGpu) {
            try {
                initializeGpu()
                return
            } catch (failure: Throwable) {
                closeModel()
                if (!allowXnnpackFallback) throw failure
                onGpuFallback()
                logcat(LogPriority.WARN, failure) {
                    "ocr_48px_ctc LiteRT GPU init failed for width=$expectedWidth; falling back to CPU"
                }
            }
        }
        initializeCpu()
    }

    fun runInference(): FloatArray {
        return try {
            executeOnce()
        } catch (failure: Throwable) {
            when {
                npuActive && preferGpu -> {
                    logcat(LogPriority.WARN, failure) {
                        "ocr_48px_ctc LiteRT NPU invoke failed for width=$expectedWidth; retrying with GPU/CPU"
                    }
                    onNpuFallback()
                    closeModel()
                    initGpuOrCpu()
                    executeOnce()
                }
                (npuActive || gpuActive) && allowXnnpackFallback -> {
                    logcat(LogPriority.WARN, failure) {
                        "ocr_48px_ctc LiteRT accelerator invoke failed for width=$expectedWidth; retrying with CPU"
                    }
                    if (npuActive) onNpuFallback()
                    if (gpuActive) onGpuFallback()
                    closeModel()
                    initializeCpu()
                    executeOnce()
                }
                else -> throw failure
            }
        }
    }

    private fun executeOnce(): FloatArray {
        val activeModel = checkNotNull(model) { "LiteRT model is closed" }
        val inBuf = checkNotNull(inputBuffer) { "LiteRT input buffer is closed" }
        val outBuf = checkNotNull(outputBuffer) { "LiteRT output buffer is closed" }
        inBuf.writeFloat(inputFloats)
        activeModel.run(listOf(inBuf), listOf(outBuf))
        return outBuf.readFloat()
    }

    private fun initializeNpu() = bind(
        options = CompiledModel.Options(Accelerator.NPU),
        npu = true,
        gpu = false,
        provider = DeviceCapability.liteRtNpuProviderLabel,
    )

    private fun initializeGpu() = bind(
        options = CompiledModel.Options(Accelerator.GPU),
        npu = false,
        gpu = true,
        provider = "litert_gpu_delegate",
    )

    private fun initializeCpu() = bind(
        options = CompiledModel.Options(Accelerator.CPU).apply {
            cpuOptions = CompiledModel.CpuOptions(numThreads = numThreads)
        },
        npu = false,
        gpu = false,
        provider = "litert_xnnpack",
    )

    private fun bind(
        options: CompiledModel.Options,
        npu: Boolean,
        gpu: Boolean,
        provider: String,
    ) {
        val created = CompiledModel.create(modelFile.absolutePath, options, env)
        var inBuf: TensorBuffer? = null
        var outBuf: TensorBuffer? = null
        try {
            val inputs = created.createInputBuffers()
            val outputs = created.createOutputBuffers()
            require(inputs.size == 1 && outputs.size == 1) {
                "ocr_48px_ctc LiteRT ${modelFile.name} tensor counts drifted: inputs=${inputs.size} outputs=${outputs.size}"
            }
            inBuf = inputs[0]
            outBuf = outputs[0]
        } catch (failure: Throwable) {
            runCatching { inBuf?.close() }
            runCatching { outBuf?.close() }
            runCatching { created.close() }
            throw failure
        }
        model = created
        inputBuffer = inBuf
        outputBuffer = outBuf
        npuActive = npu
        gpuActive = gpu
        executionProviderLabel = provider
    }

    private fun closeModel() {
        runCatching { inputBuffer?.close() }
        runCatching { outputBuffer?.close() }
        runCatching { model?.close() }
        inputBuffer = null
        outputBuffer = null
        model = null
        npuActive = false
        gpuActive = false
    }

    override fun close() {
        closeModel()
    }
}
