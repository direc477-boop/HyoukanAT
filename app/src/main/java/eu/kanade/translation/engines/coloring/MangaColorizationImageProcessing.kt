package eu.kanade.translation.engines.coloring

import android.graphics.Bitmap
import androidx.annotation.Keep
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Keep
internal object MangaColorizationImageProcessing {

    /** MCV2 NCHW input channel count (grayscale + 4 conditioning planes). */
    private const val MCV2_CHANNELS = 5
    private const val RGB_CHANNELS = 3

    /** Aspect-preserving scale of [source] to the letterbox content rect, as row-major ARGB. */
    fun scaledContentArgb(source: Bitmap, content: MangaColorizationLetterbox): IntArray {
        val pixels = IntArray(content.width * content.height)
        val scaled = Bitmap.createScaledBitmap(source, content.width, content.height, true)
        try {
            scaled.getPixels(pixels, 0, content.width, 0, 0, content.width, content.height)
        } finally {
            if (scaled !== source) scaled.recycle()
        }
        return pixels
    }

    /** Packs scaled-content ARGB into the 5-ch NCHW plane: ch0 luma over paper-white pad, ch1-4 zero. */
    fun grayNchwFromArgb(
        pixels: IntArray,
        content: MangaColorizationLetterbox,
        targetWidth: Int,
        targetHeight: Int,
    ): FloatArray {
        val gray = FloatArray(targetWidth * targetHeight) { 1f }
        for (y in 0 until content.height) {
            val outputRow = (y + content.top) * targetWidth + content.left
            val inputRow = y * content.width
            for (x in 0 until content.width) {
                val argb = pixels[inputRow + x]
                val red = (argb shr 16) and 0xFF
                val green = (argb shr 8) and 0xFF
                val blue = argb and 0xFF
                gray[outputRow + x] = (0.299f * red + 0.587f * green + 0.114f * blue) / 255f
            }
        }
        val planeSize = targetWidth * targetHeight
        return FloatArray(MCV2_CHANNELS * planeSize).also {
            System.arraycopy(gray, 0, it, 0, planeSize)
        }
    }

    /** Aspect scale of [source] to the ONNX work dimensions, as row-major ARGB (no letterbox). */
    fun scaledArgb(source: Bitmap, width: Int, height: Int): IntArray {
        val pixels = IntArray(width * height)
        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        try {
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
        } finally {
            if (scaled !== source) scaled.recycle()
        }
        return pixels
    }

    /** Rec.601 luma of row-major ARGB in [0,1]. */
    fun lumaFromArgb(pixels: IntArray): FloatArray {
        val plane = FloatArray(pixels.size)
        for (i in pixels.indices) {
            val argb = pixels[i]
            val red = (argb shr 16) and 0xFF
            val green = (argb shr 8) and 0xFF
            val blue = argb and 0xFF
            plane[i] = (0.299f * red + 0.587f * green + 0.114f * blue) / 255f
        }
        return plane
    }

    /** Crops the MCV2 interleaved RGB [0,1] output back to the letterbox content. */
    fun cropRgb01Letterbox(
        output: FloatArray,
        content: MangaColorizationLetterbox,
        targetWidth: Int,
        targetHeight: Int,
    ): FloatArray {
        val cropped = FloatArray(content.width * content.height * RGB_CHANNELS)
        for (y in 0 until content.height) {
            for (x in 0 until content.width) {
                val sourcePixel = (y + content.top) * targetWidth + x + content.left
                val sourceOffset = sourcePixel * RGB_CHANNELS
                val destinationOffset = (y * content.width + x) * RGB_CHANNELS
                cropped[destinationOffset] = output[sourceOffset].coerceIn(0f, 1f)
                cropped[destinationOffset + 1] = output[sourceOffset + 1].coerceIn(0f, 1f)
                cropped[destinationOffset + 2] = output[sourceOffset + 2].coerceIn(0f, 1f)
            }
        }
        return cropped
    }

