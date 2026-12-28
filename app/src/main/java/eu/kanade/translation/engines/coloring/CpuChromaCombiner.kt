package eu.kanade.translation.engines.coloring

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * CPU twin of AgslChromaCombiner's combine + edge-guided Joint Bilateral chroma filter:
 * Rec.601 gray -> smoothstep(0.12, 0.38) ink protection -> strength-scaled L mix; edge-snapped a/b
 * from the work layer; output clamped to [0,1].
 */
internal object CpuChromaCombiner {

    fun merge(
        origRgb01: FloatArray,
        coloredRgb01: FloatArray,
        shadingStrength: Float = INK_SHADING_STRENGTH,
        postParams: ColorizationPostParams = ColorizationPostParams(shadingStrength = shadingStrength),
        width: Int = 0,
        height: Int = 0,
    ): FloatArray {
        require(origRgb01.size == coloredRgb01.size) { "orig/work buffer size mismatch" }
        require(postParams.shadingStrength in 0f..1f) { "shading strength must be in [0,1]" }
        val origLab = LineArtMerger.rgbToLab(origRgb01)
        val rawColoredLab = LineArtMerger.rgbToLab(coloredRgb01)
        val hasDims = width > 0 && height > 0 && width * height == origRgb01.size / 3
        val coloredLab = if (hasDims && width >= 3 && height >= 3) {
            guidedFilterLabChroma(origLab, rawColoredLab, width, height)
        } else {
            rawColoredLab
        }
        val merged = FloatArray(origRgb01.size)
        for (p in 0 until origRgb01.size / 3) {
            val offset = p * 3
            val gray = 0.299f * origRgb01[offset] +
                0.587f * origRgb01[offset + 1] +
                0.114f * origRgb01[offset + 2]
            val borderMask = if (!hasDims) {
                1f
            } else {
                val x = p % width
                val y = p / width
                val u = x.toFloat() / width.toFloat()
                val v = y.toFloat() / height.toFloat()
                val edgeDist = minOf(minOf(u, 1f - u), minOf(v, 1f - v))
                1f - smoothstep(BORDER_EDGE_LOW, BORDER_EDGE_HIGH, edgeDist)
            }
            val paperMask = if (postParams.protectPaperMargins) {
                val marginMask = borderMask * smoothstep(PAPER_EDGE_LOW, PAPER_EDGE_HIGH, gray)
                val colL = coloredLab[offset]
                val colA = coloredLab[offset + 1]
                val colB = coloredLab[offset + 2]
                val colChroma = sqrt(colA * colA + colB * colB)
                val modelResidualWhite = smoothstep(MODEL_WHITE_L_LOW, MODEL_WHITE_L_HIGH, colL) *
                    (1f - smoothstep(MODEL_RESIDUAL_CHROMA_LOW, MODEL_RESIDUAL_CHROMA_HIGH, colChroma))
                val interiorBubbleMask = smoothstep(INTERIOR_PAPER_LOW, INTERIOR_PAPER_HIGH, gray) * modelResidualWhite
                maxOf(marginMask, interiorBubbleMask)
            } else {
                0f
            }
            val chromaKeep = 1f - paperMask
            val weight = postParams.shadingStrength * smoothstep(INK_EDGE_LOW, INK_EDGE_HIGH, gray) * chromaKeep
            merged[offset] = origLab[offset] * (1f - weight) + coloredLab[offset] * weight
            merged[offset + 1] = (coloredLab[offset + 1] * postParams.saturation + postParams.warmth * 12f) * chromaKeep
            merged[offset + 2] = (coloredLab[offset + 2] * postParams.saturation + postParams.warmth * 16f) * chromaKeep
        }
        return LineArtMerger.labToRgb(merged)
    }

