package eu.kanade.translation.engines.translator.providers
import eu.kanade.tachiyomi.network.await
import eu.kanade.translation.engines.translator.ProviderFailure
import eu.kanade.translation.engines.translator.ProviderFailureException
import eu.kanade.translation.engines.translator.ProviderFailureKind
import eu.kanade.translation.engines.translator.ProviderFailureRetryability
import eu.kanade.translation.engines.translator.ProviderRequestGovernor
import eu.kanade.translation.engines.translator.ProviderRequestKey
import eu.kanade.translation.engines.translator.ProviderRequestMetadata
import eu.kanade.translation.engines.translator.SharedProviderRequestGovernor
import eu.kanade.translation.engines.translator.contextual.TranslationContextChunkPlanner
import eu.kanade.translation.engines.translator.currentProviderRequestPriority
import eu.kanade.translation.engines.translator.retry.classifyHttpFailure
import eu.kanade.translation.engines.translator.retry.withTranslationRetry
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.TextTranslatorLanguage
import eu.kanade.translation.util.ShortHash
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import logcat.LogPriority
import okhttp3.OkHttpClient
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat
import java.net.URLEncoder
import java.util.Locale

class GoogleTranslator(
    override val fromLang: TextRecognizerLanguage,
    override val toLang: TextTranslatorLanguage,
    private val requestGovernor: ProviderRequestGovernor = SharedProviderRequestGovernor.instance,
    val okHttpClient: OkHttpClient = defaultOkHttpClient,
    private val glossaryRaw: String = "",
    private val autoDetectScript: Boolean = true,
) : BaseTranslator() {
    private val client1 = "gtx"

    private companion object {
        val defaultOkHttpClient: OkHttpClient by lazy { OkHttpClient() }
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }

    override suspend fun translate(pages: MutableMap<String, PageTranslation>) {
        // Pin sl=fromLang.code (not the old hardcoded "auto"). "auto" made Google guess the source
        // per request, a silent fallback that hid misconfigured OCR language settings and produced
        // inconsistent results across blocks. Pinning makes the configured language authoritative.
        pages.forEach { (_, page) ->
            translatePage(page)
        }
    }

    private suspend fun translatePage(page: PageTranslation) {
        if (page.blocks.isEmpty()) return

        val rawTexts = page.blocks.map { it.text }
        val groupsByLang = LinkedHashMap<String, MutableList<Int>>()
        if (autoDetectScript) {
            val pageDefaultSourceLang = ScriptLanguageDetector.resolveSourceLanguage(
                configured = fromLang,
                texts = rawTexts,
            )
            // Group block indices by their effective source language so mono-language
            // pages still issue a single batched envelope request, while mixed-script
            // pages (e.g., English dialogue + Japanese narration) translate every script.
            rawTexts.forEachIndexed { index, raw ->
                val lang = ScriptLanguageDetector.resolveForBlock(fromLang, raw, pageDefaultSourceLang)
                groupsByLang.getOrPut(lang) { mutableListOf() }.add(index)
            }
            if (groupsByLang.keys.any { it != fromLang.code }) {
                logcat(LogPriority.INFO) {
                    "GoogleTranslator script-mismatch override: configured=${fromLang.code} -> groups=${groupsByLang.keys}"
                }
            }
        } else {
            groupsByLang[fromLang.code] = rawTexts.indices.toMutableList()
        }

        for ((effectiveSourceLang, blockIndices) in groupsByLang) {
            val preparedTexts = blockIndices.map { idx ->
                val prepared = NmtTextPreprocessor.prepareForNmt(page.blocks[idx].text, effectiveSourceLang)
                TranslationGlossary.applyPreTranslation(prepared, glossaryRaw)
            }
            val chunks = GoogleTranslationEnvelope.plan(preparedTexts)
            var groupTranslated = false
            if (chunks != null) {
                val translations = mutableMapOf<Int, String>()
                var envelopeValid = true
                for (chunk in chunks) {
                    val expectedIds = chunk.blockIndices.map { GoogleTranslationEnvelope.idFor(it) }
                    val response = requestEnvelope(
                        lang = toLang.code,
                        sourceLang = effectiveSourceLang,
                        source = chunk.source,
                    )
                    val parsed = parseEnvelopeResponse(response.body, expectedIds)
                    if (parsed == null) {
                        envelopeValid = false
                        break
                    }
                    chunk.blockIndices.zip(parsed).forEach { (localIdx, translation) ->
                        translations[localIdx] = translation
                    }
                }
                if (envelopeValid) {
                    blockIndices.forEachIndexed { localIdx, pageBlockIdx ->
                        val sanitized = OcrArtifactSanitizer.sanitize(translations[localIdx].orEmpty())
                        page.blocks[pageBlockIdx].translation =
                            TranslationGlossary.applyPostTranslation(sanitized, glossaryRaw)
                    }
                    groupTranslated = true
                }
            }
            if (!groupTranslated) {
                // A malformed envelope is a protocol anomaly, not a reason to guess or
                // discard the page. Retry the existing serial per-block path for this
                // language group; no envelope request is retried after its response fails
                // strict reconstruction.
                blockIndices.forEachIndexed { localIdx, pageBlockIdx ->
                    val translated = translateText(toLang.code, effectiveSourceLang, preparedTexts[localIdx])
                    val sanitized = OcrArtifactSanitizer.sanitize(translated)
                    page.blocks[pageBlockIdx].translation =
                        TranslationGlossary.applyPostTranslation(sanitized, glossaryRaw)
                }
            }
        }
    }

    private suspend fun translateText(lang: String, sourceLang: String, text: String): String {
        if (text.isBlank()) return ""
        val access = getTranslateUrl(lang, sourceLang, text)
        val build: Request = Request.Builder()
            .url(access)
            .header("User-Agent", USER_AGENT)
            .build()
        val metadata = ProviderRequestMetadata(
            key = ProviderRequestKey(backend = "google"),
            estimatedInputTokens = TranslationContextChunkPlanner.estimateTokens(text),
            operation = "translate",
            envelopeId = ShortHash.hash(text),
            priority = currentProviderRequestPriority(),
        )
        val response = request(build, metadata)
        return parseSingleResponse(response.body, lang, text, response.code)
    }

    private suspend fun requestEnvelope(
        lang: String,
        sourceLang: String,
        source: String,
    ): RawGoogleResponse {
        val build = Request.Builder()
            .url(getEnvelopeUrl(lang, sourceLang, source))
            .header("User-Agent", USER_AGENT)
            .build()
        val metadata = ProviderRequestMetadata(
            key = ProviderRequestKey(backend = "google"),
            estimatedInputTokens = TranslationContextChunkPlanner.estimateTokens(source),
            operation = "translate",
            envelopeId = ShortHash.hash(source),
            priority = currentProviderRequestPriority(),
        )
        return request(build, metadata)
    }

    private suspend fun request(
        build: Request,
        metadata: ProviderRequestMetadata,
    ): RawGoogleResponse = withTranslationRetry(logTag = "google") {
        requestGovernor.executeValue(metadata) {
            okHttpClient.newCall(build).await().use { response ->
                val raw = RawGoogleResponse(
                    code = response.code,
                    retryAfter = response.header("Retry-After"),
                    body = response.body?.string().orEmpty(),
                )
                if (raw.code !in 200..299) {
                    val failure = classifyHttpFailure(
                        backend = "google",
                        statusCode = raw.code,
                        retryAfterHeader = raw.retryAfter,
                        safeSummary = "Google Translate HTTP ${raw.code}",
                    )
                    throw ProviderFailureException(failure)
                }
                if (isHtmlChallengeBody(raw.body)) {
                    // A successful HTTP status does not make a CAPTCHA page a
                    // translation. Charge it as a quota failure so the shared
                    // governor opens its cooldown breaker for this endpoint.
                    throw ProviderFailureException(
                        ProviderFailure(
                            kind = ProviderFailureKind.QUOTA_EXHAUSTED,
                            retryability = ProviderFailureRetryability.PAUSE,
                            safeSummary = "Google Translate challenge response",
                        ),
                    )
                }
                raw
            }
        }
    }

    private fun parseSingleResponse(
        string: String,
        lang: String,
        text: String,
        statusCode: Int,
    ): String {
        if (string.isBlank()) {
            logcat(LogPriority.WARN) {
                "event=provider_response_empty backend=google reason=empty_body lang=$lang " +
                    "inputChars=${text.length} status=$statusCode"
            }
            return ""
        }
        return extractTranslationText(string).orEmpty().also {
            if (it.isEmpty()) {
                logcat(LogPriority.WARN) {
                    "event=provider_response_invalid backend=google reason=parse_failure lang=$lang " +
                        "inputChars=${text.length} status=$statusCode responseHash=${ShortHash.hash(string)}"
                }
            }
        }
    }

    private fun parseEnvelopeResponse(body: String, expectedIds: List<String>): List<String>? {
        val translated = extractTranslationText(body) ?: return null
        return GoogleTranslationEnvelope.parse(translated, expectedIds)
    }

    private fun getTranslateUrl(lang: String, sourceLang: String, text: String): String {
        val client = client1
        val calculateToken = calculateToken(text)
        val encode = URLEncoder.encode(text, java.nio.charset.StandardCharsets.UTF_8.name())
        return "https://translate.google.com/translate_a/single?client=$client&sl=$sourceLang&tl=$lang&dt=at&dt=bd&dt=ex&dt=ld&dt=md&dt=qca&dt=rw&dt=rm&dt=ss&dt=t&otf=1&ssel=0&tsel=0&kc=1&tk=$calculateToken&q=$encode"
    }

    private fun getEnvelopeUrl(lang: String, sourceLang: String, source: String): String =
        "https://translate.googleapis.com/translate_a/single?client=$client1" +
            "&sl=$sourceLang&tl=$lang&dt=t&q=${URLEncoder.encode(source, "utf-8")}"

    private fun calculateToken(str: String): String {
        val list = mutableListOf<Int>()
        var i = 0

        while (i < str.length) {
            val charCodeAt = str.codePointAt(i)
            when {
                charCodeAt < 128 -> list.add(charCodeAt)
                charCodeAt < 2048 -> {
                    list.add((charCodeAt shr 6) or 192)
                    list.add((charCodeAt and 63) or 128)
                }
                charCodeAt in 55296..57343 && i + 1 < str.length -> {
                    val nextChar = str.codePointAt(i + 1)
                    if (nextChar in 56320..57343) {
                        val codePoint = ((charCodeAt and 1023) shl 10) + (nextChar and 1023) + 65536
                        list.add((codePoint shr 18) or 240)
                        list.add(((codePoint shr 12) and 63) or 128)
                        list.add(((codePoint shr 6) and 63) or 128)
                        list.add((codePoint and 63) or 128)
                        i++
                    }
                }
                else -> {
                    list.add((charCodeAt shr 12) or 224)
                    list.add(((charCodeAt shr 6) and 63) or 128)
                    list.add((charCodeAt and 63) or 128)
                }
            }
            i++
        }

        var j: Long = 406644
        for (num in list) {
            j = rl(j + num.toLong(), "+-a^+6")
        }
        var rL = rl(j, "+-3^+b+-f") xor 3293161072L
        if (rL < 0) {
            rL = (rL and 2147483647L) + 2147483648L
        }
        val j2 = rL % 1000000L
        return "$j2.${406644L xor j2}"
    }

    private fun rl(j: Long, str: String): Long {
        var result = j
        var i = 0
        while (i < str.length - 2) {
            val shift = if (str[i + 2] in 'a'..'z') str[i + 2].code - 'W'.code else str[i + 2].digitToInt()
            val shiftValue = if (str[i + 1] == '+') result ushr shift else result shl shift
            result = if (str[i] == '+') (result + shiftValue) and 4294967295L else result xor shiftValue
            i += 3
        }
        return result
    }

    private fun extractTranslationText(body: String): String? {
        return runCatching {
            val root = Json.parseToJsonElement(body) as? JsonArray
                ?: return@runCatching null
            val segments = root.firstOrNull() as? JsonArray
                ?: return@runCatching null
            buildString {
                segments.forEach { element ->
                    val segment = element as? JsonArray ?: return@forEach
                    val value = segment.firstOrNull() as? JsonPrimitive ?: return@forEach
                    if (value.isString) append(value.content)
                }
            }
        }.getOrNull()
    }

    private fun isHtmlChallengeBody(body: String): Boolean {
        val normalized = body.trimStart().lowercase(Locale.ROOT)
        return normalized.startsWith("<!doctype html") ||
            normalized.startsWith("<html") ||
            (normalized.contains("captcha") && normalized.contains('<'))
    }

    override fun close() {
        okHttpClient.connectionPool.evictAll()
        // Never shut down the shared defaultOkHttpClient dispatcher; doing so permanently
        // breaks every subsequent GoogleTranslator instance with "IOException: executor rejected".
        if (okHttpClient !== defaultOkHttpClient) {
            okHttpClient.dispatcher.executorService.shutdown()
        }
    }

    private data class RawGoogleResponse(
        val code: Int,
        val retryAfter: String?,
        val body: String,
    )
}

