package eu.kanade.translation.engines.coloring

import androidx.annotation.Keep
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Propagates coherent character/scene palette cues across pages of a chapter via MCV2's
 * 4 conditioning channels (`ch1..ch3` = hint RGB in `[0,1]`, `ch4` = binary mask `{0,1}`).
 *
 * Design guarantees:
 * - Page 1 starts with zero hints (100% deterministic baseline).
 * - Only interior non-ink, non-paper pixels (`0.18 < L < 0.86`) with real chroma (`>= 0.13`)
 *   and high directional hue coherence (`>= 0.72` in opponent color space) form palette anchors.
 * - Sparse `2x2` hints (at most 4 per band across quadrants) are placed strictly inside locally
 *   flat tone fills (`3x3` luma spread `<= 0.025`), never on ink lines or region boundaries.
 */
@Keep
internal class ChapterColorPaletteHints {

    @Keep
    data class HintPatch(
        val x: Int,
        val y: Int,
        val size: Int,
        val r: Float,
        val g: Float,
        val b: Float,
    )

    private class BandAnchor(
        var r: Float = 0f,
        var g: Float = 0f,
        var b: Float = 0f,
        var coherence: Float = 0f,
        var initialized: Boolean = false,
    )

    private val bands = Array(BAND_COUNT) { BandAnchor() }

    @Synchronized
    fun reset() {
        for (band in bands) {
            band.r = 0f
            band.g = 0f
            band.b = 0f
            band.coherence = 0f
            band.initialized = false
        }
    }

    /** Records high-coherence chromatic tone bands from a freshly colorized work frame. */
    @Synchronized
    fun recordPagePalette(
        grayPlane: FloatArray,
        coloredRgb01: FloatArray,
        width: Int,
        height: Int,
        interleavedRgb: Boolean = true,
    ) {
        val pixelCount = width * height
        if (width < 24 || height < 24 || grayPlane.size != pixelCount || coloredRgb01.size != pixelCount * 3) {
            return
        }
        val marginX = (width / 12).coerceAtLeast(2)
        val marginY = (height / 12).coerceAtLeast(2)

        val sumR = FloatArray(BAND_COUNT)
        val sumG = FloatArray(BAND_COUNT)
        val sumB = FloatArray(BAND_COUNT)
        val sumOpX = FloatArray(BAND_COUNT)
        val sumOpY = FloatArray(BAND_COUNT)
        val sumOpMag = FloatArray(BAND_COUNT)
        val counts = IntArray(BAND_COUNT)

        for (y in marginY until (height - marginY)) {
            val rowOffset = y * width
            for (x in marginX until (width - marginX)) {
                val p = rowOffset + x
                val luma = grayPlane[p]
                val bandIdx = bandIndexOf(luma)
                if (bandIdx < 0) continue

                val r: Float
                val g: Float
                val b: Float
                if (interleavedRgb) {
                    val cOff = p * 3
                    r = coloredRgb01[cOff]
                    g = coloredRgb01[cOff + 1]
                    b = coloredRgb01[cOff + 2]
                } else {
                    r = coloredRgb01[p]
                    g = coloredRgb01[pixelCount + p]
                    b = coloredRgb01[2 * pixelCount + p]
                }

                val chroma = max(r, max(g, b)) - min(r, min(g, b))
                if (chroma < MIN_CHROMA) continue

                // Opponent chroma vector (R - G, 0.5*(R + G) - B) for wrap-free circular hue coherence
                val opX = r - g
                val opY = 0.5f * (r + g) - b
                val opMag = sqrt(opX * opX + opY * opY)
                if (opMag < 1e-4f) continue

                sumR[bandIdx] += r
                sumG[bandIdx] += g
                sumB[bandIdx] += b
                sumOpX[bandIdx] += opX
                sumOpY[bandIdx] += opY
                sumOpMag[bandIdx] += opMag
                counts[bandIdx] += 1
            }
        }

        val minBandPixels = ((pixelCount / 400).coerceIn(16, 180))
        for (i in 0 until BAND_COUNT) {
            val count = counts[i]
            if (count < minBandPixels) continue
            val inv = 1f / count.toFloat()
            val meanR = (sumR[i] * inv).coerceIn(0f, 1f)
            val meanG = (sumG[i] * inv).coerceIn(0f, 1f)
            val meanB = (sumB[i] * inv).coerceIn(0f, 1f)
            val resultantMag = sqrt(sumOpX[i] * sumOpX[i] + sumOpY[i] * sumOpY[i])
            val coherence = (resultantMag / sumOpMag[i].coerceAtLeast(1e-4f)).coerceIn(0f, 1f)

            val anchor = bands[i]
            if (coherence >= MIN_COHERENCE) {
                if (!anchor.initialized) {
                    anchor.r = meanR
                    anchor.g = meanG
                    anchor.b = meanB
                    anchor.coherence = coherence
                    anchor.initialized = true
                } else {
                    anchor.r = anchor.r * (1f - EMA_ALPHA) + meanR * EMA_ALPHA
                    anchor.g = anchor.g * (1f - EMA_ALPHA) + meanG * EMA_ALPHA
                    anchor.b = anchor.b * (1f - EMA_ALPHA) + meanB * EMA_ALPHA
                    anchor.coherence = anchor.coherence * (1f - EMA_ALPHA) + coherence * EMA_ALPHA
                }
            } else if (anchor.initialized && coherence < LOW_COHERENCE_DECAY_THRESHOLD) {
                anchor.coherence *= 0.85f
            }
        }
    }