    fun planarRgb01ToBitmap(rgb: FloatArray, width: Int, height: Int): Bitmap {
        val pixelCount = width * height
        require(rgb.size == pixelCount * 3) { "RGB buffer size does not match dimensions" }
        val pixels = IntArray(pixelCount)
        for (pixel in pixels.indices) {
            val r = (rgb[pixel].coerceIn(0f, 1f) * 255f).roundToInt()
            val g = (rgb[pixelCount + pixel].coerceIn(0f, 1f) * 255f).roundToInt()
            val b = (rgb[2 * pixelCount + pixel].coerceIn(0f, 1f) * 255f).roundToInt()
            pixels[pixel] = argb(r, g, b)
        }
        return bitmapFromPixels(pixels, width, height)
    }

    fun interleavedRgb01ToBitmap(rgb: FloatArray, width: Int, height: Int): Bitmap {
        require(rgb.size == width * height * 3) { "RGB buffer size does not match dimensions" }
        val pixels = IntArray(width * height)
        for (pixel in pixels.indices) {
            val offset = pixel * 3
            val r = (rgb[offset].coerceIn(0f, 1f) * 255f).roundToInt()
            val g = (rgb[offset + 1].coerceIn(0f, 1f) * 255f).roundToInt()
            val b = (rgb[offset + 2].coerceIn(0f, 1f) * 255f).roundToInt()
            pixels[pixel] = argb(r, g, b)
        }
        return bitmapFromPixels(pixels, width, height)
    }

    /** Ink-aware combine on API 33+ (AGSL at up to 8 MP native sharpness) or the CPU twin (1.5 MP cap) otherwise. */
    fun combineColoredWithSource(
        source: Bitmap,
        coloredWork: Bitmap,
        postParams: ColorizationPostParams = ColorizationPostParams(),
    ): Bitmap {
        if (AgslChromaCombiner.supported) {
            try {
                val (agslWidth, agslHeight) = agslMergeDimensions(source.width, source.height)
                return scaleBackToSource(
                    AgslChromaCombiner.combine(source, coloredWork, agslWidth, agslHeight, postParams),
                    source,
                )
            } catch (failure: Throwable) {
                if (failure.isFatal()) throw failure
                logcat(LogPriority.WARN, failure) { "AGSL chroma combine failed; using CPU ink-aware merge" }
            }
        }
        val (cpuWidth, cpuHeight) = mergeDimensions(source.width, source.height)
        return scaleBackToSource(mergeWithInkAwareCpu(source, coloredWork, cpuWidth, cpuHeight, postParams), source)
    }

    /** Suppresses color bleed on bright interiors inside known text/speech-bubble rectangles. */
    fun suppressBubbleChroma(source: Bitmap, colored: Bitmap, bubbleRects: List<android.graphics.RectF>): Bitmap {
        if (bubbleRects.isEmpty()) return colored
        if (source.width != colored.width || source.height != colored.height) return colored
        val target = if (colored.isMutable) colored else colored.copy(Bitmap.Config.ARGB_8888, true) ?: return colored
        val w = target.width
        val h = target.height
        val srcRow = IntArray(w)
        val colRow = IntArray(w)
        for (rect in bubbleRects) {
            val left = rect.left.toInt().coerceIn(0, w - 1)
            val top = rect.top.toInt().coerceIn(0, h - 1)
            val right = rect.right.toInt().coerceIn(left + 1, w)
            val bottom = rect.bottom.toInt().coerceIn(top + 1, h)
            val rw = right - left
            for (y in top until bottom) {
                source.getPixels(srcRow, 0, rw, left, y, rw, 1)
                target.getPixels(colRow, 0, rw, left, y, rw, 1)
                var modified = false
                for (x in 0 until rw) {
                    val s = srcRow[x]
                    val sr = (s shr 16) and 0xFF
                    val sg = (s shr 8) and 0xFF
                    val sb = s and 0xFF
                    val luma = (19595 * sr + 38470 * sg + 7471 * sb + 32768) shr 16
                    if (luma >= 200) {
                        colRow[x] = s
                        modified = true
                    }
                }
                if (modified) target.setPixels(colRow, 0, rw, left, y, rw, 1)
            }
        }
        return target
    }

