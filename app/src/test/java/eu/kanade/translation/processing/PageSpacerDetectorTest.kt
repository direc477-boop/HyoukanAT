package eu.kanade.translation.processing

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PageSpacerDetectorTest {

    @Test
    fun `spacer geometry matches wide thin dividers and rejects normal pages`() {
        PageSpacerDetector.isSpacerGeometry(1125, 100) shouldBe true
        PageSpacerDetector.isSpacerGeometry(1080, 120) shouldBe true
        PageSpacerDetector.isSpacerGeometry(800, 502) shouldBe false
        PageSpacerDetector.isSpacerGeometry(800, 1701) shouldBe false
        PageSpacerDetector.isSpacerGeometry(100, 100) shouldBe false
    }

    @Test
    fun `uniform opaque white and black grids match while transparent mocks and inked banners do not`() {
        val white = IntArray(256) { 0xFFFFFFFF.toInt() }
        val black = IntArray(256) { 0xFF050505.toInt() }
        val jpegNoisyWhite = IntArray(256) { idx ->
            val v = 250 + (idx % 5)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val transparentMock = IntArray(256) { 0 }
        val inkedBanner = IntArray(256) { idx ->
            if (idx in 90..130) 0xFF101010.toInt() else 0xFFFFFFFF.toInt()
        }

        PageSpacerDetector.isUniformPixelGrid(white) shouldBe true
        PageSpacerDetector.isUniformPixelGrid(black) shouldBe true
        PageSpacerDetector.isUniformPixelGrid(jpegNoisyWhite) shouldBe true
        PageSpacerDetector.isUniformPixelGrid(transparentMock) shouldBe false
        PageSpacerDetector.isUniformPixelGrid(inkedBanner) shouldBe false
    }
}
