package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.engines.translator.providers.OcrArtifactSanitizer
import eu.kanade.translation.engines.translator.providers.TranslationGlossary
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class MangaOcrHallucinationAndGlossaryTest {

    @Test
    fun `detects autoregressive repetition loops and excessive punctuation`() {
        MangaOcrHallucinationDetector.isLikelyHallucination("宇宙人の宇宙人の宇宙人の宇宙人の") shouldBe true
        MangaOcrHallucinationDetector.isLikelyHallucination("ということもいいやないということもいいやないということもいいやない") shouldBe true
        MangaOcrHallucinationDetector.isLikelyHallucination("\u2026".repeat(12)) shouldBe true
        MangaOcrHallucinationDetector.isLikelyHallucination(".".repeat(15)) shouldBe true

        // Normal dialogue and short SFX must never be flagged.
        MangaOcrHallucinationDetector.isLikelyHallucination("初めての体験です。") shouldBe false
        MangaOcrHallucinationDetector.isLikelyHallucination("ドキドキ") shouldBe false
    }

    @Test
    fun `prefers PaddleOCR only for extreme aspect-ratio free-text regions`() {
        MangaOcrHallucinationDetector.shouldPreferPaddleForRegion(161f, 898f, label = 2) shouldBe true
        MangaOcrHallucinationDetector.shouldPreferPaddleForRegion(701f, 113f, label = 2) shouldBe true

        // Keep speech bubbles (label 1) and compact free-text on MangaOCR.
        MangaOcrHallucinationDetector.shouldPreferPaddleForRegion(161f, 898f, label = 1) shouldBe false
        MangaOcrHallucinationDetector.shouldPreferPaddleForRegion(180f, 220f, label = 2) shouldBe false
    }

    @Test
    fun `collapses extreme single-character runs while preserving short emphasis`() {
        OcrArtifactSanitizer.sanitize("OTRO DÍA AAAAAAAAAAAAAAAAAAAA") shouldBe "OTRO DÍA AAAAAA"
        OcrArtifactSanitizer.sanitize("NOOOO!") shouldBe "NOOOO!"
    }

    @Test
    fun `translation glossary applies built-in defaults and user overrides`() {
        TranslationGlossary.applyPreTranslation("她是扶他那里") shouldBe "她是futanari"

        val custom = """
            # comment line
            扶他那里=chica futa
            センパイ=Senpai
            hero=protagonista
        """.trimIndent()
        TranslationGlossary.applyPreTranslation("センパイ、扶他那里", custom) shouldBe "Senpai、chica futa"
        TranslationGlossary.applyPostTranslation("The hero arrived.", custom) shouldBe "The protagonista arrived."
    }
}
