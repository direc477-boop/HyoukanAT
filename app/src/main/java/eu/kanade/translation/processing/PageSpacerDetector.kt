package eu.kanade.translation.processing

import android.graphics.Bitmap
import eu.kanade.translation.model.PageTranslationView
import eu.kanade.translation.model.StageStatus
import eu.kanade.translation.model.isTextlessTerminal
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Fast-path detector for thin uniform webtoon/chapter separator strips (e.g. `1125x100`
 * solid white/black dividers). Short-circuiting these avoids running RT-DETR, bubble/panel
 * detectors, OCR, NPU colorization, and 4x super-resolution on empty spacers.
 */
internal object PageSpacerDetector {

    private const val MIN_SPACER_WIDTH = 320
    private const val MAX_SPACER_HEIGHT = 140
    private const val MIN_ASPECT_RATIO = 6
    private const val TARGET_SAMPLE_COLS = 64
    private const val TARGET_SAMPLE_ROWS = 16
    private const val MIN_OPAQUE_ALPHA = 128
    private const val MAX_PEAK_TO_PEAK_LUMA_DELTA = 20
    private const val MAX_LUMA_STD_DEV = 4.5f
    private const val OUTLIER_LUMA_DELTA = 22f

    fun isBlankSpacerStrip(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled) return false
        val width = bitmap.width
        val height = bitmap.height
        if (!isSpacerGeometry(width, height)) return false

        return runCatching {
            val stepX = max(1, width / TARGET_SAMPLE_COLS)
            val stepY = max(1, height / TARGET_SAMPLE_ROWS)
            val cols = (width + stepX - 1) / stepX
            val rows = (height + stepY - 1) / stepY
            val samples = IntArray(cols * rows)
            val rowBuffer = IntArray(width)
            var count = 0
            var y = 0
            while (y < height) {
                bitmap.getPixels(rowBuffer, 0, width, 0, y, width, 1)
                var x = 0
                while (x < width) {
                    samples[count++] = rowBuffer[x]
                    x += stepX
                }
                y += stepY
            }
            isUniformPixelGrid(samples, count)
        }.getOrDefault(false)
    }

    internal fun isSpacerGeometry(width: Int, height: Int): Boolean =
        width >= MIN_SPACER_WIDTH &&
            height in 1..MAX_SPACER_HEIGHT &&
            width >= height * MIN_ASPECT_RATIO

    /**
     * Pure pixel-uniformity check over [count] ARGB samples. Requires at least half of the
     * sampled pixels to be opaque so unstubbed JVM test mocks (all-zero `0x00000000`) never
     * match as blank spacers.
     */
    internal fun isUniformPixelGrid(samples: IntArray, count: Int = samples.size): Boolean {
        if (count <= 0) return false
        val lumas = IntArray(count)
        var opaqueCount = 0
        var minLuma = 255
        var maxLuma = 0
        var sum = 0.0
        var sumSq = 0.0

        for (i in 0 until count) {
            val pixel = samples[i]
            val alpha = pixel ushr 24
            if (alpha < MIN_OPAQUE_ALPHA) continue
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val luma = (19595 * r + 38470 * g + 7471 * b + 32768) shr 16
            lumas[opaqueCount++] = luma
            if (luma < minLuma) minLuma = luma
            if (luma > maxLuma) maxLuma = luma
            sum += luma
            sumSq += luma.toDouble() * luma.toDouble()
        }

        // Reject transparent or unstubbed mock bitmaps.
        if (opaqueCount * 2 < count || opaqueCount < 8) return false
        if (maxLuma - minLuma <= MAX_PEAK_TO_PEAK_LUMA_DELTA) return true

        val mean = sum / opaqueCount
        val variance = (sumSq / opaqueCount - mean * mean).coerceAtLeast(0.0)
        val stdDev = sqrt(variance).toFloat()
        if (stdDev > MAX_LUMA_STD_DEV) return false

        val meanFloat = mean.toFloat()
        var outliers = 0
        for (i in 0 until opaqueCount) {
            if (abs(lumas[i] - meanFloat) > OUTLIER_LUMA_DELTA) {
                outliers++
            }
        }
        return outliers * 200 <= opaqueCount
    }
}

internal val PageTranslationView.isBlankSpacerTerminal: Boolean
    get() = isTextlessTerminal &&
        coloringStatus == StageStatus.SKIPPED &&
        upscalingStatus == StageStatus.SKIPPED &&
        coloredImageName == null &&
        cleanedImageName == null
