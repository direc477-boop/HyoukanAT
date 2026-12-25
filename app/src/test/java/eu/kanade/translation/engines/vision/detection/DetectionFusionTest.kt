package eu.kanade.translation.engines.vision.detection

import eu.kanade.translation.engines.runtime.onnx.HardwareDiscoveryEngine.HardwareRoute
import eu.kanade.translation.engines.vision.ocr.RoiPageRecognitionEngine
import eu.kanade.translation.engines.vision.ocr.TextLine
import eu.kanade.translation.model.BubbleMaskRle
import eu.kanade.translation.model.Detection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DetectionFusionTest {

    @Test
    fun `resolvePageTextDetectorRoute demotes QNN GPU to CPU but preserves HTP and null`() {
        assertEquals(
            HardwareRoute.CPU_XNNPACK,
            RoiPageRecognitionEngine.resolvePageTextDetectorRoute(HardwareRoute.QUALCOMM_QNN_GPU),
        )
        assertEquals(
            HardwareRoute.QUALCOMM_QNN_HTP,
            RoiPageRecognitionEngine.resolvePageTextDetectorRoute(HardwareRoute.QUALCOMM_QNN_HTP),
        )
        assertEquals(
            HardwareRoute.CPU_XNNPACK,
            RoiPageRecognitionEngine.resolvePageTextDetectorRoute(HardwareRoute.CPU_XNNPACK),
        )
        assertEquals(null, RoiPageRecognitionEngine.resolvePageTextDetectorRoute(null))
    }

    @Test
    fun `shouldRunBubbleSegmenterForFusion triggers NPU rescue when text detections are sparse`() {
        assertTrue(
            RoiPageRecognitionEngine.shouldRunBubbleSegmenterForFusion(
                bubbles = emptyList(),
                textDetections = emptyList(),
                isFastNpuSegmenter = true,
            ),
        )
        assertFalse(
            RoiPageRecognitionEngine.shouldRunBubbleSegmenterForFusion(
                bubbles = emptyList(),
                textDetections = emptyList(),
                isFastNpuSegmenter = false,
            ),
        )
        val threeFreeTexts = List(3) { i ->
            Detection(intArrayOf(i * 10, 0, i * 10 + 8, 20), label = 2, score = 0.8f, className = "text_free")
        }
        assertFalse(
            RoiPageRecognitionEngine.shouldRunBubbleSegmenterForFusion(
                bubbles = emptyList(),
                textDetections = threeFreeTexts,
                isFastNpuSegmenter = true,
            ),
        )
    }

    @Test
    fun `fuse rescues missed bubble mask using overlapping paddleLines`() {
        val mask = BubbleMaskRle(
            width = 800,
            height = 1200,
            bounds = listOf(100, 100, 260, 260),
            runs = emptyList(),
            score = 0.85f,
        )
        val lines = listOf(
            TextLine(intArrayOf(120, 130, 240, 155), meanScore = 0.88f),
            TextLine(intArrayOf(125, 165, 235, 190), meanScore = 0.84f),
        )

        val fused = DetectionFusion.fuse(
            rtDetrDetections = emptyList(),
            bubbleMasks = listOf(mask),
            paddleLines = lines,
            imgWidth = 800,
            imgHeight = 1200,
        )

        val bubbles = fused.filter { it.label == 0 }
        val texts = fused.filter { it.label == 1 }
        assertEquals(1, bubbles.size)
        assertEquals(1, texts.size)
        assertEquals("text_bubble_fused", texts.first().className)
        assertTrue(texts.first().left <= 120 && texts.first().right >= 240)
    }

    @Test
    fun `fuse rescues orphan RT-DETR label-0 bubble without duplicating covered text`() {
        val rtDetr = listOf(
            Detection(intArrayOf(50, 50, 200, 200), label = 0, score = 0.9f, className = "bubble"),
            Detection(intArrayOf(300, 50, 450, 200), label = 0, score = 0.9f, className = "bubble"),
            Detection(intArrayOf(315, 70, 435, 180), label = 1, score = 0.85f, className = "text_bubble"),
        )
        val lines = listOf(
            TextLine(intArrayOf(70, 80, 180, 105), meanScore = 0.80f),
            TextLine(intArrayOf(320, 80, 430, 110), meanScore = 0.82f),
        )

        val fused = DetectionFusion.fuse(
            rtDetrDetections = rtDetr,
            bubbleMasks = emptyList(),
            paddleLines = lines,
            imgWidth = 800,
            imgHeight = 1200,
        )

        val textDets = fused.filter { it.label == 1 || it.label == 2 }
        assertEquals(2, textDets.size)
        assertEquals(1, textDets.count { it.className == "text_bubble_fused" })
    }

    @Test
    fun `fuse clusters uncovered multi-line paddleLines and filters noise`() {
        val lines = listOf(
            // Cluster of 2 horizontal lines
            TextLine(intArrayOf(100, 400, 250, 425), meanScore = 0.82f),
            TextLine(intArrayOf(110, 432, 240, 457), meanScore = 0.79f),
            // Tiny single-line noise (area < 450)
            TextLine(intArrayOf(10, 10, 25, 22), meanScore = 0.75f),
            // Huge box (>45% of 800x1200)
            TextLine(intArrayOf(10, 500, 750, 1150), meanScore = 0.85f),
        )

        val fused = DetectionFusion.fuse(
            rtDetrDetections = emptyList(),
            bubbleMasks = emptyList(),
            paddleLines = lines,
            imgWidth = 800,
            imgHeight = 1200,
        )

        assertEquals(1, fused.size)
        assertEquals(2, fused.first().label)
        assertEquals("text_free_fused", fused.first().className)
        assertTrue(fused.first().top <= 400 && fused.first().bottom >= 457)
    }

    @Test
    fun `fuse never merges paddleLines across different panels`() {
        val panels = listOf(
            floatArrayOf(0f, 0f, 800f, 500f),
            floatArrayOf(0f, 510f, 800f, 1200f),
        )
        // Two vertical lines that are very close vertically (dy = 16) across a panel boundary
        val lines = listOf(
            TextLine(intArrayOf(100, 350, 128, 495), meanScore = 0.85f),
            TextLine(intArrayOf(100, 511, 128, 660), meanScore = 0.85f),
        )

        val fused = DetectionFusion.fuse(
            rtDetrDetections = emptyList(),
            bubbleMasks = emptyList(),
            paddleLines = lines,
            imgWidth = 800,
            imgHeight = 1200,
            panels = panels,
        )

        assertEquals(2, fused.size)
        assertTrue(fused.all { it.className == "text_free_fused" })
    }

    @Test
    fun `fuse never merges paddleLines across different bubbles and filters short SFX`() {
        val rtDetr = listOf(
            Detection(intArrayOf(50, 50, 180, 200), label = 0, score = 0.9f, className = "bubble"),
            Detection(intArrayOf(190, 50, 320, 200), label = 0, score = 0.9f, className = "bubble"),
        )
        val lines = listOf(
            TextLine(intArrayOf(70, 70, 160, 180), meanScore = 0.85f),
            TextLine(intArrayOf(200, 70, 290, 180), meanScore = 0.85f),
            // Short isolated SFX outside any bubble (area=1200 < 2400, aspect=1.33 < 2.2)
            TextLine(intArrayOf(500, 500, 540, 530), meanScore = 0.85f),
        )

        val fused = DetectionFusion.fuse(
            rtDetrDetections = rtDetr,
            bubbleMasks = emptyList(),
            paddleLines = lines,
            imgWidth = 800,
            imgHeight = 1200,
        )

        val texts = fused.filter { it.label == 1 || it.label == 2 }
        assertEquals(2, texts.size)
        assertTrue(texts.all { it.className == "text_bubble_fused" })
    }

    @Test
    fun `resolveEffectiveReadingOrderRtl auto-detects Japanese script on untagged English-configured title`() {
        assertTrue(
            RoiPageRecognitionEngine.resolveEffectiveReadingOrderRtl(
                pref = tachiyomi.domain.translation.TranslationReadingOrder.AUTO,
                configuredLanguage = eu.kanade.translation.model.TextRecognizerLanguage.ENGLISH,
                recognizedTexts = listOf("この屋敷の主人です", "私はイセン・フォン・ネロモ"),
            ),
        )
        assertFalse(
            RoiPageRecognitionEngine.resolveEffectiveReadingOrderRtl(
                pref = tachiyomi.domain.translation.TranslationReadingOrder.AUTO,
                configuredLanguage = eu.kanade.translation.model.TextRecognizerLanguage.JAPANESE,
                recognizedTexts = listOf("HEY SWEETIE REMEMBER DONNA", "OH YES I WANT TO HELP"),
            ),
        )
        assertFalse(
            RoiPageRecognitionEngine.resolveEffectiveReadingOrderRtl(
                pref = tachiyomi.domain.translation.TranslationReadingOrder.LTR_COMIC,
                configuredLanguage = eu.kanade.translation.model.TextRecognizerLanguage.ENGLISH,
                recognizedTexts = listOf("この屋敷の主人です"),
            ),
        )
    }

    @Test
    fun `fuse splits oversized free-text mega-box into distinct paragraphs and rescues short dark-page dialogue`() {
        val megaBox = Detection(
            bbox = intArrayOf(64, 983, 734, 1666),
            label = 2,
            score = 0.84f,
            className = "text_free",
        )
        val lines = listOf(
            // Short single-line quote "Please..." (85x18 = 1530 px^2, aspect 4.72)
            TextLine(intArrayOf(355, 420, 440, 438), meanScore = 0.58f),
            // Paragraph 1 inside megaBox
            TextLine(intArrayOf(110, 1150, 690, 1166), meanScore = 0.80f),
            TextLine(intArrayOf(115, 1169, 685, 1185), meanScore = 0.82f),
            // Paragraph 2 inside megaBox (separated by 35px blank gap)
            TextLine(intArrayOf(110, 1220, 690, 1236), meanScore = 0.81f),
            TextLine(intArrayOf(112, 1239, 688, 1255), meanScore = 0.79f),
        )

        val fused = DetectionFusion.fuse(
            rtDetrDetections = listOf(megaBox),
            bubbleMasks = emptyList(),
            paddleLines = lines,
            imgWidth = 800,
            imgHeight = 1701,
            isDarkPage = true,
        )

        assertFalse(fused.contains(megaBox), "Oversized multi-paragraph mega-box should be split")
        assertEquals(3, fused.size)
        assertTrue(fused.any { it.top <= 420 && it.bottom >= 438 }, "Short dialogue quote should be rescued")
    }
}
