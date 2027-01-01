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
        val pixelCount = origRgb01.size / 3
        val origGray = FloatArray(pixelCount)
        for (p in 0 until pixelCount) {
            val offset = p * 3
            origGray[p] = 0.299f * origRgb01[offset] +
                0.587f * origRgb01[offset + 1] +
                0.114f * origRgb01[offset + 2]
        }
        val origLab = LineArtMerger.rgbToLab(origRgb01)
        val rawColoredLab = LineArtMerger.rgbToLab(coloredRgb01)
        val hasDims = width > 0 && height > 0 && width * height == pixelCount
        val coloredLab = if (hasDims && width >= 3 && height >= 3) {
            guidedFilterLabChroma(origLab, rawColoredLab, width, height, origGray)
        } else {
            rawColoredLab
        }
        val merged = FloatArray(origRgb01.size)
        for (p in 0 until pixelCount) {
            val offset = p * 3
            val gray = origGray[p]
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
                val jpegBubbleResidualWhite = smoothstep(JPEG_WHITE_L_LOW, JPEG_WHITE_L_HIGH, colL) *
                    (1f - smoothstep(JPEG_RESIDUAL_CHROMA_LOW, JPEG_RESIDUAL_CHROMA_HIGH, colChroma))
                val interiorBubbleMask = maxOf(
                    smoothstep(INTERIOR_PAPER_LOW, INTERIOR_PAPER_HIGH, gray) * modelResidualWhite,
                    smoothstep(JPEG_INTERIOR_PAPER_LOW, INTERIOR_PAPER_LOW, gray) * jpegBubbleResidualWhite,
                )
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
     * 8-ray Geodesic Ink-Barrier chroma filter (CPU twin of [AgslChromaCombiner.guidedSampleColor]).
     * Casts 8 compass rays up to 3 steps from each pixel, terminating any ray that encounters a dark ink
     * outline or large tonal jump so chroma cannot bleed across thin black contours even when both sides
     * share identical source brightness.
     */
    internal fun guidedFilterLabChroma(
        origLab: FloatArray,
        coloredLab: FloatArray,
        width: Int,
        height: Int,
        origGrayOverride: FloatArray? = null,
    ): FloatArray {
        val out = coloredLab.copyOf()
        val pixelCount = width * height
        val gray = origGrayOverride ?: FloatArray(pixelCount) { p ->
            (origLab[p * 3] / 100f).coerceIn(0f, 1f)
        }

        // Precompute 2D omnidirectional ink-wall clearance per pixel so halo strips running
        // parallel to an ink outline are suppressed along every ray direction, not only head-on.
        val tapWeightFactor = FloatArray(pixelCount)
        for (y in 0 until height) {
            val ym1 = (y - 1).coerceAtLeast(0)
            val yp1 = (y + 1).coerceAtMost(height - 1)
            val ym2 = (y - 2).coerceAtLeast(0)
            val yp2 = (y + 2).coerceAtMost(height - 1)
            for (x in 0 until width) {
                val p = y * width + x
                val g0 = gray[p]
                val bright = smoothstep(0.26f, 0.46f, g0)
                val xm1 = (x - 1).coerceAtLeast(0)
                val xp1 = (x + 1).coerceAtMost(width - 1)
                val xm2 = (x - 2).coerceAtLeast(0)
                val xp2 = (x + 2).coerceAtMost(width - 1)
                val gR1 = gray[y * width + xp1]
                val gL1 = gray[y * width + xm1]
                val gD1 = gray[yp1 * width + x]
                val gU1 = gray[ym1 * width + x]
                val min1 = minOf(minOf(gR1, gL1), minOf(gD1, gU1))
                val c1 = 1f - bright + bright * smoothstep(0.18f, 0.42f, min1)

                val min2 = minOf(
                    minOf(gray[y * width + xp2], gray[y * width + xm2]),
                    minOf(gray[yp2 * width + x], gray[ym2 * width + x]),
                )
                val c2 = 1f - bright + bright * smoothstep(0.18f, 0.42f, min2)

                val gx = gR1 - gL1
                val gy = gD1 - gU1
                val gradFlat = exp(-(gx * gx + gy * gy) * 18f)
                val clearance = c1 * (0.35f + 0.65f * c2) * gradFlat
                tapWeightFactor[p] = 0.04f + 0.96f * clearance
            }
        }

        val rayDx = intArrayOf(1, -1, 0, 0, 1, -1, 1, -1)
        val rayDy = intArrayOf(0, 0, 1, -1, 1, 1, -1, -1)
        val stepSpatial = floatArrayOf(0f, 0.72f, 0.56f, 0.40f)

        for (y in 0 until height) {
            for (x in 0 until width) {
                val pCenter = y * width + x
                val cIdx = pCenter * 3
                val centerGray = gray[pCenter]
                val brightCenter = smoothstep(0.26f, 0.46f, centerGray)
                val centerW = tapWeightFactor[pCenter]

                var sumL = coloredLab[cIdx] * centerW
                var sumA = coloredLab[cIdx + 1] * centerW
                var sumB = coloredLab[cIdx + 2] * centerW
                var sumW = centerW

                for (d in 0 until 8) {
                    val dx = rayDx[d]
                    val dy = rayDy[d]
                    val diagPenalty = if (dx != 0 && dy != 0) 0.85f else 1.0f
                    var rayAlive = 1.0f
                    var prevGray = centerGray
                    for (s in 1..3) {
                        val nx = (x + dx * s).coerceIn(0, width - 1)
                        val ny = (y + dy * s).coerceIn(0, height - 1)
                        val pTap = ny * width + nx
                        val tapGray = gray[pTap]
                        val midGray = 0.5f * (prevGray + tapGray)
                        val segMinGray = minOf(tapGray, midGray)
                        val inkPass = 1f - brightCenter + brightCenter * smoothstep(0.18f, 0.42f, segMinGray)
                        val maxStepDiff = maxOf(abs(tapGray - centerGray), abs(midGray - centerGray))
                        val stepRange = exp(-maxStepDiff * maxStepDiff * 34f)
                        rayAlive *= inkPass * stepRange
                        if (rayAlive < 1e-4f) break

                        val w = rayAlive * tapWeightFactor[pTap] * stepSpatial[s] * diagPenalty
                        val nIdx = pTap * 3
                        sumL += coloredLab[nIdx] * w
                        sumA += coloredLab[nIdx + 1] * w
                        sumB += coloredLab[nIdx + 2] * w
                        sumW += w
                        prevGray = tapGray
                    }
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
    private const val JPEG_INTERIOR_PAPER_LOW = 0.968f
    private const val INTERIOR_PAPER_LOW = 0.985f
    private const val INTERIOR_PAPER_HIGH = 0.996f
    private const val MODEL_WHITE_L_LOW = 85.0f
    private const val MODEL_WHITE_L_HIGH = 89.0f
    private const val MODEL_RESIDUAL_CHROMA_LOW = 23.5f
    private const val MODEL_RESIDUAL_CHROMA_HIGH = 28.0f
    private const val JPEG_WHITE_L_LOW = 89.5f
    private const val JPEG_WHITE_L_HIGH = 92.5f
    private const val JPEG_RESIDUAL_CHROMA_LOW = 13.0f
    private const val JPEG_RESIDUAL_CHROMA_HIGH = 16.5f
    private const val BORDER_EDGE_LOW = 0.02f
    private const val BORDER_EDGE_HIGH = 0.045f
}
