package eu.kanade.translation.engines.vision.ocr

import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import kotlin.math.abs

class PaddleOcrV6SmallEngineTest {

    private val engine = PaddleOcrV6SmallEngine()

    @Test
    fun `alignWidth buckets small inputs to 640`() {
        engine.alignWidth(1) shouldBe 640
        engine.alignWidth(100) shouldBe 640
        engine.alignWidth(320) shouldBe 640
        engine.alignWidth(500) shouldBe 640
        engine.alignWidth(640) shouldBe 640
    }

    @Test
    fun `alignWidth buckets large inputs exceeding 640 to 1600`() {
        engine.alignWidth(641) shouldBe 1600
        engine.alignWidth(800) shouldBe 1600
        engine.alignWidth(1200) shouldBe 1600
        engine.alignWidth(1600) shouldBe 1600
        engine.alignWidth(2000) shouldBe 1600
    }

    @Test
    fun `pad gray color normalizes to near zero for blank CTC tokens`() {
        // PAD_GRAY is 0xFF808080 (128 for R, G, B).
        PaddleOcrV6SmallEngine.PAD_GRAY shouldBe 0xFF808080.toInt()
        val normalized = engine.normalize(128)
        // (128 / 255.0f - 0.5f) / 0.5f = 0.0039215684
        abs(normalized) shouldBeLessThan 0.01f
    }

    @Test
    fun `normalize maps 0 to -1 and 255 to +1`() {
        engine.normalize(0) shouldBe -1.0f
        engine.normalize(255) shouldBe 1.0f
    }

    @Test
    fun `prefersHorizontalText is true for PP-OCRv6`() {
        engine.prefersHorizontalText shouldBe true
    }

    @Test
    fun `calculateTargetWidth computes 48px aspect ratio with minimum 16 and maximum 1600`() {
        // Square crop: 48 * 1 = 48
        engine.calculateTargetWidth(100, 100) shouldBe 48
        // 2:1 landscape crop: 48 * 2 = 96
        engine.calculateTargetWidth(200, 100) shouldBe 96
        // 3:1 landscape crop: 48 * 3 = 144
        engine.calculateTargetWidth(300, 100) shouldBe 144
        // Narrow crop: 48 * (5 / 100) = 2.4 -> clamped to MIN_RECOGNITION_WIDTH (16)
        engine.calculateTargetWidth(5, 100) shouldBe 16
        // Extremely wide crop clamped to MAX_RECOGNITION_WIDTH (1600)
        engine.calculateTargetWidth(5000, 48) shouldBe 1600
    }

    @Test
    fun `sharpenUpscaledPixels increases edge contrast on small upscaled crops and stays clamped`() {
        val w = 5
        val h = 5
        val pixels = IntArray(w * h) { 0xFF808080.toInt() }
        // Dark vertical stroke in center surrounded by light background.
        for (y in 0 until h) {
            pixels[y * w + 2] = 0xFF202020.toInt()
        }
        // Extreme white pixel inside dark neighborhood to test upper clamp.
        pixels[2 * w + 2] = 0xFFFFFFFF.toInt()

        PaddleOcrV6SmallEngine.sharpenUpscaledPixels(pixels, w, h, amount = 0.55f)

        val sharpenedCenter = pixels[2 * w + 2] and 0xFF
        val sharpenedEdge = pixels[1 * w + 2] and 0xFF
        sharpenedCenter shouldBe 255
        (sharpenedEdge < 0x20) shouldBe true
        (pixels[0] == 0xFF808080.toInt()) shouldBe true
    }

    @Test
    fun `sharpenUpscaledPixels leaves uniform regions and tiny buffers unchanged`() {
        val uniform = IntArray(9) { 0xFFAABBCC.toInt() }
        PaddleOcrV6SmallEngine.sharpenUpscaledPixels(uniform, 3, 3, amount = 0.55f)
        uniform.all { it == 0xFFAABBCC.toInt() } shouldBe true

        val tiny = intArrayOf(0xFF102030.toInt(), 0xFF405060.toInt())
        PaddleOcrV6SmallEngine.sharpenUpscaledPixels(tiny, 2, 1, amount = 0.55f)
        tiny.toList() shouldBe listOf(0xFF102030.toInt(), 0xFF405060.toInt())
    }
}
