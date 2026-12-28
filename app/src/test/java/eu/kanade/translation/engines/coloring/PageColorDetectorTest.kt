package eu.kanade.translation.engines.coloring

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PageColorDetectorTest {

    @Test
    fun `pure grayscale page is not already colored`() {
        val pixels = IntArray(64 * 64) { i ->
            val v = (i * 7) and 0xFF
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val res = PageColorDetector.analyzePixels(pixels, 64, 64, stride = 1)
        assertFalse(res.isAlreadyColored)
        assertEquals(0f, res.colorfulRatio, 1e-4f)
    }

    @Test
    fun `sepia monochrome comic page is not misclassified as already colored`() {
        // Simulates Week at the Library sepia/cream palette: high chroma but narrow hue (~35 deg).
        val pixels = IntArray(64 * 64) { i ->
            val base = 80 + (i % 120)
            val r = (base + 32).coerceAtMost(255)
            val g = (base + 14).coerceAtMost(255)
            val b = (base - 18).coerceAtLeast(0)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val res = PageColorDetector.analyzePixels(pixels, 64, 64, stride = 1)
        assertFalse(res.isAlreadyColored, "Sepia monochrome should not be skipped as full-color: $res")
        assertTrue(res.occupiedHueBins <= 2)
    }

    @Test
    fun `full color comic with diverse hues is detected as already colored`() {
        val w = 80
        val h = 80
        val pixels = IntArray(w * h) { idx ->
            val y = idx / w
            when {
                y < 20 -> (0xFF shl 24) or (220 shl 16) or (60 shl 8) or 60 // red
                y < 40 -> (0xFF shl 24) or (60 shl 16) or (200 shl 8) or 80 // green
                y < 60 -> (0xFF shl 24) or (60 shl 16) or (120 shl 8) or 230 // blue
                else -> (0xFF shl 24) or (230 shl 16) or (190 shl 8) or 50 // yellow
            }
        }
        val res = PageColorDetector.analyzePixels(pixels, w, h, stride = 1)
        assertTrue(res.isAlreadyColored, "Multi-hue full-color page must be detected: $res")
        assertTrue(res.occupiedHueBins >= 4)
        assertTrue(res.circularHueStdDeg >= 20f)
    }

    @Test
    fun `grayscale page with localized vivid neon spot color accent is detected as already colored`() {
        val w = 100
        val h = 100
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x in 40..54 && y in 40..54) {
                // 2.25% vivid neon magenta accent (like a glowing phone on B&W art)
                (0xFF shl 24) or (245 shl 16) or (25 shl 8) or 190
            } else {
                val g = ((x + y) * 3) and 0xFF
                (0xFF shl 24) or (g shl 16) or (g shl 8) or g
            }
        }
        val res = PageColorDetector.analyzePixels(pixels, w, h, stride = 1)
        assertTrue(res.isAlreadyColored, "Grayscale page with vivid spot color accent should be preserved: $res")
    }

    @Test
    fun `sparse colored illustration on pure white credit page is detected as already colored`() {
        val w = 100
        val h = 100
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            when {
                // Small colored sprite (~6% of page) with warm beige + brown + blue accents on pure white
                x in 40..59 && y in 40..54 -> (0xFF shl 24) or (210 shl 16) or (170 shl 8) or 110
                x in 40..59 && y in 55..62 -> (0xFF shl 24) or (150 shl 16) or (95 shl 8) or 55
                x in 45..54 && y in 63..69 -> (0xFF shl 24) or (90 shl 16) or (140 shl 8) or 210
                else -> (0xFF shl 24) or (255 shl 16) or (255 shl 8) or 255
            }
        }
        val res = PageColorDetector.analyzePixels(pixels, w, h, stride = 1)
        assertTrue(res.isAlreadyColored, "Colored sprite on pure white paper should not be re-colorized: $res")
    }
}