    /**
     * Colorizes a tall webtoon strip in overlapping vertical tiles so full-page
     * letterboxing never crushes the horizontal width below usable resolution.
     */
    fun colorizeTallStripTiled(
        source: Bitmap,
        colorizeTile: (Bitmap) -> Bitmap,
    ): Bitmap {
        val w = source.width
        val h = source.height
        val tileHeight = (w * 3 / 2).coerceIn(minOf(512, h), h)
        val overlap = (tileHeight / 6).coerceIn(48, 160).coerceAtMost(tileHeight / 2)
        val step = (tileHeight - overlap).coerceAtLeast(1)

        val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val prevOverlapPixels = IntArray(w * overlap)
        val curRowPixels = IntArray(w)
        var prevBottom = 0
        var top = 0
        var firstTile = true

        while (true) {
            val actualTop = if (top + tileHeight >= h) (h - tileHeight).coerceAtLeast(0) else top
            val actualHeight = minOf(tileHeight, h - actualTop)
            val crop = Bitmap.createBitmap(source, 0, actualTop, w, actualHeight)
            val coloredCrop = try {
                colorizeTile(crop)
            } finally {
                if (crop !== source && !crop.isRecycled) crop.recycle()
            }
            try {
                if (firstTile) {
                    val pixels = IntArray(w * actualHeight)
                    coloredCrop.getPixels(pixels, 0, w, 0, 0, w, actualHeight)
                    output.setPixels(pixels, 0, w, 0, actualTop, w, actualHeight)
                    firstTile = false
                } else {
                    val blendRows = (prevBottom - actualTop).coerceIn(0, actualHeight)
                    if (blendRows > 0) {
                        output.getPixels(prevOverlapPixels, 0, w, 0, actualTop, w, blendRows)
                        for (ry in 0 until blendRows) {
                            val linearT = (ry + 1).toFloat() / (blendRows + 1).toFloat()
                            val alpha = (0.5 * (1.0 - cos(PI * linearT))).toFloat().coerceIn(0f, 1f)
                            val inv = 1f - alpha
                            coloredCrop.getPixels(curRowPixels, 0, w, 0, ry, w, 1)
                            val prevOffset = ry * w
                            for (x in 0 until w) {
                                val p0 = prevOverlapPixels[prevOffset + x]
                                val p1 = curRowPixels[x]
                                val r = (((p0 shr 16) and 0xFF) * inv + ((p1 shr 16) and 0xFF) * alpha).toInt().coerceIn(0, 255)
                                val g = (((p0 shr 8) and 0xFF) * inv + ((p1 shr 8) and 0xFF) * alpha).toInt().coerceIn(0, 255)
                                val b = ((p0 and 0xFF) * inv + (p1 and 0xFF) * alpha).toInt().coerceIn(0, 255)
                                curRowPixels[x] = argb(r, g, b)
                            }
                            output.setPixels(curRowPixels, 0, w, 0, actualTop + ry, w, 1)
                        }
                    }
                    val remainingRows = actualHeight - blendRows
                    if (remainingRows > 0) {
                        val tailPixels = IntArray(w * remainingRows)
                        coloredCrop.getPixels(tailPixels, 0, w, 0, blendRows, w, remainingRows)
                        output.setPixels(tailPixels, 0, w, 0, actualTop + blendRows, w, remainingRows)
                    }
                }
                prevBottom = actualTop + actualHeight
            } finally {
                if (coloredCrop !== source && !coloredCrop.isRecycled) coloredCrop.recycle()
            }
            if (actualTop + actualHeight >= h) break
            top += step
        }
        return output
    }

    /** True when a landscape/double-page spread is wide enough to benefit from horizontal tiling (`width > 1.3 * height`). */
    fun shouldTileWideSpread(width: Int, height: Int, minDimension: Int = 192): Boolean =
        height >= minDimension && width.toLong() * 10L > height.toLong() * 13L