    /**
     * Joint Bilateral + gradient-flatness chroma filter guided by full-resolution [origLab] lightness (L in [0..100]).
     * Downweights edge-straddling pixels and pulls clean uncontaminated chroma from flat interior neighbors.
     */
    internal fun guidedFilterLabChroma(
        origLab: FloatArray,
        coloredLab: FloatArray,
        width: Int,
        height: Int,
    ): FloatArray {
        val out = coloredLab.copyOf()
        val pixelCount = width * height
        val flatness = FloatArray(pixelCount)
        // L is in [0..100]; gradient^2 scale 1 / (2 * 14^2) = 1 / 392
        val invGradScale = 1f / 392f
        for (y in 0 until height) {
            val ym = (y - 1).coerceAtLeast(0)
            val yp = (y + 1).coerceAtMost(height - 1)
            for (x in 0 until width) {
                val xm = (x - 1).coerceAtLeast(0)
                val xp = (x + 1).coerceAtMost(width - 1)
                val gx = origLab[(y * width + xp) * 3] - origLab[(y * width + xm) * 3]
                val gy = origLab[(yp * width + x) * 3] - origLab[(ym * width + x) * 3]
                flatness[y * width + x] = 0.08f + 0.92f * exp(-(gx * gx + gy * gy) * invGradScale)
            }
        }

        // L is in [0..100]; sigma_L = 11.0 -> inv(2 * 11^2) = 1 / 242
        val invTwoSigmaLSq = 1f / 242f
        val radius = 2
        for (y in 0 until height) {
            val yMin = (y - radius).coerceAtLeast(0)
            val yMax = (y + radius).coerceAtMost(height - 1)
            for (x in 0 until width) {
                val pCenter = y * width + x
                val cIdx = pCenter * 3
                val centerL = origLab[cIdx]
                val centerW = flatness[pCenter]
                var sumL = coloredLab[cIdx] * centerW
                var sumA = coloredLab[cIdx + 1] * centerW
                var sumB = coloredLab[cIdx + 2] * centerW
                var sumW = centerW
                val xMin = (x - radius).coerceAtLeast(0)
                val xMax = (x + radius).coerceAtMost(width - 1)
                var ny = yMin
                while (ny <= yMax) {
                    val rowOff = ny * width
                    val dy = ny - y
                    var nx = xMin
                    while (nx <= xMax) {
                        if (nx != x || ny != y) {
                            val dx = nx - x
                            val pTap = rowOff + nx
                            val nIdx = pTap * 3
                            val diffL = origLab[nIdx] - centerL
                            val wRange = exp(-diffL * diffL * invTwoSigmaLSq)
                            val distSq = (dx * dx + dy * dy).toFloat()
                            val wSpatial = 1f / (1f + 0.35f * distSq)
                            val w = wSpatial * wRange * flatness[pTap]
                            sumL += coloredLab[nIdx] * w
                            sumA += coloredLab[nIdx + 1] * w
                            sumB += coloredLab[nIdx + 2] * w
                            sumW += w
                        }
                        nx++
                    }
                    ny++
                }
                val invW = 1f / sumW.coerceAtLeast(1e-4f)
                out[cIdx] = sumL * invW
                out[cIdx + 1] = sumA * invW
                out[cIdx + 2] = sumB * invW
            }
        }
        return out
    }

    /** Mirrors AGSL/prototype smoothstep: clamped Hermite ramp between the ink-protection edges. */
    private fun smoothstep(edgeLow: Float, edgeHigh: Float, value: Float): Float {
        val t = ((value - edgeLow) / abs(edgeHigh - edgeLow)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private const val INK_EDGE_LOW = 0.12f
    private const val INK_EDGE_HIGH = 0.38f
    private const val PAPER_EDGE_LOW = 0.84f
    private const val PAPER_EDGE_HIGH = 0.94f
    private const val INTERIOR_PAPER_LOW = 0.985f
    private const val INTERIOR_PAPER_HIGH = 0.996f
    private const val MODEL_WHITE_L_LOW = 85.0f
    private const val MODEL_WHITE_L_HIGH = 89.0f
    private const val MODEL_RESIDUAL_CHROMA_LOW = 23.5f
    private const val MODEL_RESIDUAL_CHROMA_HIGH = 28.0f
    private const val BORDER_EDGE_LOW = 0.02f
    private const val BORDER_EDGE_HIGH = 0.045f
}