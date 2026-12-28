package eu.kanade.translation.engines.translator.providers

import eu.kanade.translation.engines.translator.ProviderQuotaPolicy
import eu.kanade.translation.engines.translator.ProviderRequestGovernor
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.TextTranslatorLanguage
import eu.kanade.translation.model.TranslationBlock
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test

class ScriptLanguageDetectorTest {

    @Test
    fun `keeps configured language when script matches or signal is weak`() {
        ScriptLanguageDetector.resolveSourceLanguage(
            TextRecognizerLanguage.ENGLISH,
            listOf("LOOK AT HOW MUCH LOVE HE HAS GIVEN YOU!"),
        ) shouldBe "en"

        ScriptLanguageDetector.resolveSourceLanguage(
            TextRecognizerLanguage.JAPANESE,
            listOf("一", "二"),
        ) shouldBe "ja"

        // Single stray katakana SFX inside an English page should not flip language.
        ScriptLanguageDetector.resolveSourceLanguage(
            TextRecognizerLanguage.ENGLISH,
            listOf("パ"),
        ) shouldBe "en"

        ScriptLanguageDetector.resolveSourceLanguage(
            TextRecognizerLanguage.ENGLISH,
            listOf("12345...!?"),
        ) shouldBe "en"
    }

    @Test
    fun `chinese page with stray japanese kana SFX stays chinese and only overrides pure kana block`() {
        val chinesePageWithStrayKana = listOf(
            "你好娜娜…美柑拜託我在她出門時幫忙顧家",
            "我要去車站接芽亞回來前能請你幫我陪牠嗎？",
            "哈…哈…這種把我全身纏起來黏糊糊的摸法…",
            "每次…被頂到最裡面腦子就一片空白…小腹好熱…ロ酒",
            "ベトッ",
        )
        val pageDefault = ScriptLanguageDetector.resolveSourceLanguage(
            TextRecognizerLanguage.CHINESE,
            chinesePageWithStrayKana,
        )
        pageDefault shouldBe TextRecognizerLanguage.CHINESE.code

        // Chinese dialogue with 1 stray katakana OCR confusion stays Chinese
        ScriptLanguageDetector.resolveForBlock(
            TextRecognizerLanguage.CHINESE,
            "每次…被頂到最裡面腦子就一片空白…小腹好熱…ロ酒",
            pageDefault,
        ) shouldBe TextRecognizerLanguage.CHINESE.code

        // Isolated pure Japanese katakana SFX block still resolves to Japanese
        ScriptLanguageDetector.resolveForBlock(
            TextRecognizerLanguage.CHINESE,
            "ベトッ",
            pageDefault,
        ) shouldBe TextRecognizerLanguage.JAPANESE.code
    }

    @Test
    fun `overrides to Japanese Korean or Chinese when configured English sees CJK text`() {
        ScriptLanguageDetector.resolveSourceLanguage(
            TextRecognizerLanguage.ENGLISH,
            listOf("初めてのセックスで、初めての生中出し…", "ホテルの時間が来てしまったので"),
        ) shouldBe "ja"

        ScriptLanguageDetector.resolveSourceLanguage(
            TextRecognizerLanguage.ENGLISH,
            listOf("안녕하세요 반갑습니다"),
        ) shouldBe "ko"

        ScriptLanguageDetector.resolveSourceLanguage(
            TextRecognizerLanguage.ENGLISH,
            listOf("今天天气很好"),
        ) shouldBe TextRecognizerLanguage.CHINESE.code
    }

    @Test
    fun `overrides to English when configured CJK sees purely Latin text`() {
        ScriptLanguageDetector.resolveSourceLanguage(
            TextRecognizerLanguage.JAPANESE,
            listOf("HELLO WORLD"),
        ) shouldBe "en"

        ScriptLanguageDetector.resolveSourceLanguage(
            TextRecognizerLanguage.KOREAN,
            listOf("WAIT FOR ME!"),
        ) shouldBe "en"

        ScriptLanguageDetector.detectLanguage(listOf("初めての体験です。")) shouldBe TextRecognizerLanguage.JAPANESE
        ScriptLanguageDetector.detectLanguage(listOf("今天天气很好")) shouldBe TextRecognizerLanguage.CHINESE
        ScriptLanguageDetector.detectLanguage(listOf("HELLO WORLD")) shouldBe TextRecognizerLanguage.ENGLISH
        ScriptLanguageDetector.detectLanguage(listOf("...")) shouldBe null
    }

