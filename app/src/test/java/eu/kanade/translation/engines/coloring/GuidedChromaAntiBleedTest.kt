package eu.kanade.translation.engines.coloring

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class GuidedChromaAntiBleedTest {

    @Test
    fun `guided chroma filter reduces cross-edge color bleed next to dark ink boundary`() {
        val w = 20
        val h = 20
        val orig = FloatArray(w * h * 3)
        val colored = FloatArray(w * h * 3)

        // Left half (x < 10): dark region (gray = 0.22) colored saturated red
        // Right half (x >= 10): bright shirt (gray = 0.92) colored neutral white,
        // EXCEPT column x = 10 has simulated bilinear upsampling bleed from x = 9!
        for (y in 0 until h) {
            for (x in 0 until w) {
                val off = (y * w + x) * 3
                if (x < 10) {
                    orig[off] = 0.22f
                    orig[off + 1] = 0.22f
                    orig[off + 2] = 0.22f
                    colored[off] = 0.85f
                    colored[off + 1] = 0.15f
                    colored[off + 2] = 0.15f
                } else {
                    orig[off] = 0.92f
                    orig[off + 1] = 0.92f
                    orig[off + 2] = 0.92f
                    if (x == 10) {
                        // Simulated 50% bilinear bleed from red dark hair onto white shirt edge
                        colored[off] = 0.90f
                        colored[off + 1] = 0.52f
                        colored[off + 2] = 0.52f
                    } else {
                        colored[off] = 0.92f
                        colored[off + 1] = 0.92f
                        colored[off + 2] = 0.92f
                    }
                }
            }
        }

        val params = ColorizationPostParams(protectPaperMargins = false)
        // Unguided (width=0, height=0 disables 2D spatial JBU)
        val unguided = CpuChromaCombiner.merge(orig, colored, postParams = params, width = 0, height = 0)
        // Guided 2D JBU (rejects x=9 dark neighbors and pulls clean neutral chroma from x=11,12)
        val guided = CpuChromaCombiner.merge(orig, colored, postParams = params, width = w, height = h)

        val edgeOff = (10 * w + 10) * 3
        val unguidedBleed = abs(unguided[edgeOff] - unguided[edgeOff + 1])
        val guidedBleed = abs(guided[edgeOff] - guided[edgeOff + 1])

        assertTrue(
            guidedBleed < unguidedBleed * 0.65f,
            "Guided JBU should reduce cross-edge chroma bleed significantly (guided=$guidedBleed vs unguided=$unguidedBleed)",
        )
    }

    @Test
    fun `geodesic ink barrier blocks color bleed across thin black outline between equal-brightness regions`() {
        val w = 24
        val h = 20
        val orig = FloatArray(w * h * 3)
        val colored = FloatArray(w * h * 3)

        // Left side (x < 9): bright orange backpack/hair highlight (orig gray = 0.93, colored vivid orange)
        // Column x == 9: 1-pixel thin black ink contour (orig gray = 0.06)
        // Right side (x >= 10): bright white shirt sleeve (orig gray = 0.94), with simulated CNN halo spill at x=10,11
        for (y in 0 until h) {
            for (x in 0 until w) {
                val off = (y * w + x) * 3
                when {
                    x < 9 -> {
                        orig[off] = 0.93f
                        orig[off + 1] = 0.93f
                        orig[off + 2] = 0.93f
                        colored[off] = 0.96f
                        colored[off + 1] = 0.52f
                        colored[off + 2] = 0.16f
                    }
                    x == 9 -> {
                        orig[off] = 0.06f
                        orig[off + 1] = 0.06f
                        orig[off + 2] = 0.06f
                        colored[off] = 0.55f
                        colored[off + 1] = 0.32f
                        colored[off + 2] = 0.14f
                    }
                    else -> {
                        orig[off] = 0.94f
                        orig[off + 1] = 0.94f
                        orig[off + 2] = 0.94f
                        if (x == 10) {
                            // 50% orange CNN halo spill right next to the 1px black contour
                            colored[off] = 0.95f
                            colored[off + 1] = 0.73f
                            colored[off + 2] = 0.55f
                        } else {
                            colored[off] = 0.94f
                            colored[off + 1] = 0.94f
                            colored[off + 2] = 0.94f
                        }
                    }
                }
            }
        }

        val params = ColorizationPostParams(protectPaperMargins = false)
        val unguided = CpuChromaCombiner.merge(orig, colored, postParams = params, width = 0, height = 0)
        val guided = CpuChromaCombiner.merge(orig, colored, postParams = params, width = w, height = h)

        val shirtEdgeOff = (10 * w + 10) * 3
        val unguidedOrangeBleed = unguided[shirtEdgeOff] - unguided[shirtEdgeOff + 2]
        val guidedOrangeBleed = guided[shirtEdgeOff] - guided[shirtEdgeOff + 2]

        assertTrue(
            guidedOrangeBleed < unguidedOrangeBleed * 0.25f,
            "Geodesic ink barrier must block cross-contour bleed even across equal-brightness regions " +
                "(guided=$guidedOrangeBleed vs unguided=$unguidedOrangeBleed)",
        )
    }

    @Test
    fun `small enclosed iris retains vivid color despite surrounding dark eyelashes`() {
        val w = 15
        val h = 15
        val orig = FloatArray(w * h * 3) { 0.92f }
        val colored = FloatArray(w * h * 3) { 0.92f }

        // Surround a 2x2 bright cyan iris at (7..8, 7..8) with a 1px dark eyelash ring (gray = 0.08)
        for (y in 6..9) {
            for (x in 6..9) {
                val off = (y * w + x) * 3
                val isIris = x in 7..8 && y in 7..8
                if (isIris) {
                    orig[off] = 0.80f
                    orig[off + 1] = 0.80f
                    orig[off + 2] = 0.80f
                    colored[off] = 0.18f
                    colored[off + 1] = 0.78f
                    colored[off + 2] = 0.96f
                } else {
                    orig[off] = 0.08f
                    orig[off + 1] = 0.08f
                    orig[off + 2] = 0.08f
                    colored[off] = 0.20f
                    colored[off + 1] = 0.20f
                    colored[off + 2] = 0.20f
                }
            }
        }

        val guided = CpuChromaCombiner.merge(
            orig,
            colored,
            postParams = ColorizationPostParams(protectPaperMargins = false),
            width = w,
            height = h,
        )
        val irisOff = (7 * w + 7) * 3
        val cyanStrength = guided[irisOff + 2] - guided[irisOff]
        assertTrue(cyanStrength > 0.45f, "Enclosed small iris must retain vivid cyan color ($cyanStrength)")
    }
}
