package eu.kanade.translation.engines.translator.providers
import eu.kanade.translation.engines.translator.InputAccountingContract
import eu.kanade.translation.engines.translator.ProviderFailure
import eu.kanade.translation.engines.translator.ProviderFailureException
import eu.kanade.translation.engines.translator.ProviderFailureKind
import eu.kanade.translation.engines.translator.ProviderFailureRetryability
import eu.kanade.translation.engines.translator.contextual.ContextualRequestProtocol
import eu.kanade.translation.engines.translator.contextual.ContextualTextTranslator
import eu.kanade.translation.engines.translator.contextual.ContextualTranslationBatch
import eu.kanade.translation.engines.translator.contextual.STRUCTURAL_REFUSAL_DIAGNOSTIC
import eu.kanade.translation.engines.translator.contextual.StableBlockIds
import eu.kanade.translation.engines.translator.contextual.TranslationBlockFilters
import eu.kanade.translation.engines.translator.contextual.TranslationContextChunk
import eu.kanade.translation.engines.translator.contextual.TranslationContextChunkPlanner
import eu.kanade.translation.engines.translator.contextual.TranslationResponseFaithfulness
import eu.kanade.translation.engines.translator.contextual.applyBatchToChunk
import eu.kanade.translation.engines.translator.retry.AiChunkOutcome
import eu.kanade.translation.engines.translator.retry.translateAiChunkWithAdaptiveRetry
import eu.kanade.translation.model.PageTranslation

/**
 * Base abstraction for AI / LLM translators.
 */
abstract class AiTranslator : BaseTranslator(), ContextualTextTranslator {

    /**  Certified accounting contract for final model request input tokens. */
    open val inputAccountingContract: InputAccountingContract? get() = null

    // ------------------------------------------------------------------
    // Typed structured-completion transport.
    // Engines that expose a raw text completion opt in by overriding these
    // members. Typed failures are preserved. `promptText` is unsuitable
    // because it swallows every failure into an empty string.
    // ------------------------------------------------------------------

    /** The governor backend spelling for Batch admission keys, or null when the engine has no analysis transport. */
    open val analysisBackendId: String? get() = null

    /** The model identity frozen into the analyzer provenance. */
    open val analysisModelId: String? get() = null

    /** Opaque credential signature; never a raw credential. */
    open val analysisCredentialScope: String? get() = null

    /**
     * ONE raw text completion (single attempt — the caller owns admission and
     * retry through the shared governor + root budget). Failures are typed
     * ([ProviderFailureException]); raw transport errors must be mapped.
     */
    open suspend fun postStructuredAnalysisRaw(
        systemPrompt: String,
        userPrompt: String,
        maxOutputTokens: Int,
    ): String = throw ProviderFailureException(
        ProviderFailure(
            kind = ProviderFailureKind.CONFIGURATION,
            retryability = ProviderFailureRetryability.TERMINAL,
            safeSummary = "engine has no structured-analysis transport",
        ),
    )

    protected open val maxOutputTokensLimit: Int get() = 8192

    protected open val chunkPlannerProfile: TranslationContextChunkPlanner.Profile
        get() = TranslationContextChunkPlanner.Profile.DEFAULT

    override suspend fun translate(pages: MutableMap<String, PageTranslation>) {
        val linkedPages = LinkedHashMap(pages)
        val hasTranslatableText = linkedPages.values.any { page ->
            page.blocks.any { it.text.isNotBlank() }
        }
        if (!hasTranslatableText) return

        val pageIndexes = LinkedHashMap<String, Int>(linkedPages.size)
        var pageOrdinal = 0
        linkedPages.forEach { (pageKey, page) ->
            pageIndexes[pageKey] = pageOrdinal
            StableBlockIds.assign(page, pageOrdinal)
            pageOrdinal++
        }

        val planResult = TranslationContextChunkPlanner.plan(
            pages = linkedPages,
            requestedOutputTokens = maxOutputTokensLimit,
            profile = chunkPlannerProfile,
            pageIndexes = pageIndexes,
            sourceLanguageCode = fromLang.code,
            targetLanguageCode = toLang.code,
        )
        if (planResult.chunks.isEmpty() && planResult.rejectedPages.isNotEmpty()) {
            throw ProviderFailureException(
                ProviderFailure(
                    kind = ProviderFailureKind.CONFIGURATION,
                    retryability = ProviderFailureRetryability.TERMINAL,
                    safeSummary = planResult.rejectedPages.values.first(),
                ),
            )
        }

        val blocksByStableId = HashMap<String, eu.kanade.translation.model.TranslationBlock>()
        linkedPages.values.forEach { page ->
            page.blocks.forEach { block ->
                block.blockId?.let { id -> blocksByStableId[id] = block }
            }
        }

        var rollingContext = ""
        for (rawChunk in planResult.chunks) {
            val chunkWithContext = TranslationContextChunkPlanner.withRollingContext(
                chunk = rawChunk,
                rollingContext = rollingContext,
                requestedOutputTokens = maxOutputTokensLimit,
                profile = chunkPlannerProfile,
            )
            val outcome = translateAiChunkWithAdaptiveRetry(
                translator = this,
                chunk = chunkWithContext,
                requestedOutputTokens = maxOutputTokensLimit,
                profile = chunkPlannerProfile,
                label = chunkWithContext.pages.keys.joinToString("|"),
            )
            outcome.blockTranslations.forEach { (stableId, translatedText) ->
                val target = blocksByStableId[stableId] ?: return@forEach
                if (target.userEditedAt != null) return@forEach
                target.translation = OcrArtifactSanitizer.sanitize(translatedText)
            }
            when (outcome) {
                is AiChunkOutcome.Complete -> {
                    val translatedViews = chunkWithContext.pages.mapValues { (key, _) -> linkedPages.getValue(key) }
                    rollingContext = TranslationContextChunkPlanner.updateRollingContext(rollingContext, translatedViews)
                }
                is AiChunkOutcome.Terminal -> {
                    TranslationBlockFilters.removeWatermarkBlocks(pages)
                    throw ProviderFailureException(outcome.failure)
                }
                is AiChunkOutcome.Paused -> {
                    TranslationBlockFilters.removeWatermarkBlocks(pages)
                    throw ProviderFailureException(outcome.failure)
                }
            }
        }
        TranslationBlockFilters.removeWatermarkBlocks(pages)
        if (planResult.rejectedPages.isNotEmpty()) {
            throw ProviderFailureException(
                ProviderFailure(
                    kind = ProviderFailureKind.CONFIGURATION,
                    retryability = ProviderFailureRetryability.TERMINAL,
                    safeSummary = planResult.rejectedPages.values.first(),
                ),
            )
        }
    }

    override suspend fun translateContextual(chunk: TranslationContextChunk): ContextualTranslationBatch {
        val batch = translateContextualStructured(chunk)
        val responseRefused = batch.validationErrors.any { it == STRUCTURAL_REFUSAL_DIAGNOSTIC } ||
            batch.results.any { result ->
                TranslationResponseFaithfulness.isStructuralRefusal(
                    OcrArtifactSanitizer.sanitize(result.text),
                )
            }
        if (responseRefused) {
            throw ProviderFailureException(
                ProviderFailure(
                    kind = ProviderFailureKind.REFUSAL,
                    retryability = ProviderFailureRetryability.TERMINAL,
                    safeSummary = "Provider refused translation request",
                ),
            )
        }
        applyBatchToChunk(chunk, batch)
        return batch
    }
}
