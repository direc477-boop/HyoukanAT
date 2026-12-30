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
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.util.ShortHash
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.TimeUnit

/**
 * Microsoft / Bing Translator powered by Microsoft Edge's free web token endpoint
 * (`edge.microsoft.com/translate/auth` + `api-edge.cognitive.microsofttranslator.com`).
 *
 * Requires no API key. Caches the short-lived Edge JWT in memory and automatically
 * refreshes on expiry or HTTP 401.
 */
class MicrosoftEdgeTranslator(
    override val fromLang: TextRecognizerLanguage,
    override val toLang: TextTranslatorLanguage,
    private val requestGovernor: ProviderRequestGovernor = SharedProviderRequestGovernor.instance,
    val okHttpClient: OkHttpClient = defaultOkHttpClient,
    private val glossaryRaw: String = "",
    private val autoDetectScript: Boolean = true,
    private val authUrl: String = MicrosoftTranslatorApi.EDGE_AUTH_URL,
    private val translateBaseUrl: String = MicrosoftTranslatorApi.EDGE_BASE_URL,
) : BaseTranslator() {

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val TOKEN_REFRESH_MARGIN_MS = 60_000L
        const val FALLBACK_TOKEN_TTL_MS = 8 * 60_000L

        val defaultOkHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(60, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build()
        }

        val tokenMutex = Mutex()

        @Volatile
        var cachedToken: String? = null

        @Volatile
        var cachedTokenExpiresAtMs: Long = 0L

        fun invalidateToken() {
            cachedToken = null
            cachedTokenExpiresAtMs = 0L
        }
    }

    override suspend fun translate(pages: MutableMap<String, PageTranslation>) {
        pages.forEach { (pageKey, page) ->
            translateSinglePage(pageKey, page)
        }
    }

    private suspend fun translateSinglePage(pageKey: String, page: PageTranslation) {
        if (page.blocks.isEmpty()) return

        val nonBlankBlocks = page.blocks.filter { it.text.isNotBlank() }
        if (nonBlankBlocks.isEmpty()) return

        val groupsByLang = LinkedHashMap<String?, MutableList<TranslationBlock>>()
        if (autoDetectScript) {
            val rawTexts = nonBlankBlocks.map { it.text }
            val pageDefaultSourceLang = ScriptLanguageDetector.resolveSourceLanguage(
                configured = fromLang,
                texts = rawTexts,
            )
            for (block in nonBlankBlocks) {
                val resolved = ScriptLanguageDetector.resolveForBlock(fromLang, block.text, pageDefaultSourceLang)
                val msSource = MicrosoftTranslatorApi.toMicrosoftSourceLang(resolved)
                groupsByLang.getOrPut(msSource) { mutableListOf() }.add(block)
            }
        } else {
            val msSource = MicrosoftTranslatorApi.toMicrosoftSourceLang(fromLang.code)
            groupsByLang[msSource] = nonBlankBlocks.toMutableList()
        }

        val targetCode = MicrosoftTranslatorApi.toMicrosoftTargetLang(toLang)
        for ((sourceCode, blocks) in groupsByLang) {
            val preparedPairs = blocks.map { block ->
                val prepared = NmtTextPreprocessor.prepareForNmt(block.text, sourceCode ?: fromLang.code)
                val withGlossary = TranslationGlossary.applyPreTranslation(prepared, glossaryRaw)
                block to withGlossary
            }
            val chunks = MicrosoftTranslatorApi.chunkIndexedTexts(preparedPairs)
            for (chunk in chunks) {
                translateChunk(
                    pageKey = pageKey,
                    sourceCode = sourceCode,
                    targetCode = targetCode,
                    chunk = chunk,
                )
            }
        }
    }

    private suspend fun translateChunk(
        pageKey: String,
        sourceCode: String?,
        targetCode: String,
        chunk: List<Pair<TranslationBlock, String>>,
    ) {
        val url = MicrosoftTranslatorApi.buildTranslateUrl(
            baseUrl = translateBaseUrl,
            sourceLang = sourceCode,
            targetLang = targetCode,
        )
        val payload = MicrosoftTranslatorApi.buildBatchJson(chunk.map { it.second })

        val metadata = ProviderRequestMetadata(
            key = ProviderRequestKey(backend = "bing_edge"),
            estimatedInputTokens = chunk.sumOf { TranslationContextChunkPlanner.estimateTokens(it.second) },
            operation = "translate",
            envelopeId = ShortHash.hash("$pageKey|${chunk.size}"),
            priority = currentProviderRequestPriority(),
        )

        val response = withTranslationRetry(
            logTag = "bing_edge",
            envelopePageKeys = setOf(pageKey),
        ) {
            requestGovernor.executeValue(metadata) {
                executeWithTokenRefresh(url, payload)
            }
        }

        if (response.body.isBlank()) {
            throw ProviderFailureException(
                ProviderFailure(
                    kind = ProviderFailureKind.PROTOCOL,
                    retryability = ProviderFailureRetryability.TERMINAL,
                    statusCode = response.code,
                    safeSummary = "Microsoft Edge Translator returned an empty response body",
                ),
            )
        }

        val translatedList = MicrosoftTranslatorApi.parseTranslationsResponse(response.body, chunk.size)
        if (translatedList == null) {
            logcat(LogPriority.WARN) {
                "event=provider_response_invalid backend=bing_edge expected=${chunk.size} " +
                    "status=${response.code} responseHash=${ShortHash.hash(response.body)}"
            }
            throw ProviderFailureException(
                ProviderFailure(
                    kind = ProviderFailureKind.PROTOCOL,
                    retryability = ProviderFailureRetryability.TERMINAL,
                    statusCode = response.code,
                    safeSummary = "Microsoft Edge Translator returned an unparseable response",
                ),
            )
        }

        var appliedCount = 0
        chunk.forEachIndexed { index, (block, _) ->
            val sanitized = OcrArtifactSanitizer.sanitize(translatedList[index])
            val post = TranslationGlossary.applyPostTranslation(sanitized, glossaryRaw)
            if (post.isNotBlank()) {
                block.translation = post
                appliedCount++
            }
        }
        if (appliedCount == 0 && chunk.isNotEmpty()) {
            throw ProviderFailureException(
                ProviderFailure(
                    kind = ProviderFailureKind.PROTOCOL,
                    retryability = ProviderFailureRetryability.TERMINAL,
                    statusCode = response.code,
                    safeSummary = "Microsoft Edge Translator returned blank translations for all blocks",
                ),
            )
        }
    }

    private suspend fun executeWithTokenRefresh(url: String, payload: String): RawEdgeResponse {
        var token = getOrFetchToken(forceRefresh = false)
        var raw = postTranslate(url, payload, token)
        if (raw.code == 401) {
            invalidateToken()
            token = getOrFetchToken(forceRefresh = true)
            raw = postTranslate(url, payload, token)
        }
        if (raw.code !in 200..299) {
            throw ProviderFailureException(
                classifyHttpFailure(
                    backend = "bing_edge",
                    statusCode = raw.code,
                    retryAfterHeader = raw.retryAfter,
                    safeSummary = "Microsoft Edge Translator HTTP ${raw.code}",
                ),
            )
        }
        return raw
    }

    private suspend fun postTranslate(url: String, payload: String, token: String): RawEdgeResponse {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("User-Agent", MicrosoftTranslatorApi.EDGE_USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return okHttpClient.newCall(request).await().use { response ->
            RawEdgeResponse(
                code = response.code,
                retryAfter = response.header("Retry-After"),
                body = response.body?.string().orEmpty(),
            )
        }
    }

    private suspend fun getOrFetchToken(forceRefresh: Boolean): String {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val existing = cachedToken
            if (!existing.isNullOrBlank() && now + TOKEN_REFRESH_MARGIN_MS < cachedTokenExpiresAtMs) {
                return existing
            }
        }
        return tokenMutex.withLock {
            val nowLocked = System.currentTimeMillis()
            if (!forceRefresh) {
                val existing = cachedToken
                if (!existing.isNullOrBlank() && nowLocked + TOKEN_REFRESH_MARGIN_MS < cachedTokenExpiresAtMs) {
                    return@withLock existing
                }
            }
            val request = Request.Builder()
                .url(authUrl)
                .header("User-Agent", MicrosoftTranslatorApi.EDGE_USER_AGENT)
                .get()
                .build()
            val tokenBody = okHttpClient.newCall(request).await().use { response ->
                val body = response.body?.string().orEmpty().trim()
                if (response.code !in 200..299 || body.isBlank()) {
                    throw ProviderFailureException(
                        classifyHttpFailure(
                            backend = "bing_edge_auth",
                            statusCode = response.code,
                            retryAfterHeader = response.header("Retry-After"),
                            safeSummary = "Microsoft Edge auth token HTTP ${response.code}",
                        ),
                    )
                }
                body
            }
            val expiry = MicrosoftTranslatorApi.parseJwtExpiryMillis(tokenBody)
                ?: (System.currentTimeMillis() + FALLBACK_TOKEN_TTL_MS)
            cachedToken = tokenBody
            cachedTokenExpiresAtMs = expiry
            tokenBody
        }
    }

    override fun close() {
        // defaultOkHttpClient is shared across instances; do not shut it down here.
    }

    private data class RawEdgeResponse(
        val code: Int,
        val retryAfter: String?,
        val body: String,
    )
}