    /** Generates sparse `2x2` color hints in content work coordinates for active coherent bands. */
    @Synchronized
    fun selectSparseHints(
        grayPlane: FloatArray,
        width: Int,
        height: Int,
    ): List<HintPatch> {
        if (width < 32 || height < 32 || grayPlane.size != width * height) return emptyList()
        if (bands.none { it.initialized && it.coherence >= MIN_COHERENCE }) return emptyList()

        val marginX = (width / 10).coerceAtLeast(3)
        val marginY = (height / 10).coerceAtLeast(3)
        val midX = width / 2
        val midY = height / 2
        val hints = ArrayList<HintPatch>(BAND_COUNT * 4)

        for (bandIdx in 0 until BAND_COUNT) {
            val anchor = bands[bandIdx]
            if (!anchor.initialized || anchor.coherence < MIN_COHERENCE) continue
            val targetLuma = bandCenterLuma(bandIdx)

            // Search up to 1 flat interior patch per quadrant for spatial balance
            val quadrants = arrayOf(
                intArrayOf(marginX, midX - 2, marginY, midY - 2),
                intArrayOf(midX + 1, width - marginX - 3, marginY, midY - 2),
                intArrayOf(marginX, midX - 2, midY + 1, height - marginY - 3),
                intArrayOf(midX + 1, width - marginX - 3, midY + 1, height - marginY - 3),
            )
            for (q in quadrants) {
                val x0 = q[0]
                val x1 = q[1]
                val y0 = q[2]
                val y1 = q[3]
                if (x1 <= x0 || y1 <= y0) continue

                var bestX = -1
                var bestY = -1
                var bestScore = Float.MAX_VALUE
                var y = y0
                while (y <= y1) {
                    var x = x0
                    while (x <= x1) {
                        val cLuma = grayPlane[y * width + x]
                        val dist = abs(cLuma - targetLuma)
                        if (dist <= MAX_BAND_CENTER_DELTA) {
                            val spread = local3x3Spread(grayPlane, width, x, y)
                            if (spread <= MAX_FLAT_SPREAD) {
                                val score = dist + spread * 2f
                                if (score < bestScore) {
                                    bestScore = score
                                    bestX = x
                                    bestY = y
                                }
                            }
                        }
                        x += 4
                    }
                    y += 4
                }
                if (bestX >= 0 && bestY >= 0) {
                    hints.add(
                        HintPatch(
                            x = bestX,
                            y = bestY,
                            size = HINT_PATCH_SIZE,
                            r = anchor.r,
                            g = anchor.g,
                            b = anchor.b,
                        ),
                    )
                }
            }
        }
        return hints
    }

    private fun local3x3Spread(gray: FloatArray, width: Int, cx: Int, cy: Int): Float {
        var lo = 1f
        var hi = 0f
        for (dy in -1..1) {
            val row = (cy + dy) * width
            for (dx in -1..1) {
                val v = gray[row + cx + dx]
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
        }
        return hi - lo
    }

    internal companion object {
        const val BAND_COUNT = 6
        private const val LUMA_MIN = 0.18f
        private const val LUMA_MAX = 0.86f
        private const val BAND_WIDTH = (LUMA_MAX - LUMA_MIN) / BAND_COUNT
        private const val MIN_CHROMA = 0.13f
        private const val MIN_COHERENCE = 0.72f
        private const val LOW_COHERENCE_DECAY_THRESHOLD = 0.45f
        private const val EMA_ALPHA = 0.35f
        private const val MAX_BAND_CENTER_DELTA = 0.032f
        private const val MAX_FLAT_SPREAD = 0.025f
        private const val HINT_PATCH_SIZE = 2

        fun bandIndexOf(luma: Float): Int {
            if (luma < LUMA_MIN || luma >= LUMA_MAX) return -1
            return ((luma - LUMA_MIN) / BAND_WIDTH).toInt().coerceIn(0, BAND_COUNT - 1)
        }

        fun bandCenterLuma(bandIdx: Int): Float =
            LUMA_MIN + (bandIdx + 0.5f) * BAND_WIDTH
    }
}
