package eu.kanade.translation.engines.vision.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import eu.kanade.translation.engines.runtime.onnx.OnnxRuntimeProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.pools.DirectBufferPool
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * ONNX Runtime recognizer for `muscgab/manga-ocr-charspot` v2 models
 * (`v2-nano`, `v2-small`).
 *
 * Non-autoregressive single-pass character-spotting OCR for Japanese manga text
 * boxes. Handles vertical, horizontal, and multi-line crops natively without
 * repetition hallucinations.
 *
 * ONNX I/O contract (shared across all charspot v2 models):
 * - Input: `img` `[1, 3, H, W]` `float32`, raw `0..255` RGB, `H`/`W` multiples of 16.
 * - Outputs: `boxes [N, 4]`, `scores [N]`, `ids [N]`, `order [N]`.
 */
class MangaOcrCharspotEngine(
    private val variantLabel: String = "v2-small",
) : RoiOcrEngine {

    override val prefersHorizontalText: Boolean = false

    override var executionProviderLabel: String = "uninitialized"
        private set

    private var session: OrtSession? = null
    private var inputName: String = "img"
    private var vocab: List<String> = emptyList()
    private var pixelsScratch = IntArray(0)

    // Max padded grid has budget_cells=256 cells of 16x16 = 65,536 px -> 3 * 65,536 * 4 = 768 KiB.
    private val inputBufferPool = DirectBufferPool(
        3 * BUDGET_CELLS * CELL * CELL * 4,
        maxPoolSize = 2,
    )

    fun initialize(modelFile: File, vocabFile: File, numThreads: Int = DEFAULT_THREADS) {
        vocab = parseVocabJson(vocabFile.readText(Charsets.UTF_8))
        val threads = numThreads.coerceIn(1, max(1, Runtime.getRuntime().availableProcessors()))
        val optimizedFile = File(modelFile.parentFile, "${modelFile.nameWithoutExtension}.ort_opt.onnx")
        val canUseCachedOpt = optimizedFile.exists() &&
            optimizedFile.length() > 0L &&
            optimizedFile.lastModified() >= modelFile.lastModified()

        val created = if (canUseCachedOpt) {
            try {
                OnnxRuntimeProvider.createSessionWithFallback(
                    modelPath = optimizedFile.absolutePath,
                    useAccelerator = false,
                    configure = { opts ->
                        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                        opts.setIntraOpNumThreads(threads)
                        opts.setInterOpNumThreads(1)
                        opts.addConfigEntry("session.force_spinning_stop", "1")
                    },
                    providerSink = { executionProviderLabel = it },
                )
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "charspot($variantLabel) cached opt graph failed; rebuilding" }
                optimizedFile.delete()
                createOptimizedSession(modelFile, optimizedFile, threads)
            }
        } else {
            optimizedFile.delete()
            createOptimizedSession(modelFile, optimizedFile, threads)
        }
        session = created
        inputName = created.inputNames.firstOrNull() ?: "img"
        logcat(LogPriority.INFO) {
            "charspot($variantLabel) init OK: provider=$executionProviderLabel cachedOpt=$canUseCachedOpt " +
                "input=$inputName outputs=${created.outputNames} vocab=${vocab.size} threads=$threads"
        }
    }

    private fun createOptimizedSession(
        modelFile: File,
        optimizedFile: File,
        threads: Int,
    ): OrtSession {
        return try {
            OnnxRuntimeProvider.createSessionWithFallback(
                modelPath = modelFile.absolutePath,
                useAccelerator = false,
                configure = { opts ->
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    opts.setIntraOpNumThreads(threads)
                    opts.setInterOpNumThreads(1)
                    opts.addConfigEntry("session.force_spinning_stop", "1")
                    opts.setOptimizedModelFilePath(optimizedFile.absolutePath)
                },
                providerSink = { executionProviderLabel = it },
            )
        } catch (e: Exception) {
            optimizedFile.delete()
            logcat(LogPriority.WARN, e) { "charspot($variantLabel) ALL_OPT failed, retrying BASIC_OPT" }
            OnnxRuntimeProvider.createSessionWithFallback(
                modelPath = modelFile.absolutePath,
                useAccelerator = false,
                configure = { opts ->
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                    opts.setIntraOpNumThreads(threads)
                    opts.setInterOpNumThreads(1)
                },
                providerSink = { executionProviderLabel = it },
            )
        }
    }

    override suspend fun recognize(crop: Bitmap): String = recognizeWithConf(crop).first

    /**
     * Recognizes a large dense horizontal block (e.g. a multi-line synopsis or
     * narration paragraph with `w > 400 && h > 300`) by splitting it into
     * horizontal bands along `paddleDet` line gaps (when available) or minimum-ink
     * horizontal valleys so each band retains high resolution under `budget_cells=256`.
     * Falls back to a single-pass [recognizeWithConf] for normal crops or if splitting
     * yields no text.
     */
    suspend fun recognizeLargeHorizontalBlock(
        crop: Bitmap,
        paddleDet: PaddleOcrV6DetEngine? = null,
    ): Pair<String, Float> {
        if (!shouldSplitLargeHorizontalBlock(crop.width, crop.height)) {
            return recognizeWithConf(crop)
        }
        val detBands = if (paddleDet != null) {
            runCatching {
                val lines = paddleDet.detectLines(
                    crop,
                    thresh = DbPostProcess.Defaults.THRESH,
                    boxThresh = DbPostProcess.Defaults.BOX_THRESH,
                )
                planHorizontalBandsFromDetLines(lines, crop.width, crop.height)
            }.onFailure { e ->
                logcat(LogPriority.WARN, e) { "charspot($variantLabel) paddleDet split failed; trying ink projection" }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val bands = if (detBands.size >= 2) {
            detBands
        } else {
            val w = crop.width
            val h = crop.height
            val pixels = IntArray(w * h)
            crop.getPixels(pixels, 0, w, 0, 0, w, h)
            planHorizontalBandsByInkProjection(pixels, w, h)
        }

        if (bands.size < 2) {
            return recognizeWithConf(crop)
        }

        val parts = ArrayList<String>(bands.size)
        var confWeightedSum = 0.0
        var totalChars = 0
        for (band in bands) {
            val x1 = band[0].coerceIn(0, crop.width - 1)
            val y1 = band[1].coerceIn(0, crop.height - 1)
            val x2 = band[2].coerceIn(x1 + 1, crop.width)
            val y2 = band[3].coerceIn(y1 + 1, crop.height)
            val subCrop = Bitmap.createBitmap(crop, x1, y1, x2 - x1, y2 - y1)
            val (partText, partConf) = try {
                recognizeWithConf(subCrop)
            } finally {
                subCrop.recycle()
            }
            if (partText.isNotBlank()) {
                parts.add(partText)
                confWeightedSum += partConf.toDouble() * partText.length
                totalChars += partText.length
            }
        }
        if (parts.isEmpty() || totalChars == 0) {
            return recognizeWithConf(crop)
        }
        val avgConf = (confWeightedSum / totalChars).toFloat().coerceIn(0f, 1f)
        logcat(LogPriority.INFO) {
            "charspot($variantLabel) split ${crop.width}x${crop.height} into ${bands.size} horizontal bands " +
                "(source=${if (detBands.size >= 2) "paddleDet" else "inkProjection"}, chars=$totalChars)"
        }
        return parts.joinToString("\n") to avgConf
    }

    override suspend fun recognizeWithConf(crop: Bitmap): Pair<String, Float> {
        val activeSession = session ?: return "" to 0f
        if (crop.width <= 0 || crop.height <= 0 || vocab.isEmpty()) return "" to 0f

        val grid = computePadGrid(crop.height, crop.width, BUDGET_CELLS)
        val rw = max(1, min(grid.outW, (crop.width * grid.scale).roundToInt()))
        val rh = max(1, min(grid.outH, (crop.height * grid.scale).roundToInt()))

        val scaled = if (crop.width == rw && crop.height == rh) {
            crop
        } else {
            Bitmap.createScaledBitmap(crop, rw, rh, true)
        }

        val floatBuf = inputBufferPool.acquire()
        try {
            val scaledSize = rw * rh
            if (pixelsScratch.size < scaledSize) {
                pixelsScratch = IntArray(scaledSize)
            }
            scaled.getPixels(pixelsScratch, 0, rw, 0, 0, rw, rh)
            val inputPixels = if (grid.scale < DOWNSCALE_SHARPEN_THRESHOLD) {
                Ocr48pxCtcEngine.applyMildUnsharpMask(pixelsScratch, rw, rh, amount = DOWNSCALE_SHARPEN_AMOUNT)
            } else {
                pixelsScratch
            }

            writePreprocessedNchw(
                pixels = inputPixels,
                rw = rw,
                rh = rh,
                outW = grid.outW,
                outH = grid.outH,
                dst = floatBuf,
            )

            val shape = longArrayOf(1L, 3L, grid.outH.toLong(), grid.outW.toLong())
            OnnxTensor.createTensor(OnnxRuntimeProvider.environment, floatBuf, shape).use { tensor ->
                activeSession.run(mapOf(inputName to tensor)).use { results ->
                    if (results.size() < 4) return "" to 0f
                    val boxesTensor = results[0] as? OnnxTensor ?: return "" to 0f
                    val scoresTensor = results[1] as? OnnxTensor ?: return "" to 0f
                    val idsTensor = results[2] as? OnnxTensor ?: return "" to 0f
                    val orderTensor = results[3] as? OnnxTensor ?: return "" to 0f

                    val order = readIntArray(orderTensor)
                    if (order.isEmpty()) return "" to 0f
                    val ids = readIntArray(idsTensor)
                    val scores = readFloatArray(scoresTensor)
                    val boxes = readFloatArray(boxesTensor)

                    val (decoded, conf) = decodeOutputs(
                        order = order,
                        ids = ids,
                        boxes = boxes,
                        scores = scores,
                        vocab = vocab,
                    )
                    if (decoded.isEmpty()) return "" to 0f
                    if (isLikelyJapaneseNoiseHallucination(decoded, conf, crop.width, crop.height)) {
                        return "" to 0f
                    }
                    val normalized = normalizeJapaneseMangaText(decoded)
                    return if (normalized.isBlank()) "" to 0f else normalized to conf
                }
            }
        } finally {
            inputBufferPool.release(floatBuf)
            if (scaled !== crop) {
                scaled.recycle()
            }
        }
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
            logcat(LogPriority.ERROR, e) { "Error closing charspot($variantLabel) session" }
        } finally {
            session = null
        }
    }

    internal data class PadGrid(
        val scale: Double,
        val gridH: Int,
        val gridW: Int,
    ) {
        val outH: Int get() = gridH * CELL
        val outW: Int get() = gridW * CELL
    }

    internal companion object {
        const val CELL = 16
        const val BUDGET_CELLS = 256
        const val N_CLS = 6818
        const val REJ_ID = 6830
        const val DEFAULT_THREADS = 4
        const val DOWNSCALE_SHARPEN_THRESHOLD = 0.6
        const val DOWNSCALE_SHARPEN_AMOUNT = 0.35f
        const val MIN_CHAR_SCORE = 0.18f
        const val MIN_BLOCK_CONFIDENCE = 0.22f
        const val MIN_SHORT_BLOCK_CONFIDENCE = 0.30f
        const val MIN_ASCII_ONLY_CONFIDENCE = 0.55f
        const val MIN_MIXED_GARBAGE_CONFIDENCE = 0.65f
        const val SMALL_NOISE_CROP_SHORT_SIDE = 60
        const val SHORT_BLOCK_MAX_CHARS = 4
        const val LARGE_HORIZONTAL_MIN_WIDTH = 400
        const val LARGE_HORIZONTAL_MIN_HEIGHT = 300
        const val LARGE_HORIZONTAL_MIN_ASPECT = 0.85f
        const val BAND_TARGET_SCALE = 0.72
        const val DEFAULT_BAND_TARGET_HEIGHT = 170
        const val INK_CONTRAST_THRESHOLD = 45

        fun shouldSplitLargeHorizontalBlock(width: Int, height: Int): Boolean {
            return width > LARGE_HORIZONTAL_MIN_WIDTH &&
                height > LARGE_HORIZONTAL_MIN_HEIGHT &&
                width.toFloat() >= height.toFloat() * LARGE_HORIZONTAL_MIN_ASPECT
        }

        /**
         * Groups horizontal [TextLine] detections into top-to-bottom horizontal bands
         * `[0, y1, cropWidth, y2]` sized so each band maintains `pad_grid` scale >= [targetScale].
         * Returns empty list when lines are predominantly vertical or fewer than 2 bands are needed.
         */
        fun planHorizontalBandsFromDetLines(
            lines: List<TextLine>,
            cropWidth: Int,
            cropHeight: Int,
            targetScale: Double = BAND_TARGET_SCALE,
        ): List<IntArray> {
            if (cropWidth <= 0 || cropHeight <= 0 || lines.size < 2) return emptyList()
            val validLines = lines.filter { line ->
                val w = line.bbox[2] - line.bbox[0]
                val h = line.bbox[3] - line.bbox[1]
                w >= 8 && h >= 6
            }
            if (validLines.size < 2) return emptyList()
            val horizontalLines = validLines.filter { line ->
                val w = (line.bbox[2] - line.bbox[0]).toFloat()
                val h = (line.bbox[3] - line.bbox[1]).toFloat()
                w > h * 1.2f
            }
            if (horizontalLines.size < 2 || horizontalLines.size * 2 < validLines.size) {
                return emptyList()
            }

            // Sort top-to-bottom and merge segments on the same visual row.
            val sorted = horizontalLines.sortedBy { (it.bbox[1] + it.bbox[3]) / 2 }
            val rows = mutableListOf<IntArray>() // [y1, y2]
            for (line in sorted) {
                val y1 = line.bbox[1].coerceIn(0, cropHeight - 1)
                val y2 = line.bbox[3].coerceIn(y1 + 1, cropHeight)
                val last = rows.lastOrNull()
                if (last != null) {
                    val overlap = min(last[1], y2) - max(last[0], y1)
                    val minH = min(last[1] - last[0], y2 - y1).coerceAtLeast(1)
                    if (overlap > minH * 0.5f) {
                        last[0] = min(last[0], y1)
                        last[1] = max(last[1], y2)
                        continue
                    }
                }
                rows.add(intArrayOf(y1, y2))
            }
            if (rows.size < 2) return emptyList()

            // Group consecutive visual rows into bands while keeping pad_grid scale >= targetScale.
            val rawBands = mutableListOf<IntArray>() // [y1, y2]
            var curY1 = rows[0][0]
            var curY2 = rows[0][1]
            for (i in 1 until rows.size) {
                val nextY1 = rows[i][0]
                val nextY2 = rows[i][1]
                val candidateH = (nextY2 - curY1).coerceAtLeast(1)
                if (computePadGrid(candidateH, cropWidth).scale >= targetScale) {
                    curY2 = max(curY2, nextY2)
                } else {
                    rawBands.add(intArrayOf(curY1, curY2))
                    curY1 = nextY1
                    curY2 = nextY2
                }
            }
            rawBands.add(intArrayOf(curY1, curY2))
            if (rawBands.size < 2) return emptyList()

            // Expand each band slightly into inter-band midpoints for clean glyph margins without overlap.
            val pad = 4
            return rawBands.mapIndexed { idx, band ->
                val prevEnd = if (idx > 0) rawBands[idx - 1][1] else 0
                val nextStart = if (idx + 1 < rawBands.size) rawBands[idx + 1][0] else cropHeight
                val y1 = if (idx == 0) {
                    (band[0] - pad).coerceAtLeast(0)
                } else {
                    max((prevEnd + band[0]) / 2, band[0] - pad).coerceIn(0, band[0])
                }
                val y2 = if (idx + 1 == rawBands.size) {
                    (band[1] + pad).coerceAtMost(cropHeight)
                } else {
                    min((band[1] + nextStart) / 2, band[1] + pad).coerceIn(band[1], cropHeight)
                }
                intArrayOf(0, y1, cropWidth, max(y1 + 1, y2))
            }
        }

        /**
         * Splits a large horizontal crop into horizontal bands by finding lowest-ink
         * rows near each target cut position. Works for both dark-on-light and light-on-dark
         * backgrounds by measuring luminance contrast against the border median.
         */
        fun planHorizontalBandsByInkProjection(
            pixels: IntArray,
            width: Int,
            height: Int,
            targetBandHeight: Int = DEFAULT_BAND_TARGET_HEIGHT,
        ): List<IntArray> {
            if (width <= 0 || height <= 0 || pixels.size < width * height) return emptyList()
            val numBands = ((height + targetBandHeight / 2) / targetBandHeight).coerceIn(2, 6)
            if (numBands < 2) return emptyList()

            val (medR, medG, medB) = computeBorderMedianRgb(pixels, width, height)
            val bgLum = (299 * medR + 587 * medG + 114 * medB) / 1000
            val rowInk = IntArray(height)
            for (y in 0 until height) {
                val rowOff = y * width
                var count = 0
                for (x in 0 until width) {
                    val px = pixels[rowOff + x]
                    val r = (px ushr 16) and 0xFF
                    val g = (px ushr 8) and 0xFF
                    val b = px and 0xFF
                    val lum = (299 * r + 587 * g + 114 * b) / 1000
                    if (abs(lum - bgLum) > INK_CONTRAST_THRESHOLD) {
                        count++
                    }
                }
                rowInk[y] = count
            }

            val cuts = ArrayList<Int>(numBands + 1)
            cuts.add(0)
            val searchRadius = (height / (numBands * 3)).coerceAtLeast(16)
            for (i in 1 until numBands) {
                val idealY = (height * i) / numBands
                val minY = max(cuts.last() + 20, idealY - searchRadius)
                val maxY = min(height - 20, idealY + searchRadius)
                if (minY > maxY) continue
                var bestY = idealY.coerceIn(minY, maxY)
                var bestInk = Int.MAX_VALUE
                var bestDist = Int.MAX_VALUE
                for (y in minY..maxY) {
                    val ink = rowInk[y]
                    val dist = abs(y - idealY)
                    if (ink < bestInk || (ink == bestInk && dist < bestDist)) {
                        bestInk = ink
                        bestDist = dist
                        bestY = y
                    }
                }
                cuts.add(bestY)
            }
            cuts.add(height)

            val bands = ArrayList<IntArray>(cuts.size - 1)
            for (i in 0 until cuts.size - 1) {
                val y1 = cuts[i]
                val y2 = cuts[i + 1]
                if (y2 - y1 >= 20) {
                    bands.add(intArrayOf(0, y1, width, y2))
                }
            }
            return if (bands.size >= 2) bands else emptyList()
        }

        val MARK_IDS: Set<Int> = setOf(420, 6816)

        private val COMBOS: List<String> = buildList {
            val marks = listOf("!", "?")
            for (a in marks) {
                for (b in marks) {
                    add(a + b)
                }
            }
            for (a in marks) {
                for (b in marks) {
                    for (c in marks) {
                        add(a + b + c)
                    }
                }
            }
        }

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Parses `vocab.json` matching `core.load_vocab(path, n_cls=6818)`:
         * `chars + [""] * (n_cls - len(chars)) + COMBOS`.
         */
        fun parseVocabJson(jsonText: String, nCls: Int = N_CLS): List<String> {
            val root = json.parseToJsonElement(jsonText).jsonObject
            val charsArray = root["characters"]?.jsonArray
                ?: throw IllegalArgumentException("charspot vocab.json missing 'characters' array")
            val chars = charsArray.map { it.jsonPrimitive.content }
            val out = ArrayList<String>(max(nCls, chars.size) + COMBOS.size)
            out.addAll(chars)
            while (out.size < nCls) {
                out.add("")
            }
            out.addAll(COMBOS)
            return out
        }

        /**
         * Mirrors `core.pad_grid(height, width, budget=256)`.
         */
        fun computePadGrid(height: Int, width: Int, budget: Int = BUDGET_CELLS): PadGrid {
            var lo = 1e-4
            var hi = 1000.0
            repeat(60) {
                val mid = (lo + hi) / 2.0
                val gh = ceil(height * mid / 14.0).toLong()
                val gw = ceil(width * mid / 14.0).toLong()
                if (gh * gw <= budget.toLong()) {
                    lo = mid
                } else {
                    hi = mid
                }
            }
            val gridH = ceil(height * lo / 14.0).toInt().coerceAtLeast(1)
            val gridW = ceil(width * lo / 14.0).toInt().coerceAtLeast(1)
            return PadGrid(
                scale = lo * CELL / 14.0,
                gridH = gridH,
                gridW = gridW,
            )
        }

        /**
         * Computes per-channel median of the 4 image borders (matching
         * `np.median(np.concatenate([img[0], img[-1], img[:, 0], img[:, -1]]), axis=0).astype(np.uint8)`).
         */
        fun computeBorderMedianRgb(pixels: IntArray, rw: Int, rh: Int): Triple<Int, Int, Int> {
            if (rw <= 0 || rh <= 0) return Triple(255, 255, 255)
            val histR = IntArray(256)
            val histG = IntArray(256)
            val histB = IntArray(256)
            var count = 0

            fun addPixel(px: Int) {
                histR[(px ushr 16) and 0xFF]++
                histG[(px ushr 8) and 0xFF]++
                histB[px and 0xFF]++
                count++
            }

            // Top row & bottom row
            val bottomOffset = (rh - 1) * rw
            for (x in 0 until rw) {
                addPixel(pixels[x])
                addPixel(pixels[bottomOffset + x])
            }
            // Left column & right column
            for (y in 0 until rh) {
                val rowOffset = y * rw
                addPixel(pixels[rowOffset])
                addPixel(pixels[rowOffset + rw - 1])
            }

            return Triple(
                medianFromHistogram(histR, count),
                medianFromHistogram(histG, count),
                medianFromHistogram(histB, count),
            )
        }

        private fun medianFromHistogram(hist: IntArray, count: Int): Int {
            if (count <= 0) return 255
            val mid1 = (count - 1) / 2
            val mid2 = count / 2
            var acc = 0
            var v1 = -1
            var v2 = -1
            for (v in 0..255) {
                acc += hist[v]
                if (v1 < 0 && acc > mid1) v1 = v
                if (v2 < 0 && acc > mid2) {
                    v2 = v
                    break
                }
            }
            return (v1 + v2) / 2
        }

        /**
         * Writes raw `0..255` RGB NCHW `[1, 3, outH, outW]` float32 tensor into [dst],
         * padding right/bottom beyond `(rw, rh)` with the border median RGB.
         */
        fun writePreprocessedNchw(
            pixels: IntArray,
            rw: Int,
            rh: Int,
            outW: Int,
            outH: Int,
            dst: FloatBuffer,
        ) {
            val (medR, medG, medB) = computeBorderMedianRgb(pixels, rw, rh)
            val padR = medR.toFloat()
            val padG = medG.toFloat()
            val padB = medB.toFloat()
            val planeSize = outH * outW

            dst.clear()
            for (y in 0 until outH) {
                val dstRow = y * outW
                if (y < rh) {
                    val srcRow = y * rw
                    for (x in 0 until rw) {
                        val px = pixels[srcRow + x]
                        val idx = dstRow + x
                        dst.put(idx, ((px ushr 16) and 0xFF).toFloat())
                        dst.put(planeSize + idx, ((px ushr 8) and 0xFF).toFloat())
                        dst.put(2 * planeSize + idx, (px and 0xFF).toFloat())
                    }
                    for (x in rw until outW) {
                        val idx = dstRow + x
                        dst.put(idx, padR)
                        dst.put(planeSize + idx, padG)
                        dst.put(2 * planeSize + idx, padB)
                    }
                } else {
                    for (x in 0 until outW) {
                        val idx = dstRow + x
                        dst.put(idx, padR)
                        dst.put(planeSize + idx, padG)
                        dst.put(2 * planeSize + idx, padB)
                    }
                }
            }
            dst.limit(3 * planeSize)
            dst.position(0)
        }

        /**
         * Decodes ONNX outputs `(order, ids, boxes, scores)` matching `core.result`.
         * Separate voicing marks (`゛`/`゜`, `mark_ids=[420, 6816]`) that directly follow
         * a character with an identical bounding box are appended to that character
         * without distorting character confidence averaging.
         */
        fun decodeOutputs(
            order: IntArray,
            ids: IntArray,
            boxes: FloatArray,
            scores: FloatArray,
            vocab: List<String>,
            rejId: Int = REJ_ID,
            markIds: Set<Int> = MARK_IDS,
            minCharScore: Float = MIN_CHAR_SCORE,
            minBlockConfidence: Float = MIN_BLOCK_CONFIDENCE,
            minShortBlockConfidence: Float = MIN_SHORT_BLOCK_CONFIDENCE,
        ): Pair<String, Float> {
            if (order.isEmpty() || vocab.isEmpty()) return "" to 0f
            val sb = StringBuilder(order.size)
            var prev = -1
            var scoreSum = 0.0
            var charCount = 0

            for (k in order) {
                if (k !in ids.indices) continue
                val cid = ids[k]
                if (cid == rejId) continue
                val token = vocab.getOrNull(cid) ?: continue
                if (cid in markIds && prev >= 0 && boxesEqual(boxes, k, prev)) {
                    sb.append(token)
                    continue
                }
                val score = scores.getOrNull(k) ?: 1f
                if (score < minCharScore) continue
                prev = k
                sb.append(token)
                scoreSum += score.toDouble()
                charCount++
            }
            if (charCount == 0) return "" to 0f
            val avgConf = (scoreSum / charCount).toFloat().coerceIn(0f, 1f)
            val threshold = if (charCount <= SHORT_BLOCK_MAX_CHARS) minShortBlockConfidence else minBlockConfidence
            if (avgConf < threshold) return "" to 0f
            return sb.toString() to avgConf
        }

        private val NON_DAKUTEN_KANA: Set<Char> = setOf(
            'あ', 'い', 'え', 'お', 'ぁ', 'ぃ', 'ぅ', 'ぇ', 'ぉ',
            'ア', 'イ', 'エ', 'オ', 'ァ', 'ィ', 'ェ', 'ォ',
            'ん', 'ン', 'っ', 'ッ', 'ー',
        )

        /**
         * Normalizes manga-specific Japanese punctuation/voicing marks that break
         * downstream NMT engines (especially on-device ML Kit repetition loops):
         *  - converts `う゛`/`ウ゛` to standard `ゔ`/`ヴ`,
         *  - strips standalone/combining dakuten (`゛`/`゙`) attached to kana that
         *    cannot take standard dakuten (e.g. `あ゛っ`, `イ゛クッ`, `え゛〜っ`),
         *  - collapses excessive consecutive heart (`♡`) or ellipsis (`…`) runs.
         */
        fun normalizeJapaneseMangaText(text: String): String {
            if (text.isEmpty()) return text
            val sb = StringBuilder(text.length)
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                val next = if (i + 1 < text.length) text[i + 1] else '\u0000'
                val nextIsDakuten = next == '\u309B' || next == '\u3099'
                if (nextIsDakuten) {
                    when {
                        ch == 'う' -> {
                            sb.append('ゔ')
                            i += 2
                            continue
                        }
                        ch == 'ウ' -> {
                            sb.append('ヴ')
                            i += 2
                            continue
                        }
                        ch in NON_DAKUTEN_KANA -> {
                            sb.append(ch)
                            i += 2
                            continue
                        }
                    }
                }
                sb.append(ch)
                i++
            }
            return sb.toString()
                .replace(Regex("♡{2,}"), "♡")
                .replace(Regex("…{2,}"), "…")
                .trim()
        }

        /**
         * Filters out background-object gibberish hallucinated on small non-text crops
         * (e.g. laptop keyboards, shop shelves, tiny spines: `EAEORPE`, `RRRnYnAAe6a`,
         * `DIMNIMNI`, `p婚u7y`, `KnAnッRaaA`) while preserving legitimate short manga
         * acronyms (`DQ`, `MH`, `OK`, `TV`, `100`) and valid Japanese dialogue.
         */
        fun isLikelyJapaneseNoiseHallucination(
            text: String,
            confidence: Float,
            cropWidth: Int,
            cropHeight: Int,
        ): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return true
            var jpCount = 0
            var asciiUpper = 0
            var asciiLower = 0
            var asciiDigit = 0
            for (ch in trimmed) {
                when {
                    ch in '\u3040'..'\u30FF' || ch in '\u4E00'..'\u9FFF' -> jpCount++
                    ch in 'A'..'Z' -> asciiUpper++
                    ch in 'a'..'z' -> asciiLower++
                    ch in '0'..'9' -> asciiDigit++
                }
            }
            val asciiLetters = asciiUpper + asciiLower
            val asciiAlnum = asciiLetters + asciiDigit
            val shortSide = min(cropWidth, cropHeight)

            if (jpCount == 0 && asciiAlnum >= 4) {
                val mixedCaseChaotic = asciiUpper >= 2 && asciiLower >= 2
                val letterDigitMix = asciiLetters >= 2 && asciiDigit >= 1 && asciiAlnum >= 5
                if (mixedCaseChaotic || letterDigitMix) {
                    return true
                }
                if (shortSide < SMALL_NOISE_CROP_SHORT_SIDE && confidence < MIN_ASCII_ONLY_CONFIDENCE) {
                    return true
                }
                // All-caps consonant-heavy / gibberish strings on small crops (e.g. EAEORPE, DIMNIMNI)
                if (shortSide < SMALL_NOISE_CROP_SHORT_SIDE && asciiLetters >= 5 && confidence < 0.85f) {
                    val vowels = trimmed.count { it.lowercaseChar() in "aeiou" }
                    val vowelRatio = vowels.toFloat() / asciiLetters.toFloat()
                    val hasRepeats = Regex("([A-Za-z])\\1\\1").containsMatchIn(trimmed)
                    if (hasRepeats || vowelRatio < 0.25f || vowelRatio > 0.55f || !trimmed.contains(' ')) {
                        return true
                    }
                }
            }

            // Mixed 1-2 JP chars + 3+ chaotic ASCII chars on tiny background crops (e.g. p婚u7y, KnAnッRaaA)
            if (jpCount in 1..2 && asciiAlnum >= 3 && shortSide < SMALL_NOISE_CROP_SHORT_SIDE) {
                val chaoticMix = (asciiUpper >= 1 && asciiLower >= 1) || (asciiLetters >= 2 && asciiDigit >= 1)
                if (chaoticMix && confidence < MIN_MIXED_GARBAGE_CONFIDENCE) {
                    return true
                }
            }

            return false
        }

        private fun boxesEqual(boxes: FloatArray, idxA: Int, idxB: Int): Boolean {
            val baseA = idxA * 4
            val baseB = idxB * 4
            if (baseA + 3 >= boxes.size || baseB + 3 >= boxes.size) return false
            return boxes[baseA] == boxes[baseB] &&
                boxes[baseA + 1] == boxes[baseB + 1] &&
                boxes[baseA + 2] == boxes[baseB + 2] &&
                boxes[baseA + 3] == boxes[baseB + 3]
        }

        private fun readFloatArray(tensor: OnnxTensor): FloatArray {
            val buf = tensor.floatBuffer ?: return FloatArray(0)
            val remaining = buf.remaining()
            if (remaining <= 0) return FloatArray(0)
            val out = FloatArray(remaining)
            buf.get(out)
            return out
        }

        private fun readIntArray(tensor: OnnxTensor): IntArray {
            val longBuf = tensor.longBuffer
            if (longBuf != null) {
                val remaining = longBuf.remaining()
                if (remaining <= 0) return IntArray(0)
                val out = IntArray(remaining)
                for (i in 0 until remaining) {
                    out[i] = longBuf.get().toInt()
                }
                return out
            }
            val intBuf = tensor.intBuffer
            if (intBuf != null) {
                val remaining = intBuf.remaining()
                if (remaining <= 0) return IntArray(0)
                val out = IntArray(remaining)
                intBuf.get(out)
                return out
            }
            return IntArray(0)
        }
    }
}
