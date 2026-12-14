package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.model.TextRecognizerLanguage
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class OcrTextFilterTest {

    @Test
    fun `isUsable returns true for text with at least one letter`() {
        OcrTextFilter.isUsable("abc") shouldBe true
    }

    @Test
    fun `isUsable returns false for pure numbers`() {
        OcrTextFilter.isUsable("123") shouldBe false
    }

    @Test
    fun `isUsable returns false for fullwidth digits`() {
        OcrTextFilter.isUsable("０１２") shouldBe false
    }

    @Test
    fun `isUsable returns true for CJK character`() {
        OcrTextFilter.isUsable("え") shouldBe true
    }

    @Test
    fun `isUsable returns true for alphanumeric mix`() {
        OcrTextFilter.isUsable("A1") shouldBe true
    }

    @Test
    fun `pickUsable prefers the usable text over unusable`() {
        OcrTextFilter.pickUsable("hello", "123") shouldBe "hello"
    }

    @Test
    fun `pickUsable picks the usable one regardless of order`() {
        OcrTextFilter.pickUsable("123", "hello") shouldBe "hello"
    }

    @Test
    fun `pickUsable picks the longer of two usable texts`() {
        OcrTextFilter.pickUsable("hi", "hello") shouldBe "hello"
    }

    @Test
    fun `pickUsable returns empty when neither is usable`() {
        OcrTextFilter.pickUsable("123", "456") shouldBe ""
    }

    @Test
    fun `normalizeRecognizedText inserts missing space after Latin punctuation without breaking numbers or CJK`() {
        OcrTextFilter.normalizeRecognizedText(
            "  That's a violation,si!Look at 12:30   and 1,000 NimbleTail:TheGolden  ",
            TextRecognizerLanguage.ENGLISH,
        ) shouldBe "That's a violation, si! Look at 12:30 and 1,000 NimbleTail: TheGolden"

        // Must preserve Mr., U.S., and ellipsis without inserting spaces after periods.
        OcrTextFilter.normalizeRecognizedText(
            "Mr.Smith U.S. wait...no",
            TextRecognizerLanguage.ENGLISH,
        ) shouldBe "Mr.Smith U.S. wait...no"

        // CJK skips Latin punctuation spacing normalization.
        OcrTextFilter.normalizeRecognizedText(
            " こんにちは、世界 ",
            TextRecognizerLanguage.JAPANESE,
        ) shouldBe "こんにちは、世界"
    }

    @Test
    fun `normalizeRecognizedText cleans stray ML Kit pipes backslashes and common ALL-CAPS YOU_E typo`() {
        OcrTextFilter.normalizeRecognizedText(
            "|AAAAA AAAAA |AAAAA AAAAA",
            TextRecognizerLanguage.ENGLISH,
        ) shouldBe "AAAAA AAAAA AAAAA AAAAA"

        OcrTextFilter.normalizeRecognizedText(
            "SAYAKO |IS GOING TO HELP. What kind of \\job do you do?",
            TextRecognizerLanguage.ENGLISH,
        ) shouldBe "SAYAKO IS GOING TO HELP. What kind of job do you do?"

        OcrTextFilter.normalizeRecognizedText(
            "YOU'E SIMPLY AMAZING!",
            TextRecognizerLanguage.ENGLISH,
        ) shouldBe "YOU'RE SIMPLY AMAZING!"

        OcrTextFilter.normalizeRecognizedText(
            "YOu'RE CRAZY! OVER YOu!",
            TextRecognizerLanguage.ENGLISH,
        ) shouldBe "YOU'RE CRAZY! OVER YOU!"

        OcrTextFilter.normalizeRecognizedText(
            "THERE YOU GO MRS, RACHEL- YOUR VITAMINS..",
            TextRecognizerLanguage.ENGLISH,
        ) shouldBe "THERE YOU GO MRS. RACHEL- YOUR VITAMINS..."

        OcrTextFilter.normalizeRecognizedText(
            "PATREON, COM/INCASEART",
            TextRecognizerLanguage.ENGLISH,
        ) shouldBe "PATREON.COM/INCASEART"
    }
}
