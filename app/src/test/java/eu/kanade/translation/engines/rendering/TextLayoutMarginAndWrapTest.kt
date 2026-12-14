package eu.kanade.translation.engines.rendering

import eu.kanade.translation.model.TranslationBlock
import io.kotest.matchers.floats.shouldBeGreaterThanOrEqual
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class TextLayoutMarginAndWrapTest {

    private class FakeMeasurer(private val charWidth: Float = 0.6f) : TextMeasurer {
        override fun measureTextWidth(text: String, fontSizePx: Float): Float =
            text.length * charWidth * fontSizePx

        override fun lineHeight(fontSizePx: Float): Float = fontSizePx * 1.2f
    }

    private fun block(
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        text: String,
        direction: String = "TTB",
        label: Int = 2,
    ) = TranslationBlock(
        text = "",
        translation = text,
        width = w,
        height = h,
        x = x,
        y = y,
        symHeight = 1f,
        symWidth = 1f,
        angle = 0f,
        label = label,
        score = 1f,
        direction = direction,
    )

    @Test
    fun `left and right edge narrow vertical blocks clamp within safe page margins`() {
        val measurer = FakeMeasurer()
        val pageWidth = 800f
        val pageHeight = 1200f
        val leftBlock = block(
            x = 15f,
            y = 120f,
            w = 110f,
            h = 420f,
            text = "Esto no puede estar pasando justo al borde izquierdo de la pagina.",
        )
        val rightBlock = block(
            x = 680f,
            y = 140f,
            w = 105f,
            h = 420f,
            text = "Y este texto tampoco debe cortarse en el borde derecho.",
        )

        val layouts = TextLayoutPlanner.plan(
            blocks = listOf(leftBlock, rightBlock),
            pageWidth = pageWidth,
            pageHeight = pageHeight,
            sampleSize = 1,
            renderSourceText = false,
            measurer = measurer,
        )

        layouts.size shouldBe 2
        for (layout in layouts) {
            val extent = horizontalExtent(layout, measurer)
            extent.left shouldBeGreaterThanOrEqual 4f
            extent.right shouldBeLessThanOrEqual pageWidth - 4f
            extent.top shouldBeGreaterThanOrEqual 4f
            extent.bottom shouldBeLessThanOrEqual pageHeight - 4f
        }
    }

    private fun horizontalExtent(layout: BlockLayout, measurer: TextMeasurer): FloatRect {
        val lineH = measurer.lineHeight(layout.fontSizePx)
        val totalH = layout.lines.size * lineH
        val maxLineW = (layout.lines.maxOfOrNull { measurer.measureTextWidth(it, layout.fontSizePx) } ?: 0f)
            .coerceAtLeast(0f)
        val cx = layout.originX
        val cy = layout.originY
        return when (layout.drawAlign) {
            TextAlign.LEFT -> FloatRect(cx, cy - totalH / 2f, cx + maxLineW, cy + totalH / 2f)
            TextAlign.RIGHT -> FloatRect(cx - maxLineW, cy - totalH / 2f, cx, cy + totalH / 2f)
            TextAlign.CENTER -> FloatRect(cx - maxLineW / 2f, cy - totalH / 2f, cx + maxLineW / 2f, cy + totalH / 2f)
        }
    }

    @Test
    fun `cjkWrap hard-wraps unbroken long tokens at character boundaries`() {
        val measurer = FakeMeasurer()
        val maxWidth = 120f
        val fontSize = 20f
        val wrapped = TextLayoutPlanner.cjkWrap(
            text = "OTRO DÍA AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            fontSizePx = fontSize,
            maxWidthPx = maxWidth,
            measurer = measurer,
        )

        (wrapped.size >= 3) shouldBe true
        for (line in wrapped) {
            measurer.measureTextWidth(line, fontSize) shouldBeLessThanOrEqual maxWidth
        }
    }
}
