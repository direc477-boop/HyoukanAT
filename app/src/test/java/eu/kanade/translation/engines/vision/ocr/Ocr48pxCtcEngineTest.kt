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
}
