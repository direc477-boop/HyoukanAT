package eu.kanade.translation.engines.coloring

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class CpuChromaCombinerParamsTest {

    @Test
    fun `paper margin protection suppresses outer border bleed while keeping interior bright skin colored`() {
        // 50x50 image where all pixels have bright skin orig (0.96) and warm skin colored output
        val w = 50
        val h = 50
        val orig = FloatArray(w * h * 3) { 0.96f }
        val colored = FloatArray(w * h * 3)
        for (p in 0 until w * h) {
            colored[p * 3] = 0.85f
            colored[p * 3 + 1] = 0.65f
            colored[p * 3 + 2] = 0.55f
        }

        val protectedOut = CpuChromaCombiner.merge(
            orig,
            colored,
            postParams = ColorizationPostParams(protectPaperMargins = true),
            width = w,
            height = h,
        )

        // Outer border pixel (0, 0) -> near-neutral white
        val borderSpread = abs(protectedOut[0] - protectedOut[2])
        assertTrue(borderSpread < 0.02f, "Outer border white margin should stay near-neutral ($borderSpread)")

        // Interior pixel (25, 25) -> bright skin retains warm color
        val centerOffset = (25 * w + 25) * 3
        val centerSpread = abs(protectedOut[centerOffset] - protectedOut[centerOffset + 2])
        assertTrue(centerSpread > 0.10f, "Interior bright skin should keep color ($centerSpread)")
    }

    @Test
    fun `pure white interior speech bubble stays neutral white when paper protection is enabled`() {
        val w = 30
        val h = 30
        val orig = FloatArray(w * h * 3) { 0.996f } // pure white cleaned speech bubble
        val colored = FloatArray(w * h * 3)
        for (p in 0 until w * h) {
            colored[p * 3] = 0.95f
            colored[p * 3 + 1] = 0.88f
            colored[p * 3 + 2] = 0.72f // unwanted cream/yellow tint
        }

        val protectedOut = CpuChromaCombiner.merge(
            orig,
            colored,
            postParams = ColorizationPostParams(protectPaperMargins = true),
            width = w,
            height = h,
        )

        val centerOffset = (15 * w + 15) * 3
        val spread = abs(protectedOut[centerOffset] - protectedOut[centerOffset + 2])
        assertTrue(spread < 0.02f, "Pure white interior bubble should remain neutral white ($spread)")
    }

    @Test
    fun `warmth and saturation shift midtone color balance`() {
        val orig = floatArrayOf(0.55f, 0.55f, 0.55f)
        val colored = floatArrayOf(0.55f, 0.50f, 0.65f) // cool violet tint

        val neutral = CpuChromaCombiner.merge(
            orig,
            colored,
            postParams = ColorizationPostParams(saturation = 1.0f, warmth = 0.0f, protectPaperMargins = false),
        )
        val warm = CpuChromaCombiner.merge(
            orig,
            colored,
            postParams = ColorizationPostParams(saturation = 1.0f, warmth = 0.40f, protectPaperMargins = false),
        )

        // Positive warmth increases R and reduces B relative to neutral
        assertTrue(warm[0] > neutral[0], "Warmth should boost red channel (${warm[0]} vs ${neutral[0]})")
        assertTrue(warm[2] < neutral[2], "Warmth should reduce blue channel (${warm[2]} vs ${neutral[2]})")
    }
}
