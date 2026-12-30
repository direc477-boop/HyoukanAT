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
import logcat.LogPriority
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.TimeUnit

/**
 * Official Microsoft Azure Cognitive Services Translator v3 provider.
 *
 * Authenticates via `Ocp-Apim-Subscription-Key` (and optional
 * `Ocp-Apim-Subscription-Region` for regional Azure Translator resources).
 * Free tier (F0) includes 2,000,000 characters/month.
 */
class AzureTranslator(
    override val fromLang: TextRecognizerLanguage,
    override val toLang: TextTranslatorLanguage,
    private val apiKey: String,
    private val region: String = "",
    private val requestGovernor: ProviderRequestGovernor = SharedProviderRequestGovernor.instance,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build(),
    private val ownsClient: Boolean = true,
    private val glossaryRaw: String = "",
    private val autoDetectScript: Boolean = true,
    private val translateBaseUrl: String = MicrosoftTranslatorApi.AZURE_BASE_URL,
) : BaseTranslator() {

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    override suspend fun translate(pages: MutableMap<String, PageTranslation>) {
        if (apiKey.isBlank()) {
            throw IllegalArgumentException("Azure Translator API key is required")
        }

        val groupsByLang = LinkedHashMap<String?, MutableList<TranslationBlock>>()
        for ((_, page) in pages) {
            val nonBlankBlocks = page.blocks.filter { it.text.isNotBlank() }
            if (nonBlankBlocks.isEmpty()) continue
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
                groupsByLang.getOrPut(msSource) { mutableListOf() }.addAll(nonBlankBlocks)
            }
        }
        if (groupsByLang.isEmpty()) return

        val targetCode = MicrosoftTranslatorApi.toMicrosoftTargetLang(toLang)
        val envelopeKeys = pages.keys
        for ((sourceCode, blocks) in groupsByLang) {
            val preparedPairs = blocks.map { block ->
                val prepared = NmtTextPreprocessor.prepareForNmt(block.text, sourceCode ?: fromLang.code)
                val withGlossary = TranslationGlossary.applyPreTranslation(prepared, glossaryRaw)
                block to withGlossary
            }
            val chunks = MicrosoftTranslatorApi.chunkIndexedTexts(preparedPairs)
            for (chunk in chunks) {
                translateChunk(
                    envelopeKeys = envelopeKeys,
                    sourceCode = sourceCode,
                    targetCode = targetCode,
                    chunk = chunk,
                )
            }
        }
    }

    private suspend fun translateChunk(
        envelopeKeys: Set<String>,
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

        val reqBuilder = Request.Builder()
            .url(url)
            .header("Ocp-Apim-Subscription-Key", apiKey)
            .header("Content-Type", "application/json; charset=UTF-8")
        val trimmedRegion = region.trim()
        if (trimmedRegion.isNotEmpty() && !trimmedRegion.equals("global", ignoreCase = true)) {
            reqBuilder.header("Ocp-Apim-Subscription-Region", trimmedRegion)
        }
        val request = reqBuilder
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val metadata = ProviderRequestMetadata(
            key = ProviderRequestKey(
                backend = "azure",
                credentialScope = ShortHash.hash(apiKey).ifEmpty { null },
            ),
            estimatedInputTokens = chunk.sumOf { TranslationContextChunkPlanner.estimateTokens(it.second) },
            operation = "translate",
            envelopeId = ShortHash.hash(envelopeKeys.joinToString("|")),
            priority = currentProviderRequestPriority(),
        )

        val response = withTranslationRetry(
            logTag = "azure",
            envelopePageKeys = envelopeKeys,
        ) {
            requestGovernor.executeValue(metadata) {
                okHttpClient.newCall(request).await().use { response ->
                    val raw = RawAzureResponse(
                        code = response.code,
                        retryAfter = response.header("Retry-After"),
                        body = response.body?.string().orEmpty(),
                    )
                    if (raw.code !in 200..299) {
                        throw ProviderFailureException(
                            classifyHttpFailure(
                                backend = "azure",
                                statusCode = raw.code,
                                retryAfterHeader = raw.retryAfter,
                                safeSummary = "Azure Translator HTTP ${raw.code}",
                            ),
                        )
                    }
                    raw
                }
            }
        }

        if (response.body.isBlank()) {
            throw ProviderFailureException(
                ProviderFailure(
                    kind = ProviderFailureKind.PROTOCOL,
                    retryability = ProviderFailureRetryability.TERMINAL,
                    statusCode = response.code,
                    safeSummary = "Azure Translator returned an empty response body",
                ),
            )
        }

        val translatedList = MicrosoftTranslatorApi.parseTranslationsResponse(response.body, chunk.size)
        if (translatedList == null) {
            logcat(LogPriority.WARN) {
                "event=provider_response_invalid backend=azure expected=${chunk.size} " +
                    "status=${response.code} responseHash=${ShortHash.hash(response.body)}"
            }
            throw ProviderFailureException(
                ProviderFailure(
                    kind = ProviderFailureKind.PROTOCOL,
                    retryability = ProviderFailureRetryability.TERMINAL,
                    statusCode = response.code,
                    safeSummary = "Azure Translator returned an unparseable response",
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
                    safeSummary = "Azure Translator returned blank translations for all blocks",
                ),
            )
        }
    }

    override fun close() {
        if (ownsClient) {
            okHttpClient.connectionPool.evictAll()
            okHttpClient.dispatcher.executorService.shutdown()
        }
    }

    private data class RawAzureResponse(
        val code: Int,
        val retryAfter: String?,
        val body: String,
    )
}