/**
 * Strict, no-concurrency plain-text envelope planner/parser for the free Google endpoint.
 *
 * Uses numeric plain-text markers (`[[0]]`, `[[1]]`, ...) rather than HTML `<span>` tags
 * because `translate_a/single?client=gtx` treats `q=` as plain text and frequently mutates
 * HTML attributes/tags, causing silent fallback to 1-request-per-block bursts and HTTP 429s.
 */
internal object GoogleTranslationEnvelope {
    const val MAX_SOURCE_CHARS = 5_000

    private val MARKER_REGEX = Regex(
        pattern = """(?m)^\s*(?:\[\s*\[|［\s*［)\s*(\d+)\s*(?:\]\s*\]|］\s*］)\s*""",
    )

    internal data class Chunk(
        val blockIndices: List<Int>,
        val source: String,
    )

    fun idFor(index: Int): String = index.toString()

    fun plan(blocks: List<String>): List<Chunk>? {
        if (blocks.isEmpty()) return emptyList()
        val chunks = mutableListOf<Chunk>()
        val indices = mutableListOf<Int>()
        val source = StringBuilder()
        blocks.forEachIndexed { index, text ->
            val wrapped = formatEntry(idFor(index), text)
            val separatorLen = if (indices.isNotEmpty()) 1 else 0
            val wrappedChars = wrapped.codePointCount(0, wrapped.length)
            // An individual block that cannot fit the envelope must use the
            // proven per-block path instead of violating the hard cap.
            if (wrappedChars > MAX_SOURCE_CHARS) return null
            val currentChars = source.codePointCount(0, source.length)
            if (indices.isNotEmpty() && currentChars + separatorLen + wrappedChars > MAX_SOURCE_CHARS) {
                chunks += Chunk(indices.toList(), source.toString())
                indices.clear()
                source.setLength(0)
            }
            if (indices.isNotEmpty()) source.append('\n')
            indices += index
            source.append(wrapped)
        }
        if (indices.isNotEmpty()) chunks += Chunk(indices.toList(), source.toString())
        return chunks
    }

    fun parse(rawText: String, expectedIds: List<String>): List<String>? {
        if (expectedIds.isEmpty()) return emptyList()
        val matches = MARKER_REGEX.findAll(rawText).toList()
        if (matches.size != expectedIds.size) return null
        val ids = matches.map { it.groupValues[1] }
        if (ids != expectedIds || ids.toSet().size != ids.size) return null
        val results = ArrayList<String>(matches.size)
        for (i in matches.indices) {
            val contentStart = matches[i].range.last + 1
            val contentEnd = if (i + 1 < matches.size) matches[i + 1].range.first else rawText.length
            results += rawText.substring(contentStart, contentEnd).trim()
        }
        return results
    }

    private fun formatEntry(id: String, text: String): String {
        val sanitized = text.replace("\r\n", "\n").replace('\r', '\n').trim()
        return "[[$id]] $sanitized"
    }
}
