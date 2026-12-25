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
}
