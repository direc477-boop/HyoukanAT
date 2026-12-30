package eu.kanade.translation.engines.translator.providers

import eu.kanade.translation.model.TextTranslatorLanguage
import eu.kanade.translation.model.TranslationBlock
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.Base64

class MicrosoftTranslatorApiTest {

    @Test
    fun `maps target and source language codes accurately`() {
        MicrosoftTranslatorApi.toMicrosoftTargetLang(TextTranslatorLanguage.SPANISH_CASTILIAN) shouldBe "es"
        MicrosoftTranslatorApi.toMicrosoftTargetLang(TextTranslatorLanguage.CHINESESIM) shouldBe "zh-Hans"
        MicrosoftTranslatorApi.toMicrosoftTargetLang(TextTranslatorLanguage.CHINESETRAD) shouldBe "zh-Hant"
        MicrosoftTranslatorApi.toMicrosoftTargetLang(TextTranslatorLanguage.NORWEGIAN) shouldBe "nb"
        MicrosoftTranslatorApi.toMicrosoftTargetLang(TextTranslatorLanguage.TAGALOG) shouldBe "fil"

        MicrosoftTranslatorApi.toMicrosoftSourceLang("ja") shouldBe "ja"
        MicrosoftTranslatorApi.toMicrosoftSourceLang("ko") shouldBe "ko"
        MicrosoftTranslatorApi.toMicrosoftSourceLang("zh") shouldBe null
        MicrosoftTranslatorApi.toMicrosoftSourceLang("zh-TW") shouldBe "zh-Hant"
        MicrosoftTranslatorApi.toMicrosoftSourceLang("zh-CN") shouldBe "zh-Hans"
    }

    @Test
    fun `builds translate URL with optional source language`() {
        MicrosoftTranslatorApi.buildTranslateUrl(
            baseUrl = MicrosoftTranslatorApi.AZURE_BASE_URL,
            sourceLang = "ja",
            targetLang = "es",
        ) shouldBe "https://api.cognitive.microsofttranslator.com/translate?api-version=3.0&to=es&from=ja"

        MicrosoftTranslatorApi.buildEdgeTranslateUrl(
            sourceLang = "ja",
            targetLang = "es",
        ) shouldBe "https://edge.microsoft.com/translate/translatetext?to=es&isEnterpriseClient=false&from=ja"

        MicrosoftTranslatorApi.buildEdgeTranslateUrl(
            sourceLang = null,
            targetLang = "zh-Hans",
        ) shouldBe "https://edge.microsoft.com/translate/translatetext?to=zh-Hans&isEnterpriseClient=false"

        MicrosoftTranslatorApi.buildEdgeBatchJson(listOf("Hola", "Mundo")) shouldBe """["Hola","Mundo"]"""
    }

    @Test
    fun `parses valid v3 response and rejects count mismatch or invalid JSON`() {
        val body = """[{"translations":[{"text":"Hola","to":"es"}]},{"translations":[{"text":"Mundo","to":"es"}]}]"""
        MicrosoftTranslatorApi.parseTranslationsResponse(body, 2) shouldBe listOf("Hola", "Mundo")
        MicrosoftTranslatorApi.parseTranslationsResponse(body, 3) shouldBe null
        MicrosoftTranslatorApi.parseTranslationsResponse("not-json", 1) shouldBe null
    }

    @Test
    fun `chunks indexed texts by max items and max chars`() {
        val block = TranslationBlock(
            text = "a",
            width = 10f,
            height = 10f,
            x = 0f,
            y = 0f,
            symHeight = 10f,
            symWidth = 10f,
            angle = 0f,
        )
        val items = List(5) { block to "12345" }

        val byItems = MicrosoftTranslatorApi.chunkIndexedTexts(items, maxItems = 2, maxChars = 100)
        byItems shouldHaveSize 3
        byItems[0] shouldHaveSize 2
        byItems[1] shouldHaveSize 2
        byItems[2] shouldHaveSize 1

        val byChars = MicrosoftTranslatorApi.chunkIndexedTexts(items, maxItems = 50, maxChars = 10)
        byChars shouldHaveSize 3
    }

    @Test
    fun `extracts JWT expiry claim in milliseconds`() {
        val header = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"HS256"}""".toByteArray())
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"exp":1800000000}""".toByteArray())
        val jwt = "$header.$payload.sig"

        MicrosoftTranslatorApi.parseJwtExpiryMillis(jwt) shouldBe 1_800_000_000_000L
        MicrosoftTranslatorApi.parseJwtExpiryMillis("invalid") shouldBe null
    }
}
