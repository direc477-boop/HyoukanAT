package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.engines.inpainting.PushPullGradient
import eu.kanade.translation.engines.translator.ProviderRequestGovernor
import eu.kanade.translation.engines.translator.ProviderRequestKey
import eu.kanade.translation.engines.vision.webtoon.WebtoonSlidingDetector
import eu.kanade.translation.model.Detection
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PaddleWebtoonAndUniformFillTest {

    private fun det(label: Int, x1: Int, y1: Int, x2: Int, y2: Int) = Detection(
        bbox = intArrayOf(x1, y1, x2, y2),
        score = 0.9f,
        label = label,
        className = if (label == 0) {
            "bubble"
        } else if (label == 1) {
            "text_bubble"
        } else {
            "text_free"
        },
    )

    @Test
    fun `selectOccupiedWebtoonWindows and selectWindowsForRegions skip empty artwork tiles`() {
        // 720x4500 tall webtoon produces ~6 sliding windows; a single bubble near y=1100..1300
        // should only activate the 1-2 intersecting windows instead of all 6.
        val allWindows = WebtoonSlidingDetector.calculateWindows(720, 4500)
        val singleBubble = listOf(det(0, 120, 1150, 480, 1320))

        val detWindows = PaddlePageOcrCoordinator.selectOccupiedWebtoonWindows(720, 4500, singleBubble)
        val segWindows = WebtoonSlidingDetector.selectWindowsForRegions(720, 4500, singleBubble.map { it.bbox })

        (allWindows.size >= 5) shouldBe true
        (detWindows.size in 1..2) shouldBe true
        segWindows shouldBe detWindows
    }

    @Test
    fun `dedupeProjectedLines keeps higher score on overlapping seam lines`() {
        val lines = listOf(
            TextLine(intArrayOf(100, 900, 300, 930), meanScore = 0.72f),
            TextLine(intArrayOf(102, 901, 298, 929), meanScore = 0.91f),
            TextLine(intArrayOf(100, 1500, 320, 1530), meanScore = 0.85f),
        )
        val deduped = PaddlePageOcrCoordinator.dedupeProjectedLines(lines)
        deduped shouldHaveSize 2
        deduped[0].meanScore shouldBe 0.91f
        deduped[1].meanScore shouldBe 0.85f
    }

    @Test
    fun `shouldRetryCropLineDetection flags empty or merged horizontal multi-line boxes`() {
        val bubble = intArrayOf(100, 100, 360, 260) // 260x160 horizontal multi-line bubble

        // Empty full-page det -> retry on crop
        PaddlePageOcrCoordinator.shouldRetryCropLineDetection(emptyList(), bubble, isVerticalBubble = false) shouldBe true

        // Single huge merged box spanning most of the bubble -> retry on crop
        val mergedSingle = listOf(TextLine(intArrayOf(10, 12, 240, 140), 0.8f))
        PaddlePageOcrCoordinator.shouldRetryCropLineDetection(mergedSingle, bubble, isVerticalBubble = false) shouldBe true

        // Already cleanly split into 3 lines -> no retry needed
        val cleanThree = listOf(
            TextLine(intArrayOf(10, 10, 240, 40), 0.9f),
            TextLine(intArrayOf(10, 50, 240, 80), 0.9f),
            TextLine(intArrayOf(10, 90, 240, 120), 0.9f),
        )
        PaddlePageOcrCoordinator.shouldRetryCropLineDetection(cleanThree, bubble, isVerticalBubble = false) shouldBe false

        // Single crisp short line (e.g. "THAT'S TRUE.") inside compact bubble -> no retry needed
        val compactBubble = intArrayOf(100, 100, 260, 136)
        val singleShort = listOf(TextLine(intArrayOf(5, 5, 150, 30), 0.9f))
        PaddlePageOcrCoordinator.shouldRetryCropLineDetection(singleShort, compactBubble, isVerticalBubble = false) shouldBe false
    }

    @Test
    fun `detectUniformRingFillColor matches flat black and rejects textured artwork`() {
        val w = 64
        val h = 64
        val mask = ByteArray(w * h)
        for (y in 20 until 44) {
            for (x in 16 until 48) {
                mask[y * w + x] = 1
            }
        }

        // Pure flat black background with slight JPEG noise (+/-2) -> fast-fill color returned
        val flatBlack = IntArray(w * h) { idx ->
            val v = idx % 3
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val detected = PushPullGradient.detectUniformRingFillColor(flatBlack, w, h, mask)
        (detected != null) shouldBe true
        ((detected!! ushr 16) and 0xFF <= 2) shouldBe true

        // Screentone / checkerboard artwork surrounding mask -> must return null (use neural!)
        val screentone = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val v = if ((x + y) % 2 == 0) 240 else 40
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        PushPullGradient.detectUniformRingFillColor(screentone, w, h, mask).shouldBeNull()
    }

    @Test
    fun `google default policy paces batches and Patreon footers are filtered on label 2 only`() {
        val googlePolicy = ProviderRequestGovernor.defaultPolicy(ProviderRequestKey("google"))
        (googlePolicy.minimumSpacingMs >= 300L) shouldBe true
        (googlePolicy.requestsPerMinute >= 80) shouldBe true
        (googlePolicy.maxForegroundWaitMs >= 30_000L) shouldBe true

        ScanlatorWatermarkFilter.isScanlatorWatermark(
            "THIS PAGE MAY BE DISTRIBUTED FREELY AS LONG AS CREDIT IS GIVEN",
            label = 2,
        ) shouldBe true
        ScanlatorWatermarkFilter.isScanlatorWatermark(
            "DO NOT REUPLOAD ON AGGREGATOR SITES",
            label = 2,
        ) shouldBe true
        // Speech bubble (label == 1) is NEVER filtered
        ScanlatorWatermarkFilter.isScanlatorWatermark(
            "THIS PAGE MAY BE DISTRIBUTED FREELY",
            label = 1,
        ) shouldBe false
    }
}
