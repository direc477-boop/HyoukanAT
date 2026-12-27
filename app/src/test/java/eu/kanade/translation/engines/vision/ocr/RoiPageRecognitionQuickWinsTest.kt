package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.engines.inpainting.InpaintingMode
import eu.kanade.translation.engines.runtime.onnx.HardwareDiscoveryEngine
import eu.kanade.translation.model.Detection
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.OcrModel

class RoiPageRecognitionQuickWinsTest {

    private fun det(label: Int) = Detection(
        bbox = intArrayOf(0, 0, 100, 100),
        score = 0.9f,
        label = label,
        className = when (label) {
            0 -> "bubble"
            1 -> "text_bubble"
            else -> "text_free"
        },
    )

    @Test
    fun `shouldRunBubbleSegmenter skips when no text detections exist`() {
        RoiPageRecognitionEngine.shouldRunBubbleSegmenter(
            bubbles = emptyList(),
            textDetections = emptyList(),
        ) shouldBe false

        // Even if YOLO found an empty bubble art shape, 0 text blocks means masks are unused.
        RoiPageRecognitionEngine.shouldRunBubbleSegmenter(
            bubbles = listOf(det(0)),
            textDetections = emptyList(),
        ) shouldBe false
    }

    @Test
    fun `shouldRunBubbleSegmenter skips pure free-text pages with no bubbles`() {
        RoiPageRecognitionEngine.shouldRunBubbleSegmenter(
            bubbles = emptyList(),
            textDetections = listOf(det(2), det(2)),
        ) shouldBe false
    }

    @Test
    fun `shouldRunBubbleSegmenter runs when bubbles or bubble-text exist`() {
        RoiPageRecognitionEngine.shouldRunBubbleSegmenter(
            bubbles = listOf(det(0)),
            textDetections = listOf(det(1)),
        ) shouldBe true

        RoiPageRecognitionEngine.shouldRunBubbleSegmenter(
            bubbles = listOf(det(0)),
            textDetections = listOf(det(2)),
        ) shouldBe true

        // Conservative: if detector found label=1 (bubble text) without label=0, keep segmenter.
        RoiPageRecognitionEngine.shouldRunBubbleSegmenter(
            bubbles = emptyList(),
            textDetections = listOf(det(1)),
        ) shouldBe true
    }

    @Test
    fun `shouldLoadPaddleDetForInpainting skips in FAST mode for non-Paddle OCR engines`() {
        RoiPageRecognitionEngine.shouldLoadPaddleDetForInpainting(
            OcrModel.MLKIT,
            InpaintingMode.FAST,
        ) shouldBe false
        RoiPageRecognitionEngine.shouldLoadPaddleDetForInpainting(
            OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL,
            InpaintingMode.FAST,
        ) shouldBe false

        RoiPageRecognitionEngine.shouldLoadPaddleDetForInpainting(
            OcrModel.MLKIT,
            InpaintingMode.BALANCE,
        ) shouldBe true
        RoiPageRecognitionEngine.shouldLoadPaddleDetForInpainting(
            OcrModel.MLKIT,
            InpaintingMode.QUALITY,
        ) shouldBe true
        RoiPageRecognitionEngine.shouldLoadPaddleDetForInpainting(
            OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL,
            InpaintingMode.BALANCE,
        ) shouldBe true

        // PaddleOCR loads paddleDet in its own OCR initialization branch.
        RoiPageRecognitionEngine.shouldLoadPaddleDetForInpainting(
            OcrModel.PADDLEOCR_V6_SMALL,
            InpaintingMode.BALANCE,
        ) shouldBe false
    }

    @Test
    fun `resolveBubbleSegmenterRoute demotes QNN GPU to CPU but preserves HTP and null`() {
        RoiPageRecognitionEngine.resolveBubbleSegmenterRoute(
            HardwareDiscoveryEngine.HardwareRoute.QUALCOMM_QNN_GPU,
        ) shouldBe HardwareDiscoveryEngine.HardwareRoute.CPU_XNNPACK

        RoiPageRecognitionEngine.resolveBubbleSegmenterRoute(
            HardwareDiscoveryEngine.HardwareRoute.QUALCOMM_QNN_HTP,
        ) shouldBe HardwareDiscoveryEngine.HardwareRoute.QUALCOMM_QNN_HTP

        RoiPageRecognitionEngine.resolveBubbleSegmenterRoute(
            HardwareDiscoveryEngine.HardwareRoute.CPU_XNNPACK,
        ) shouldBe HardwareDiscoveryEngine.HardwareRoute.CPU_XNNPACK

        RoiPageRecognitionEngine.resolveBubbleSegmenterRoute(null) shouldBe null
    }
}
