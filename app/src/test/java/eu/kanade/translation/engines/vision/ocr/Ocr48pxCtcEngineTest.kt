package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.model.TextRecognizerLanguage
import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.OcrModel

class Ocr48pxCtcEngineTest {

    @Test
    fun `computeTargetWidth rounds to multiple of 4 and clamps bounds`() {
        Ocr48pxCtcEngine.computeTargetWidth(100, 100) shouldBe 48
        Ocr48pxCtcEngine.computeTargetWidth(10, 100) shouldBe 32
        Ocr48pxCtcEngine.computeTargetWidth(4000, 48) shouldBe 1536
        Ocr48pxCtcEngine.computeTargetWidth(250, 96) shouldBe 128
    }

    @Test
    fun `decodeCtcLogits collapses blanks repeats and maps SP token`() {
        val alphabet = listOf("<BLK>", "あ", "い", "<SP>", "う", "<UNK>")
        val vocabSize = alphabet.size
        // Time steps: [あ, あ, <BLK>, あ, <SP>, い, <UNK>, う]
        val stepTokens = listOf(1, 1, 0, 1, 3, 2, 5, 4)
        val logits = FloatArray(stepTokens.size * vocabSize) { -10f }
        stepTokens.forEachIndexed { t, tokIdx ->
            logits[t * vocabSize + tokIdx] = 5f
        }

        val (text, conf) = Ocr48pxCtcEngine.decodeCtcLogits(
            logits = logits,
            timeSteps = stepTokens.size,
            vocabSize = vocabSize,
            alphabet = alphabet,
        )

        text shouldBe "ああ いう"
        conf shouldBeGreaterThan 0.9f
        conf shouldBeLessThanOrEqual 1.0f
    }

    @Test
    fun `OcrModelCatalog exposes both PaddleOCR v6 and OCR 48px CTC for CJK and English`() {
        for (lang in listOf(
            TextRecognizerLanguage.JAPANESE,
            TextRecognizerLanguage.CHINESE,
            TextRecognizerLanguage.ENGLISH,
        )) {
            val models = OcrModelCatalog.entriesFor(lang).map { it.model }
            models.contains(OcrModel.PADDLEOCR_V6_SMALL) shouldBe true
            models.contains(OcrModel.OCR_48PX_CTC) shouldBe true
        }
        OcrModelCatalog.isCompatible(OcrModel.OCR_48PX_CTC, TextRecognizerLanguage.KOREAN) shouldBe true
    }

    @Test
    fun `widthBucketFor snaps widths up to expected bucket ceiling`() {
        Ocr48pxCtcEngine.widthBucketFor(48) shouldBe 128
        Ocr48pxCtcEngine.widthBucketFor(128) shouldBe 128
        Ocr48pxCtcEngine.widthBucketFor(129) shouldBe 256
        Ocr48pxCtcEngine.widthBucketFor(512) shouldBe 512
        Ocr48pxCtcEngine.widthBucketFor(1400) shouldBe 1536
        Ocr48pxCtcEngine.widthBucketFor(2000) shouldBe 1536
    }

    @Test
    fun `applyMildUnsharpMask boosts edge contrast without changing flat areas`() {
        val flat = IntArray(4 * 4) { 0xFF808080.toInt() }
        Ocr48pxCtcEngine.applyMildUnsharpMask(flat, 4, 4) shouldBe flat

        val edge = IntArray(4 * 4) { idx ->
            val x = idx % 4
            if (x < 2) 0xFF202020.toInt() else 0xFFE0E0E0.toInt()
        }
        val sharpened = Ocr48pxCtcEngine.applyMildUnsharpMask(edge, 4, 4)
        val darkEdgeBefore = edge[1 * 4 + 1] and 0xFF
        val darkEdgeAfter = sharpened[1 * 4 + 1] and 0xFF
        (darkEdgeAfter < darkEdgeBefore) shouldBe true
    }

