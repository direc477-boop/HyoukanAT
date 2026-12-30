package eu.kanade.translation.engines.translator.providers

import eu.kanade.translation.model.TextTranslatorLanguage
import eu.kanade.translation.model.TranslationBlock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.util.Base64

/**
 * Shared protocol helpers for Microsoft Translator v3 APIs, used by both
 * [AzureTranslator] (official Azure Cognitive Services endpoint with API key)
 * and [MicrosoftEdgeTranslator] (free Microsoft Edge web token endpoint).
 */
internal object MicrosoftTranslatorApi {
    const val AZURE_BASE_URL = "https://api.cognitive.microsofttranslator.com/translate"
    const val EDGE_BASE_URL = "https://edge.microsoft.com/translate/translatetext"
    const val EDGE_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"

    const val MAX_ITEMS_PER_BATCH = 50
    const val MAX_CHARS_PER_BATCH = 10_000

    /**
     * Maps HyoukanAT target language codes to Microsoft Translator v3 codes.
     */
    fun toMicrosoftTargetLang(lang: TextTranslatorLanguage): String = when (lang) {
        TextTranslatorLanguage.CHINESESIM -> "zh-Hans"
        TextTranslatorLanguage.CHINESETRAD -> "zh-Hant"
        TextTranslatorLanguage.NORWEGIAN -> "nb"
        TextTranslatorLanguage.TAGALOG -> "fil"
        else -> lang.code
    }

    /**
     * Maps OCR / script-detected source language codes to Microsoft Translator v3
     * source codes. Returns `null` for generic Chinese (`zh`) so Microsoft auto-
     * distinguishes Simplified (`zh-Hans`) and Traditional (`zh-Hant`) accurately.
     */
    fun toMicrosoftSourceLang(code: String): String? {
        val normalized = code.trim().lowercase()
        return when {
            normalized.isBlank() || normalized == "auto" -> null
            normalized == "zh" -> null
            normalized == "zh-cn" || normalized == "zh-hans" -> "zh-Hans"
            normalized == "zh-tw" || normalized == "zh-hk" || normalized == "zh-hant" -> "zh-Hant"
            normalized == "no" -> "nb"
            normalized == "tl" -> "fil"
            else -> normalized.substringBefore('-')
        }
    }

    fun buildTranslateUrl(
        baseUrl: String,
        sourceLang: String?,
        targetLang: String,
    ): String {
        val encodedTo = URLEncoder.encode(targetLang, "UTF-8")
        val sb = StringBuilder(baseUrl)
            .append("?api-version=3.0&to=")
            .append(encodedTo)
        if (!sourceLang.isNullOrBlank()) {
            sb.append("&from=").append(URLEncoder.encode(sourceLang, "UTF-8"))
        }
        return sb.toString()
    }

    fun buildEdgeTranslateUrl(
        baseUrl: String = EDGE_BASE_URL,
        sourceLang: String?,
        targetLang: String,
    ): String {
        val encodedTo = URLEncoder.encode(targetLang, "UTF-8")
        val sb = StringBuilder(baseUrl)
            .append("?to=")
            .append(encodedTo)
            .append("&isEnterpriseClient=false")
        if (!sourceLang.isNullOrBlank()) {
            sb.append("&from=").append(URLEncoder.encode(sourceLang, "UTF-8"))
        }
        return sb.toString()
    }

    fun buildBatchJson(texts: List<String>): String = buildJsonArray {
        for (text in texts) {
            addJsonObject { put("Text", text) }
        }
    }.toString()

    /**
     * Direct Edge `translatetext` payload: plain JSON array of strings (`["text1", "text2"]`).
     */
    fun buildEdgeBatchJson(texts: List<String>): String = buildJsonArray {
        for (text in texts) {
            add(text)
        }
    }.toString()

    /**
     * Splits indexed texts into chunks obeying both item-count and character-count
     * ceilings so large chapter batches stay well within Microsoft Translator limits.
     */
    fun chunkIndexedTexts(
        items: List<Pair<TranslationBlock, String>>,
        maxItems: Int = MAX_ITEMS_PER_BATCH,
        maxChars: Int = MAX_CHARS_PER_BATCH,
    ): List<List<Pair<TranslationBlock, String>>> {
        if (items.isEmpty()) return emptyList()
        val chunks = ArrayList<List<Pair<TranslationBlock, String>>>()
        var current = ArrayList<Pair<TranslationBlock, String>>()
        var currentChars = 0
        for (item in items) {
            val len = item.second.length
            if (current.isNotEmpty() && (current.size >= maxItems || currentChars + len > maxChars)) {
                chunks.add(current)
                current = ArrayList()
                currentChars = 0
            }
            current.add(item)
            currentChars += len
        }
        if (current.isNotEmpty()) chunks.add(current)
        return chunks
    }

    /**
     * Parses a Microsoft Translator v3 JSON array response:
     * `[{"translations":[{"text":"...","to":"es"}]}, ...]`
     *
     * Returns `null` if the body is not a valid JSON array or does not match
     * [expectedCount].
     */
    fun parseTranslationsResponse(body: String, expectedCount: Int): List<String>? {
        val array = try {
            Json.parseToJsonElement(body).jsonArray
        } catch (_: Exception) {
            return null
        }
        if (array.size != expectedCount) return null
        val out = ArrayList<String>(expectedCount)
        for (i in 0 until expectedCount) {
            val item = try {
                array[i].jsonObject
            } catch (_: Exception) {
                return null
            }
            val translations = try {
                item["translations"]?.jsonArray
            } catch (_: Exception) {
                return null
            } ?: return null
            val text = try {
                translations.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
            } catch (_: Exception) {
                ""
            }
            out.add(text)
        }
        return out
    }

    /**
     * Extracts the `exp` claim (epoch millis) from a JWT token returned by
     * `edge.microsoft.com/translate/auth`, or returns `null` if unavailable.
     */
    fun parseJwtExpiryMillis(jwt: String): Long? {
        val parts = jwt.trim().split('.')
        if (parts.size < 2) return null
        return try {
            val payloadBytes = Base64.getUrlDecoder().decode(parts[1])
            val json = Json.parseToJsonElement(String(payloadBytes, Charsets.UTF_8)).jsonObject
            val expSeconds = json["exp"]?.jsonPrimitive?.longOrNull ?: return null
            if (expSeconds > 0L) expSeconds * 1_000L else null
        } catch (_: Exception) {
            null
        }
    }
}
