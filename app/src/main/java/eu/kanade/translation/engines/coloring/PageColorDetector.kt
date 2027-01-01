package eu.kanade.translation.engines.coloring

import android.graphics.Bitmap
import androidx.annotation.Keep
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Hue-variance color page detector: distinguishes genuinely full-color comics
 * from pure B&W manga AND monochrome sepia/cream comics (such as *Week at the Library*).
 */
@Keep
internal object PageColorDetector {

    private const val HUE_BINS = 12
    private const val MIN_CHROMA_255 = 24
    private const val MIN_SATURATION = 0.18f
    private const val MIN_VALUE = 0.15f
    private const val MIN_COLORFUL_RATIO = 0.12f
    private const val MIN_OCCUPIED_HUE_BINS = 3
    private const val MIN_CIRCULAR_HUE_STD_DEG = 20f
    private const val ACCENT_MIN_CHROMA_255 = 96
    private const val ACCENT_MIN_SATURATION = 0.65f
    private const val ACCENT_MIN_VALUE = 0.30f
    private const val ACCENT_MIN_RATIO = 0.015f
    private const val ACCENT_MIN_NEUTRAL_RATIO = 0.55f
    private const val NEUTRAL_MAX_CHROMA_255 = 16
    private const val PURE_WHITE_MIN_CHANNEL = 245
    private const val SPARSE_ILLUSTRATION_MAX_NON_PAPER_RATIO = 0.35f
    private const val SPARSE_ILLUSTRATION_MIN_COLORFUL_RATIO = 0.25f
    private const val SPARSE_ILLUSTRATION_MIN_HUE_BINS = 2
    private const val SPARSE_ILLUSTRATION_MIN_HUE_STD_DEG = 10f

    @Keep
    data class Result(
        val isAlreadyColored: Boolean,
        val colorfulRatio: Float,
        val occupiedHueBins: Int,
        val circularHueStdDeg: Float,
    )

    fun analyze(bitmap: Bitmap, stride: Int = 4): Result {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return Result(false, 0f, 0, 0f)
        val step = max(1, stride)
        val row = IntArray(w)
        var totalSamples = 0
        var nonPaperSamples = 0
        var colorfulCount = 0
        var vividAccentCount = 0
        var neutralCount = 0
        val hueHist = IntArray(HUE_BINS)
        var sumSin = 0.0
        var sumCos = 0.0

        var y = 0
        while (y < h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            var rowSamples = 0
            var rowNonPaper = 0
            var rowAllGutter = true
            var rowColorful = 0
            var rowVivid = 0
            var rowNeutral = 0
            var x = 0
            while (x < w) {
                val argb = row[x]
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val chroma = maxC - minC
                rowSamples++
                if (minC < PURE_WHITE_MIN_CHANNEL) {
                    rowNonPaper++
                }
                if (!(chroma <= 4 && (maxC >= 250 || maxC <= 5))) {
                    rowAllGutter = false
                }
                if (chroma <= NEUTRAL_MAX_CHROMA_255) {
                    rowNeutral++
                }
                if (chroma >= MIN_CHROMA_255 && maxC > 0) {
                    val v = maxC / 255f
                    val s = chroma.toFloat() / maxC.toFloat()
                    if (s >= MIN_SATURATION && v >= MIN_VALUE) {
                        rowColorful++
                        if (chroma >= ACCENT_MIN_CHROMA_255 && s >= ACCENT_MIN_SATURATION && v >= ACCENT_MIN_VALUE) {
                            rowVivid++
                        }
                        val hueDeg = computeHueDegrees(r, g, b, maxC, chroma)
                        val bin = ((hueDeg / 30f).toInt()).coerceIn(0, HUE_BINS - 1)
                        hueHist[bin]++
                        val rad = Math.toRadians(hueDeg.toDouble())
                        sumSin += sin(rad)
                        sumCos += cos(rad)
                    }
                }
                x += step
            }
            if (!(rowSamples >= 8 && rowAllGutter)) {
                totalSamples += rowSamples
                nonPaperSamples += rowNonPaper
                colorfulCount += rowColorful
                vividAccentCount += rowVivid
                neutralCount += rowNeutral
            }
            y += step
        }

        if (totalSamples == 0 || colorfulCount == 0) {
            return Result(false, 0f, 0, 0f)
        }
        val colorfulRatio = colorfulCount.toFloat() / totalSamples.toFloat()
        val vividRatio = vividAccentCount.toFloat() / totalSamples.toFloat()
        val neutralRatio = neutralCount.toFloat() / totalSamples.toFloat()
        val nonPaperRatio = nonPaperSamples.toFloat() / totalSamples.toFloat()
        val nonPaperColorfulRatio = if (nonPaperSamples > 0) colorfulCount.toFloat() / nonPaperSamples.toFloat() else 0f
        val binThreshold = max(1, (colorfulCount * 0.02f).toInt())
        var occupiedBins = 0
        for (count in hueHist) {
            if (count >= binThreshold) occupiedBins++
        }
        val rLen = sqrt(sumSin * sumSin + sumCos * sumCos) / colorfulCount.toDouble()
        val stdRad = if (rLen >= 0.999999) 0.0 else sqrt(max(0.0, -2.0 * ln(max(rLen, 1e-12))))
        val circularStdDeg = Math.toDegrees(stdRad).toFloat()

        val hasSpotColorAccent = vividRatio >= ACCENT_MIN_RATIO && neutralRatio >= ACCENT_MIN_NEUTRAL_RATIO
        val hasColoredSpriteOnWhitePaper = nonPaperSamples > 0 &&
            nonPaperRatio <= SPARSE_ILLUSTRATION_MAX_NON_PAPER_RATIO &&
            nonPaperColorfulRatio >= SPARSE_ILLUSTRATION_MIN_COLORFUL_RATIO &&
            occupiedBins >= SPARSE_ILLUSTRATION_MIN_HUE_BINS &&
            circularStdDeg >= SPARSE_ILLUSTRATION_MIN_HUE_STD_DEG
        val isColored = (
            colorfulRatio >= MIN_COLORFUL_RATIO &&
                occupiedBins >= MIN_OCCUPIED_HUE_BINS &&
                circularStdDeg >= MIN_CIRCULAR_HUE_STD_DEG
            ) || hasSpotColorAccent || hasColoredSpriteOnWhitePaper

        return Result(
            isAlreadyColored = isColored,
            colorfulRatio = colorfulRatio,
            occupiedHueBins = occupiedBins,
            circularHueStdDeg = circularStdDeg,
        )
    }

