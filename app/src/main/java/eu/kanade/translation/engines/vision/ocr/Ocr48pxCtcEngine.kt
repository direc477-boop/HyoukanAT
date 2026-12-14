package eu.kanade.translation.engines.vision.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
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

/**
 * ONNX Runtime recognizer for `manga-image-translator`'s non-autoregressive
 * `ocr_48px_ctc` model (`mit48pxctc_ocr.onnx` + `alphabet-all-v5.txt`).
 *
 * Reads horizontal text lines at fixed height 48 px in a single CTC forward
 * pass, eliminating autoregressive repetition loops on CJK/EN manga text.
 */
class Ocr48pxCtcEngine : RoiOcrEngine {

    override val prefersHorizontalText: Boolean = true

    override var executionProviderLabel: String = "uninitialized"
        private set

    private var session: OrtSession? = null
    private var inputName: String = "image"
    private var alphabet: List<String> = emptyList()
    private var pixelsScratch = IntArray(0)

    private val inputBufferPool = DirectBufferPool(
        MAX_BATCH_SIZE * 3 * TARGET_HEIGHT * MAX_WIDTH * 4,
        maxPoolSize = 2,
    )

    fun initialize(modelFile: File, dictionaryFile: File) {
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

    override suspend fun recognize(crop: Bitmap): String = recognizeWithConf(crop).first

    override suspend fun recognizeWithConf(crop: Bitmap): Pair<String, Float> {
        val activeSession = session ?: return "" to 0f
        if (crop.width <= 0 || crop.height <= 0 || alphabet.isEmpty()) return "" to 0f

        val targetW = computeTargetWidth(crop.width, crop.height)
        val scaled = if (crop.width == targetW && crop.height == TARGET_HEIGHT) {
            crop
        } else {
            Bitmap.createScaledBitmap(crop, targetW, TARGET_HEIGHT, true)
        }

        val floatBuf = inputBufferPool.acquire()
        try {
            val planeSize = TARGET_HEIGHT * targetW
            if (pixelsScratch.size < planeSize) {
                pixelsScratch = IntArray(planeSize)
            }
            scaled.getPixels(pixelsScratch, 0, targetW, 0, 0, targetW, TARGET_HEIGHT)
            val sharpened = applyMildUnsharpMask(pixelsScratch, targetW, TARGET_HEIGHT)

            floatBuf.clear()
            // NCHW [1, 3, 48, targetW], BGR order, (pixel - 127.5) / 127.5
            for (i in 0 until planeSize) {
                val px = sharpened[i]
                val b = (px and 0xFF)
                floatBuf.put(i, (b - 127.5f) / 127.5f)
                val g = (px ushr 8) and 0xFF
                floatBuf.put(planeSize + i, (g - 127.5f) / 127.5f)
                val r = (px ushr 16) and 0xFF
                floatBuf.put(2 * planeSize + i, (r - 127.5f) / 127.5f)
            }
            floatBuf.limit(3 * planeSize)
            floatBuf.position(0)

            val shape = longArrayOf(1L, 3L, TARGET_HEIGHT.toLong(), targetW.toLong())
            OnnxTensor.createTensor(OnnxRuntimeProvider.environment, floatBuf, shape).use { tensor ->
                activeSession.run(mapOf(inputName to tensor)).use { results ->
                    val logitsTensor = results[0] as? OnnxTensor ?: return "" to 0f
                    val tensorShape = logitsTensor.info.shape
                    if (tensorShape.size < 3) return "" to 0f
                    val timeSteps = tensorShape[1].toInt()
                    val vocabSize = tensorShape[2].toInt()
                    val outBuf = logitsTensor.floatBuffer
                    val logits = FloatArray(timeSteps * vocabSize)
                    outBuf.get(logits)
                    return decodeCtcLogits(logits, timeSteps, vocabSize, alphabet)
                }
            }
        } finally {
            inputBufferPool.release(floatBuf)
            if (scaled !== crop) {
                scaled.recycle()
            }
        }
    }

    override suspend fun recognizeBatchWithConf(crops: List<Bitmap>): List<Pair<String, Float>> {
        val activeSession = session ?: return List(crops.size) { "" to 0f }
        if (crops.isEmpty() || alphabet.isEmpty()) return List(crops.size) { "" to 0f }
        if (crops.size == 1) return listOf(recognizeWithConf(crops[0]))

        val results = MutableList(crops.size) { "" to 0f }
        val byBucket = LinkedHashMap<Int, MutableList<Pair<Int, Bitmap>>>()
        for (i in crops.indices) {
            val crop = crops[i]
            if (crop.width <= 0 || crop.height <= 0) continue
            val targetW = computeTargetWidth(crop.width, crop.height)
            val bucketW = widthBucketFor(targetW)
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

    override fun reclaimPooledMemory() {
        pixelsScratch = IntArray(0)
        inputBufferPool.clear()
    }

    override fun forceReleaseNativeBuffers() {
        reclaimPooledMemory()
    }

    override fun close() {
        reclaimPooledMemory()
        try {
            session?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing ocr_48px_ctc session" }
        } finally {
            session = null
        }
    }

    internal companion object {
        const val TARGET_HEIGHT = 48
        const val MIN_WIDTH = 32
        const val MAX_WIDTH = 1536
        const val MAX_BATCH_SIZE = 4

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
