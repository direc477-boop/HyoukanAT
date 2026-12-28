package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.model.TextRecognizerLanguage
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.OcrModel

class OcrModelCatalogTest {

    @Test
    fun `japanese defaults to charspot v2 small with nano ctc paddleocr and mlkit`() {
        OcrModelCatalog.entriesFor(TextRecognizerLanguage.JAPANESE).map { it.model } shouldBe listOf(
            OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL,
            OcrModel.MANGA_OCR_CHARSPOT_V2_NANO,
            OcrModel.OCR_48PX_CTC,
            OcrModel.PADDLEOCR_V6_SMALL,
            OcrModel.MLKIT,
        )
    }

    @Test
    fun `non japanese languages expose ctc as secondary option and do not support charspot`() {
        listOf(
            TextRecognizerLanguage.CHINESE,
            TextRecognizerLanguage.KOREAN,
            TextRecognizerLanguage.ENGLISH,
            TextRecognizerLanguage.SPANISH,
            TextRecognizerLanguage.PORTUGUESE,
            TextRecognizerLanguage.INDONESIAN,
            TextRecognizerLanguage.FRENCH,
            TextRecognizerLanguage.GERMAN,
            TextRecognizerLanguage.ITALIAN,
            TextRecognizerLanguage.VIETNAMESE,
            TextRecognizerLanguage.RUSSIAN,
        ).forEach { language ->
            val expected = when (language) {
                TextRecognizerLanguage.CHINESE -> listOf(
                    OcrModel.PADDLEOCR_V6_SMALL,
                    OcrModel.OCR_48PX_CTC,
                    OcrModel.MLKIT,
                )
                TextRecognizerLanguage.ENGLISH -> listOf(
                    OcrModel.MLKIT,
                    OcrModel.OCR_48PX_CTC,
                    OcrModel.PADDLEOCR_V6_SMALL,
                )
                else -> listOf(OcrModel.MLKIT, OcrModel.OCR_48PX_CTC)
            }
            OcrModelCatalog.entriesFor(language).map { it.model } shouldBe expected
        }
    }

    @Test
    fun `invalid selections coerce to language defaults`() {
        OcrModelCatalog.coerce(OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL, TextRecognizerLanguage.CHINESE) shouldBe OcrModel.PADDLEOCR_V6_SMALL
        OcrModelCatalog.coerce(
            OcrModel.PADDLEOCR_V6_SMALL,
            TextRecognizerLanguage.JAPANESE,
        ) shouldBe OcrModel.PADDLEOCR_V6_SMALL
        OcrModelCatalog.coerce(OcrModel.MLKIT, TextRecognizerLanguage.JAPANESE) shouldBe OcrModel.MLKIT
    }

    @Test
    fun `defaultFor picks CharSpot v2 Small for Japanese, PaddleOCR v6 for Chinese, and ML Kit otherwise`() {
        OcrModelCatalog.defaultFor(TextRecognizerLanguage.JAPANESE) shouldBe OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL
        OcrModelCatalog.defaultFor(TextRecognizerLanguage.CHINESE) shouldBe OcrModel.PADDLEOCR_V6_SMALL
        OcrModelCatalog.defaultFor(TextRecognizerLanguage.KOREAN) shouldBe OcrModel.MLKIT
        OcrModelCatalog.defaultFor(TextRecognizerLanguage.ENGLISH) shouldBe OcrModel.MLKIT
        // New Latin-script languages default to ML Kit too.
        OcrModelCatalog.defaultFor(TextRecognizerLanguage.SPANISH) shouldBe OcrModel.MLKIT
        OcrModelCatalog.defaultFor(TextRecognizerLanguage.PORTUGUESE) shouldBe OcrModel.MLKIT
        OcrModelCatalog.defaultFor(TextRecognizerLanguage.INDONESIAN) shouldBe OcrModel.MLKIT
        OcrModelCatalog.defaultFor(TextRecognizerLanguage.RUSSIAN) shouldBe OcrModel.MLKIT
    }

    @Test
    fun `isCompatible is false for CharSpot outside Japanese`() {
        OcrModelCatalog.isCompatible(OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL, TextRecognizerLanguage.JAPANESE) shouldBe true
        OcrModelCatalog.isCompatible(OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL, TextRecognizerLanguage.CHINESE) shouldBe false
        // ML Kit and PaddleOCR advertise no language restriction → compatible everywhere.
        OcrModelCatalog.isCompatible(OcrModel.MLKIT, TextRecognizerLanguage.KOREAN) shouldBe true
        OcrModelCatalog.isCompatible(OcrModel.PADDLEOCR_V6_SMALL, TextRecognizerLanguage.ENGLISH) shouldBe true
    }

    @Test
    fun `labelsFor maps each supported model to its display label`() {
        val labels = OcrModelCatalog.labelsFor(TextRecognizerLanguage.JAPANESE)

        labels[OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL] shouldBe "CharSpot v2 Small"
        labels[OcrModel.MANGA_OCR_CHARSPOT_V2_NANO] shouldBe "CharSpot v2 Nano"
        labels[OcrModel.PADDLEOCR_V6_SMALL] shouldBe "PaddleOCR v6 small"
        labels[OcrModel.MLKIT] shouldBe "ML Kit"
        // CharSpot must NOT appear for a non-Japanese language.
        OcrModelCatalog.labelsFor(TextRecognizerLanguage.CHINESE).containsKey(OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL) shouldBe false
        OcrModelCatalog.labelsFor(TextRecognizerLanguage.CHINESE).containsKey(OcrModel.MANGA_OCR_CHARSPOT_V2_NANO) shouldBe false
    }
}