    /** Pure JVM-testable pixel analyzer. */
    fun analyzePixels(pixels: IntArray, width: Int, height: Int, stride: Int = 4): Result {
        if (width <= 0 || height <= 0 || pixels.isEmpty()) return Result(false, 0f, 0, 0f)
        val step = max(1, stride)
        var totalSamples = 0
        var nonPaperSamples = 0
        var colorfulCount = 0
        var vividAccentCount = 0
        var neutralCount = 0
        val hueHist = IntArray(HUE_BINS)
        var sumSin = 0.0
        var sumCos = 0.0

        var y = 0
        while (y < height) {
            val rowOffset = y * width
            var x = 0
            while (x < width) {
                val argb = pixels[rowOffset + x]
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val chroma = maxC - minC
                totalSamples++
                if (minC < PURE_WHITE_MIN_CHANNEL) {
                    nonPaperSamples++
                }
                if (chroma <= NEUTRAL_MAX_CHROMA_255) {
                    neutralCount++
                }
                if (chroma >= MIN_CHROMA_255 && maxC > 0) {
                    val v = maxC / 255f
                    val s = chroma.toFloat() / maxC.toFloat()
                    if (s >= MIN_SATURATION && v >= MIN_VALUE) {
                        colorfulCount++
                        if (chroma >= ACCENT_MIN_CHROMA_255 && s >= ACCENT_MIN_SATURATION && v >= ACCENT_MIN_VALUE) {
                            vividAccentCount++
                        }
                        val hueDeg = computeHueDegrees(r, g, b, maxC, chroma)
                        val bin = ((hueDeg / 30f).toInt()).coerceIn(0, HUE_BINS - 1)
                        hueHist[bin]++
                        val rad = Math.toRadians(hueDeg.toDouble())
                        sumSin += sin(rad)
                        sumCos += cos(rad)
                    }
                }
                x += step
            }
            y += step
        }

        if (totalSamples == 0 || colorfulCount == 0) {
            return Result(false, 0f, 0, 0f)
        }
        val colorfulRatio = colorfulCount.toFloat() / totalSamples.toFloat()
        val vividRatio = vividAccentCount.toFloat() / totalSamples.toFloat()
        val neutralRatio = neutralCount.toFloat() / totalSamples.toFloat()
        val nonPaperRatio = nonPaperSamples.toFloat() / totalSamples.toFloat()
        val nonPaperColorfulRatio = if (nonPaperSamples > 0) colorfulCount.toFloat() / nonPaperSamples.toFloat() else 0f
        val binThreshold = max(1, (colorfulCount * 0.02f).toInt())
        var occupiedBins = 0
        for (count in hueHist) {
            if (count >= binThreshold) occupiedBins++
        }
        val rLen = sqrt(sumSin * sumSin + sumCos * sumCos) / colorfulCount.toDouble()
        val stdRad = if (rLen >= 0.999999) 0.0 else sqrt(max(0.0, -2.0 * ln(max(rLen, 1e-12))))
        val circularStdDeg = Math.toDegrees(stdRad).toFloat()

        val hasSpotColorAccent = vividRatio >= ACCENT_MIN_RATIO && neutralRatio >= ACCENT_MIN_NEUTRAL_RATIO
        val hasColoredSpriteOnWhitePaper = nonPaperSamples > 0 &&
            nonPaperRatio <= SPARSE_ILLUSTRATION_MAX_NON_PAPER_RATIO &&
            nonPaperColorfulRatio >= SPARSE_ILLUSTRATION_MIN_COLORFUL_RATIO &&
            occupiedBins >= SPARSE_ILLUSTRATION_MIN_HUE_BINS &&
            circularStdDeg >= SPARSE_ILLUSTRATION_MIN_HUE_STD_DEG
        val isColored = (
            colorfulRatio >= MIN_COLORFUL_RATIO &&
                occupiedBins >= MIN_OCCUPIED_HUE_BINS &&
                circularStdDeg >= MIN_CIRCULAR_HUE_STD_DEG
            ) || hasSpotColorAccent || hasColoredSpriteOnWhitePaper

        return Result(
            isAlreadyColored = isColored,
            colorfulRatio = colorfulRatio,
            occupiedHueBins = occupiedBins,
            circularHueStdDeg = circularStdDeg,
        )
    }

    private fun computeHueDegrees(r: Int, g: Int, b: Int, maxC: Int, chroma: Int): Float {
        if (chroma <= 0) return 0f
        val hueSeg = when (maxC) {
            r -> ((g - b).toFloat() / chroma) % 6f
            g -> (b - r).toFloat() / chroma + 2f
            else -> (r - g).toFloat() / chroma + 4f
        }
        var deg = hueSeg * 60f
        if (deg < 0f) deg += 360f
        return deg
    }
}