    /** Pure JVM-testable horizontal tile layout `(tileWidth, List<(actualLeft, actualWidth)>)`. */
    internal fun computeWideSpreadTiles(width: Int, height: Int): Pair<Int, List<Pair<Int, Int>>> {
        val tileWidth = maxOf((height * 4) / 5, (width * 56) / 100).coerceIn(minOf(512, width), width)
        if (tileWidth >= width) return tileWidth to listOf(0 to width)
        val overlap = (tileWidth / 6).coerceIn(48, 240).coerceAtMost(tileWidth / 2)
        val step = (tileWidth - overlap).coerceAtLeast(1)
        val tiles = ArrayList<Pair<Int, Int>>()
        var left = 0
        while (true) {
            val actualLeft = if (left + tileWidth >= width) (width - tileWidth).coerceAtLeast(0) else left
            val actualWidth = minOf(tileWidth, width - actualLeft)
            tiles.add(actualLeft to actualWidth)
            if (actualLeft + actualWidth >= width) break
            left += step
        }
        return tileWidth to tiles
    }

    /**
     * Colorizes a wide double-page spread (`width > height * 1.3`, e.g. `3000x1500`) in overlapping
     * horizontal panels with smooth cosine blending so portrait `512x768` letterboxing never crushes
     * vertical detail down to `512x256`.
     */
    fun colorizeWideSpreadTiled(
        source: Bitmap,
        colorizeTile: (Bitmap) -> Bitmap,
    ): Bitmap {
        val w = source.width
        val h = source.height
        val (tileWidth, tiles) = computeWideSpreadTiles(w, h)
        if (tiles.size <= 1) return colorizeTile(source)

        val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        // The final right-aligned tile snaps to (w - tileWidth), so its overlap with prevRight
        // can be up to tileWidth pixels (wider than nominal `overlap`).
        val prevRowPixels = IntArray(tileWidth)
        val curTileRow = IntArray(tileWidth)
        var prevRight = 0
        var firstTile = true

        for ((actualLeft, actualWidth) in tiles) {
            val crop = Bitmap.createBitmap(source, actualLeft, 0, actualWidth, h)
            val coloredCrop = try {
                colorizeTile(crop)
            } finally {
                if (crop !== source && !crop.isRecycled) crop.recycle()
            }
            try {
                if (firstTile) {
                    val pixels = IntArray(actualWidth * h)
                    coloredCrop.getPixels(pixels, 0, actualWidth, 0, 0, actualWidth, h)
                    output.setPixels(pixels, 0, actualWidth, actualLeft, 0, actualWidth, h)
                    firstTile = false
                } else {
                    val blendCols = (prevRight - actualLeft).coerceIn(0, actualWidth)
                    val alphas = FloatArray(blendCols) { cx ->
                        val t = (cx + 1).toFloat() / (blendCols + 1).toFloat()
                        (0.5 * (1.0 - cos(PI * t))).toFloat().coerceIn(0f, 1f)
                    }
                    for (y in 0 until h) {
                        coloredCrop.getPixels(curTileRow, 0, actualWidth, 0, y, actualWidth, 1)
                        if (blendCols > 0) {
                            output.getPixels(prevRowPixels, 0, blendCols, actualLeft, y, blendCols, 1)
                            for (cx in 0 until blendCols) {
                                val alpha = alphas[cx]
                                val inv = 1f - alpha
                                val p0 = prevRowPixels[cx]
                                val p1 = curTileRow[cx]
                                val r = (((p0 shr 16) and 0xFF) * inv + ((p1 shr 16) and 0xFF) * alpha).toInt().coerceIn(0, 255)
                                val g = (((p0 shr 8) and 0xFF) * inv + ((p1 shr 8) and 0xFF) * alpha).toInt().coerceIn(0, 255)
                                val b = ((p0 and 0xFF) * inv + (p1 and 0xFF) * alpha).toInt().coerceIn(0, 255)
                                curTileRow[cx] = argb(r, g, b)
                            }
                        }
                        output.setPixels(curTileRow, 0, actualWidth, actualLeft, y, actualWidth, 1)
                    }
                }
                prevRight = actualLeft + actualWidth
            } finally {
                if (coloredCrop !== source && !coloredCrop.isRecycled) coloredCrop.recycle()
            }
        }
        return output
    }

