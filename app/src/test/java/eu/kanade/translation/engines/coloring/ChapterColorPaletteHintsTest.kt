package eu.kanade.translation.engines.coloring

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import kotlin.math.abs

class ChapterColorPaletteHintsTest {

    @Test
    fun `first page emits zero hints and reset clears learned palette`() {
        val tracker = ChapterColorPaletteHints()
        val w = 64
        val h = 64
        val targetLuma = ChapterColorPaletteHints.bandCenterLuma(4)
        val gray = FloatArray(w * h) { targetLuma }

        tracker.selectSparseHints(gray, w, h).shouldBeEmpty()

        val colored = FloatArray(w * h * 3)
        for (p in 0 until w * h) {
            colored[p * 3] = 0.90f
            colored[p * 3 + 1] = 0.72f
            colored[p * 3 + 2] = 0.62f
        }
        tracker.recordPagePalette(gray, colored, w, h, interleavedRgb = true)
        val hints = tracker.selectSparseHints(gray, w, h)
        hints.shouldNotBeEmpty()

        tracker.reset()
        tracker.selectSparseHints(gray, w, h).shouldBeEmpty()
    }

    @Test
    fun `coherent tone band generates sparse hints strictly on flat interior regions avoiding ink edges`() {
        val tracker = ChapterColorPaletteHints()
        val w = 64
        val h = 64
        val bandLuma = ChapterColorPaletteHints.bandCenterLuma(2) // ~0.463
        val gray1 = FloatArray(w * h) { bandLuma }
        val colored1 = FloatArray(w * h * 3)
        for (p in 0 until w * h) {
            colored1[p * 3] = 0.25f
            colored1[p * 3 + 1] = 0.42f
            colored1[p * 3 + 2] = 0.80f
        }
        tracker.recordPagePalette(gray1, colored1, w, h, interleavedRgb = true)

        // Page 2: add sharp black ink lines every 8 rows on top half, keep bottom half smooth flat tone
        val gray2 = FloatArray(w * h) { idx ->
            val y = idx / w
            if (y < h / 2 && y % 2 == 0) 0.02f else bandLuma
        }
        val hints = tracker.selectSparseHints(gray2, w, h)
        hints.shouldNotBeEmpty()
        for (hint in hints) {
            // Every chosen hint center must sit inside a flat 3x3 neighborhood (never adjacent to 0.02 ink)
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val v = gray2[(hint.y + dy) * w + (hint.x + dx)]
                    abs(v - bandLuma) shouldBeLessThanOrEqual 0.025f
                }
            }
            hint.size shouldBe 2
        }
    }

    @Test
    fun `incoherent opposing hues in same luma band cancel out and do not emit false hints`() {
        val tracker = ChapterColorPaletteHints()
        val w = 64
        val h = 64
        val bandLuma = ChapterColorPaletteHints.bandCenterLuma(3)
        val gray = FloatArray(w * h) { bandLuma }
        val colored = FloatArray(w * h * 3)
        for (p in 0 until w * h) {
            // Alternate pure warm red and pure cool cyan -> opponent chroma vector sums to ~0
            if (p % 2 == 0) {
                colored[p * 3] = 0.90f
                colored[p * 3 + 1] = 0.20f
                colored[p * 3 + 2] = 0.20f
            } else {
                colored[p * 3] = 0.20f
                colored[p * 3 + 1] = 0.90f
                colored[p * 3 + 2] = 0.90f
            }
        }
        tracker.recordPagePalette(gray, colored, w, h, interleavedRgb = true)
        tracker.selectSparseHints(gray, w, h).shouldBeEmpty()
    }
}