    @Test
    fun `liteRtWidthBucketFor selects smallest bucket covering width and clamps to max`() {
        val buckets = listOf(192, 384, 768, 1536)
        Ocr48pxCtcEngine.liteRtWidthBucketFor(32, buckets) shouldBe 192
        Ocr48pxCtcEngine.liteRtWidthBucketFor(192, buckets) shouldBe 192
        Ocr48pxCtcEngine.liteRtWidthBucketFor(196, buckets) shouldBe 384
        Ocr48pxCtcEngine.liteRtWidthBucketFor(768, buckets) shouldBe 768
        Ocr48pxCtcEngine.liteRtWidthBucketFor(900, buckets) shouldBe 1536
        Ocr48pxCtcEngine.liteRtWidthBucketFor(2000, buckets) shouldBe 1536
    }

    @Test
    fun `preprocessLiteRtNhwcBgr packs BGR normalized floats with right edge padding`() {
        // 2x1 image: pixel0 = RGB(255, 0, 0), pixel1 = RGB(0, 128, 255)
        val pixels = intArrayOf(
            0xFFFF0000.toInt(),
            0xFF0080FF.toInt(),
        )
        val out = FloatArray(1 * 4 * 3)
        Ocr48pxCtcEngine.preprocessLiteRtNhwcBgr(
            sharpenedPixels = pixels,
            targetWidth = 2,
            bucketWidth = 4,
            height = 1,
            outNhwc = out,
        )
        // Pixel 0 in BGR: B=0 (-1), G=0 (-1), R=255 (+1)
        out[0] shouldBe -1.0f
        out[1] shouldBe -1.0f
        out[2] shouldBe 1.0f
        // Pixel 1 in BGR: B=255 (+1), G=128 (~0.0039), R=0 (-1)
        out[3] shouldBe 1.0f
        out[5] shouldBe -1.0f
        // Pixels 2 and 3 repeat pixel 1 (edge padding)
        out[6] shouldBe out[3]
        out[7] shouldBe out[4]
        out[8] shouldBe out[5]
        out[9] shouldBe out[3]
        out[10] shouldBe out[4]
        out[11] shouldBe out[5]
    }

    @Test
    fun `computeOnnxPaddedWidth adds right margin rounded to 4 and clamped to MAX_WIDTH`() {
        Ocr48pxCtcEngine.computeOnnxPaddedWidth(48) shouldBe 72
        Ocr48pxCtcEngine.computeOnnxPaddedWidth(128) shouldBe 152
        Ocr48pxCtcEngine.computeOnnxPaddedWidth(1528) shouldBe 1536
        Ocr48pxCtcEngine.computeOnnxPaddedWidth(1536) shouldBe 1536
    }

    @Test
    fun `packOnnxNchwBgrWithRightPad writes BGR planes and repeats right edge pixel`() {
        val pixels = intArrayOf(
            0xFFFF0000.toInt(), // RGB(255, 0, 0) -> BGR(-1, -1, +1)
            0xFF0000FF.toInt(), // RGB(0, 0, 255) -> BGR(+1, -1, -1)
        )
        val buf = java.nio.FloatBuffer.allocate(3 * 1 * 4)
        Ocr48pxCtcEngine.packOnnxNchwBgrWithRightPad(
            sharpenedPixels = pixels,
            targetWidth = 2,
            paddedWidth = 4,
            height = 1,
            outNchw = buf,
        )
        // B plane: [-1, +1, +1, +1]
        buf.get(0) shouldBe -1.0f
        buf.get(1) shouldBe 1.0f
        buf.get(2) shouldBe 1.0f
        buf.get(3) shouldBe 1.0f
        // G plane: [-1, -1, -1, -1]
        buf.get(4) shouldBe -1.0f
        buf.get(5) shouldBe -1.0f
        buf.get(6) shouldBe -1.0f
        buf.get(7) shouldBe -1.0f
        // R plane: [+1, -1, -1, -1]
        buf.get(8) shouldBe 1.0f
        buf.get(9) shouldBe -1.0f
        buf.get(10) shouldBe -1.0f
        buf.get(11) shouldBe -1.0f
    }
}
