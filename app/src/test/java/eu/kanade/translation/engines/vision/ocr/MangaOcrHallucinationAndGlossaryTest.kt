package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.engines.translator.providers.OcrArtifactSanitizer
import eu.kanade.translation.engines.translator.providers.TranslationGlossary
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class MangaOcrHallucinationAndGlossaryTest {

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