    /** Capped CPU merge dimensions preserving aspect ([MAX_MERGE_PIXELS] = 1.5 MP). */
    fun mergeDimensions(sourceWidth: Int, sourceHeight: Int, maxPixels: Long = MAX_MERGE_PIXELS): Pair<Int, Int> {
        require(sourceWidth > 0 && sourceHeight > 0) { "Source dimensions must be positive" }
        require(maxPixels > 0L) { "maxPixels must be positive" }
        val pixels = sourceWidth.toLong() * sourceHeight
        if (pixels <= maxPixels) return sourceWidth to sourceHeight
        val shrink = sqrt(maxPixels.toDouble() / pixels)
        val width = (sourceWidth * shrink).roundToInt().coerceAtLeast(1)
        val height = (sourceHeight * shrink).roundToInt().coerceAtLeast(1)
        return width to height
    }

    /** GPU AGSL merge dimensions preserving native line-art sharpness up to [MAX_AGSL_MERGE_PIXELS] (8 MP). */
    fun agslMergeDimensions(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> =
        mergeDimensions(sourceWidth, sourceHeight, MAX_AGSL_MERGE_PIXELS)

    private fun scaleBackToSource(merged: Bitmap, source: Bitmap): Bitmap {
        if (merged.width == source.width && merged.height == source.height) return merged
        return Bitmap.createScaledBitmap(merged, source.width, source.height, true).also {
            if (it !== merged) merged.recycle()
        }
    }

    private fun mergeWithInkAwareCpu(
        source: Bitmap,
        coloredWork: Bitmap,
        mergeWidth: Int,
        mergeHeight: Int,
        postParams: ColorizationPostParams = ColorizationPostParams(),
    ): Bitmap {
        val origBitmap: Bitmap
        if (source.width == mergeWidth && source.height == mergeHeight) {
            origBitmap = source
        } else {
            origBitmap = Bitmap.createScaledBitmap(source, mergeWidth, mergeHeight, true)
        }
        val colored = Bitmap.createScaledBitmap(coloredWork, mergeWidth, mergeHeight, true)
        try {
            val origRgb = bitmapToRgb01(origBitmap)
            val coloredRgb = bitmapToRgb01(colored)
            val merged = CpuChromaCombiner.merge(origRgb, coloredRgb, postParams.shadingStrength, postParams, mergeWidth, mergeHeight)
            return interleavedRgb01ToBitmap(merged, mergeWidth, mergeHeight)
        } finally {
            if (colored !== coloredWork) colored.recycle()
            if (origBitmap !== source) origBitmap.recycle()
        }
    }

    private fun bitmapToRgb01(bitmap: Bitmap): FloatArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val rgb = FloatArray(pixels.size * 3)
        for (i in pixels.indices) {
            val argb = pixels[i]
            rgb[i * 3] = ((argb shr 16) and 0xFF) / 255f
            rgb[i * 3 + 1] = ((argb shr 8) and 0xFF) / 255f
            rgb[i * 3 + 2] = (argb and 0xFF) / 255f
        }
        return rgb
    }

    private fun bitmapFromPixels(pixels: IntArray, width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            it.setPixels(pixels, 0, width, 0, 0, width, height)
        }

    private fun argb(red: Int, green: Int, blue: Int): Int =
        (0xFF shl 24) or (red shl 16) or (green shl 8) or blue

    private const val MAX_MERGE_PIXELS = 1_500_000L
    internal const val MAX_AGSL_MERGE_PIXELS = 8_000_000L
}

/** Post-processing controls applied during AGSL/CPU Lab chroma combine. */
@Keep
internal data class ColorizationPostParams(
    val saturation: Float = 1.0f,
    val warmth: Float = 0.0f,
    val shadingStrength: Float = INK_SHADING_STRENGTH,
    val protectPaperMargins: Boolean = true,
)

/** Ink-aware combine shading strength: preserves 100% sharp black ink (gray <= 0.12) while adopting
 *  upstream MCV2 generator lightness across screentones, midtones, and bright regions. */
internal const val INK_SHADING_STRENGTH = 0.78f

/** Errors that must never be swallowed by rendering fallbacks. */
internal fun Throwable.isFatal(): Boolean = this is VirtualMachineError || this is ThreadDeath