    @Test
    fun `GoogleTranslator sends sl=ja when English config encounters Japanese page`() = runTest {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requests += request
                val body = """[[["<span data-id=\"b0\">Primera vez</span><span data-id=\"b1\">Se acabó el tiempo</span>"]]]"""
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val translator = GoogleTranslator(
            fromLang = TextRecognizerLanguage.ENGLISH,
            toLang = TextTranslatorLanguage.SPANISH_CASTILIAN,
            requestGovernor = ProviderRequestGovernor(
                policy = {
                    ProviderQuotaPolicy(
                        minimumSpacingMs = 0L,
                        maxForegroundWaitMs = 1_000L,
                        pollIntervalMs = 1L,
                    )
                },
            ),
            okHttpClient = client,
        )
        val page = PageTranslation(
            blocks = mutableListOf(
                TranslationBlock(
                    text = "初めての体験です。",
                    width = 1f,
                    height = 1f,
                    x = 0f,
                    y = 0f,
                    symHeight = 1f,
                    symWidth = 1f,
                    angle = 0f,
                ),
                TranslationBlock(
                    text = "ホテルの時間が来てしまったので終わりました。",
                    width = 1f,
                    height = 1f,
                    x = 0f,
                    y = 0f,
                    symHeight = 1f,
                    symWidth = 1f,
                    angle = 0f,
                ),
            ),
        )
        try {
            translator.translate(mutableMapOf("p43" to page))
        } finally {
            translator.close()
        }

        requests.size shouldBe 1
        requests.single().url.queryParameter("sl") shouldBe "ja"
        requests.single().url.queryParameter("tl") shouldBe "es"
        page.blocks.map { it.translation } shouldContainExactly listOf("Primera vez", "Se acabó el tiempo")
    }

    @Test
    fun `GoogleTranslator groups mixed English and Japanese blocks by detected script`() = runTest {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requests += request
                val sl = request.url.queryParameter("sl")
                val body = when (sl) {
                    "en" -> """[[["<span data-id=\"b0\">Hola mundo</span><span data-id=\"b1\">¿Cómo estás?</span>"]]]"""
                    "ja" -> """[[["<span data-id=\"b0\">Primera vez</span>"]]]"""
                    else -> error("unexpected sl=$sl")
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val translator = GoogleTranslator(
            fromLang = TextRecognizerLanguage.ENGLISH,
            toLang = TextTranslatorLanguage.SPANISH_CASTILIAN,
            requestGovernor = ProviderRequestGovernor(
                policy = {
                    ProviderQuotaPolicy(
                        minimumSpacingMs = 0L,
                        maxForegroundWaitMs = 1_000L,
                        pollIntervalMs = 1L,
                    )
                },
            ),
            okHttpClient = client,
        )
        val page = PageTranslation(
            blocks = mutableListOf(
                TranslationBlock(
                    text = "HELLO WORLD!",
                    width = 1f,
                    height = 1f,
                    x = 0f,
                    y = 0f,
                    symHeight = 1f,
                    symWidth = 1f,
                    angle = 0f,
                ),
                TranslationBlock(
                    text = "初めての体験です。",
                    width = 1f,
                    height = 1f,
                    x = 0f,
                    y = 0f,
                    symHeight = 1f,
                    symWidth = 1f,
                    angle = 0f,
                ),
                TranslationBlock(
                    text = "HOW ARE YOU?",
                    width = 1f,
                    height = 1f,
                    x = 0f,
                    y = 0f,
                    symHeight = 1f,
                    symWidth = 1f,
                    angle = 0f,
                ),
            ),
        )
        try {
            translator.translate(mutableMapOf("mixed" to page))
        } finally {
            translator.close()
        }

        requests.map { it.url.queryParameter("sl") } shouldContainExactly listOf("en", "ja")
        // Verify ALL-CAPS English blocks were sentence-cased before sending to Google Translate.
        requests[0].url.queryParameter("q") shouldBe
            "<span data-id=\"b0\">Hello world!</span><span data-id=\"b1\">How are you?</span>"
        page.blocks.map { it.translation } shouldContainExactly listOf("Hola mundo", "Primera vez", "¿Cómo estás?")
    }
}
