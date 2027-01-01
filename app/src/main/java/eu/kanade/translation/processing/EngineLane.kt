package eu.kanade.translation.processing

import android.content.Context
import androidx.annotation.VisibleForTesting
import eu.kanade.translation.engines.inpainting.InpaintStampDecision
import eu.kanade.translation.engines.inpainting.InpaintingHardwareOverride
import eu.kanade.translation.engines.inpainting.InpaintingMode
import eu.kanade.translation.engines.translator.TextTranslator
import eu.kanade.translation.engines.translator.TranslationEngineBuilder
import eu.kanade.translation.engines.vision.ocr.OcrModelCatalog
import eu.kanade.translation.engines.vision.ocr.PageRecognitionEngine
import eu.kanade.translation.engines.vision.ocr.RoiPageRecognitionEngine
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.TextTranslatorLanguage
import eu.kanade.translation.processing.execution.NativeRunQuarantine
import eu.kanade.translation.util.ShortHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.OcrModel
import tachiyomi.domain.translation.TranslationPreferences
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns native-engine creation, cached instances, native-permit admission, and
 * engine lifecycle. Translator borrow tracking lets the stop path observe
 * in-flight processor work. [closeEngines] snapshots exact engine references and
 * closes those under the permit after a bounded grace period; a rebuild must
 * never observe the drain closing its new engines. The pipeline owns the
 * processing owner supplies the native run scope, quarantine, in-flight page set, and [onPageStuck] callback.
 */
internal class EngineLane(
    private val context: Context,
    private val translationPreferences: TranslationPreferences,
    private val nativeRunQuarantine: NativeRunQuarantine,
    private val inFlightPageKeys: MutableSet<String>,
    private val onPageStuck: () -> ((chapterId: Long?, pageKey: String) -> Unit)?,
    // Bounds the translator borrow drain; production uses the native run scope.
    private val drainGraceMs: Long = ENGINE_DRAIN_GRACE_MS,
    private val drainScope: CoroutineScope? = null,
    private val translatorFactory: (TextRecognizerLanguage, TextTranslatorLanguage) -> TextTranslator =
        { fromLang, toLang -> TranslationEngineBuilder.build(translationPreferences, fromLang, toLang) },
    private val testState: TestState? = null,
) {

    @VisibleForTesting
    internal data class TestState(
        val fromLang: TextRecognizerLanguage,
        val ocrModel: OcrModel,
        val readingOrder: tachiyomi.domain.translation.TranslationReadingOrder,
        val inpaintingMode: InpaintingMode,
        val translator: TextTranslator,
        val recognitionEngine: PageRecognitionEngine,
        val translatorSignature: EngineSignature,
        val neuralInpaintModel: NeuralInpaintModel = NeuralInpaintModel.DEFAULT,
        val inpaintingHardwareOverride: InpaintingHardwareOverride = InpaintingHardwareOverride.CPU,
    )

    internal companion object {
        @VisibleForTesting
        internal fun createForTesting(
            context: Context,
            translationPreferences: TranslationPreferences,
            nativeRunQuarantine: NativeRunQuarantine,
            inFlightPageKeys: MutableSet<String>,
            onPageStuck: () -> ((chapterId: Long?, pageKey: String) -> Unit)?,
            drainGraceMs: Long,
            drainScope: CoroutineScope,
            translatorFactory: (TextRecognizerLanguage, TextTranslatorLanguage) -> TextTranslator,
            state: TestState,
        ): EngineLane = EngineLane(
            context = context,
            translationPreferences = translationPreferences,
            nativeRunQuarantine = nativeRunQuarantine,
            inFlightPageKeys = inFlightPageKeys,
            onPageStuck = onPageStuck,
            drainGraceMs = drainGraceMs,
            drainScope = drainScope,
            translatorFactory = translatorFactory,
            testState = state,
        )

        @VisibleForTesting
        internal fun shouldRebuildRecognitionForInpainting(
            oldMode: InpaintingMode,
            newMode: InpaintingMode,
            oldModel: NeuralInpaintModel,
            newModel: NeuralInpaintModel,
            oldHardwareOverride: InpaintingHardwareOverride = InpaintingHardwareOverride.CPU,
            newHardwareOverride: InpaintingHardwareOverride = InpaintingHardwareOverride.CPU,
        ): Boolean = oldMode != newMode || oldModel != newModel || oldHardwareOverride != newHardwareOverride

        /**
         * Engine teardown uses a short drain grace. If it expires, the epoch
         * guard retries the racing page against a rebuilt translator exactly
         * once. Waiting for the full provider-call budget after Stop would delay
         * native-memory release, so bounded memory takes priority over the rare
         * extra paid call. Provider draining uses a longer budget aligned with
         * its call chain.
         */
        const val ENGINE_DRAIN_GRACE_MS = 5_000L
    }

    private data class PermitHolder(val pageKey: String)

    @Volatile
    private var permitHolder: PermitHolder? = null

    // ------------------------------------------------------------------
    // Engine epoch and translator borrow registry.
    // ------------------------------------------------------------------

    /**
     * Bumped ONLY by [closeEngines] — the moment the cached instances are (or may
     * soon be) torn down. Rebuilds do NOT bump it: they are permit-ordered under
     * the rebuild mutex and produce a coherent new pair. Distinct from the
     * quarantine's `generation` and the scheduler's `chapterCancellationEpochs`.
     */
    private val engineEpoch = AtomicLong(0L)

    /** Current engine epoch; captured next to `textTranslator` at the borrow site. */
    internal fun currentEngineEpoch(): Long = engineEpoch.get()

    /**
     * Number of in-flight translator borrows (the single page boundary
     * [eu.kanade.translation.processing.TranslationProcessor]
     * translation operation. This is what makes "in-flight reader
     * work" observable to the stop path; bounded to one int.
     */
    private val translatorUseCount = AtomicInteger(0)

    /** Signalled (event-driven, no polling) whenever the count drops back to zero. */
    private val drainWaiters = CopyOnWriteArrayList<CompletableDeferred<Unit>>()

    internal fun beginTranslatorUse() {
        translatorUseCount.incrementAndGet()
    }

    internal fun endTranslatorUse() {
        if (translatorUseCount.decrementAndGet() == 0) {
            drainWaiters.forEach { it.complete(Unit) }
            drainWaiters.clear()
        }
    }

    internal fun permitHolderPageKeySnapshot(): String? = permitHolder?.pageKey

    internal suspend fun <T> withNativeLane(
        timeoutMs: Long,
        chapterId: Long?,
        chapterName: String,
        pageKey: String,
        onTimeout: suspend () -> Unit,
        block: suspend () -> T,
    ): T? {
        val holder = PermitHolder(pageKey)
        permitHolder = holder
        return try {
            val outcome = nativeRunQuarantine.run(
                chapter = chapterName,
                pageKey = pageKey,
                timeoutMs = timeoutMs,
                onTimeout = { _ ->
                    // Whole-chain adapter (plan §4): the timeout marker,
                    // the onPageStuck getter, and the listener invoke are
                    // each protected so NO callback failure can escape
                    // into [NativeRunQuarantine.run] and bypass its
                    // real-exit wait — a non-cancellation throw there
                    // would release native admission while the timed-out
                    // block is still running. The marker runs under
                    // NonCancellable so a caller cancellation cannot abort
                    // it half-done; a CancellationException raised BY a
                    // callback still propagates (never suppressed) — the
                    // quarantine then holds admission through the actual
                    // block exit, so cancellation causes no early release
                    // either. markerCompleted is logged truthfully.
                    withContext(NonCancellable) {
                        var markerCompleted = false
                        try {
                            onTimeout()
                            markerCompleted = true
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            logcat(LogPriority.ERROR, failure) {
                                "TachiyomiAT native timeout marker failed: " +
                                    "chapter=$chapterName pageKey=$pageKey markerCompleted=false"
                            }
                        } finally {
                            logcat(if (markerCompleted) LogPriority.INFO else LogPriority.WARN) {
                                "TachiyomiAT native timeout callback chain: " +
                                    "chapter=$chapterName pageKey=$pageKey markerCompleted=$markerCompleted"
                            }
                        }
                        try {
                            onPageStuck()?.invoke(chapterId, pageKey)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            logcat(LogPriority.ERROR, failure) {
                                "TachiyomiAT onPageStuck listener failed: " +
                                    "chapter=$chapterName pageKey=$pageKey"
                            }
                        }
                    }
                },
                block = block,
            )
            when (outcome) {
                is NativeRunQuarantine.Outcome.Accepted -> outcome.value
                is NativeRunQuarantine.Outcome.TimedOut -> null
            }
        } finally {
            if (permitHolder === holder) permitHolder = null
        }
    }

    private val rebuildMutex = kotlinx.coroutines.sync.Mutex()

    @Volatile
    internal var currentFromLang: TextRecognizerLanguage
        private set

    @Volatile
    internal var currentOcrModel: OcrModel
        private set

    // RoiPageRecognitionEngine caches the resolved reading order once per instance,
    // so a runtime flip requires a recognition rebuild — same logic as fromLang/ocrModel.
    @Volatile
    internal var currentReadingOrder: tachiyomi.domain.translation.TranslationReadingOrder
        private set

    @Volatile
    private var currentIgnoreWatermarks: Boolean = true

    @Volatile
    private var currentDiagnostics: Boolean = false

    // @Volatile: these are reassigned from a translation coroutine (language change) and
    // read/closed from closeEngines() WITHOUT the permit (stop() on the main thread), so a
    // race must read a consistent reference, not a half-published one.
    @Volatile
    internal var textTranslator: TextTranslator
        private set

    @Volatile
    internal var recognitionEngine: PageRecognitionEngine
        private set

    @Volatile
    internal var currentInpaintingMode: InpaintingMode
        private set

    @Volatile
    internal var currentNeuralInpaintModel: NeuralInpaintModel
        private set

    @Volatile
    internal var currentInpaintingHardwareOverride: InpaintingHardwareOverride
        private set

    @Volatile
    private var requestedInpaintingHardwareOverride: InpaintingHardwareOverride = InpaintingHardwareOverride.CPU

    // Snapshot of EVERY config dimension used to build textTranslator. The rebuild gate
    // compares a fresh signature so changing engine category, provider, key, model, temp,
    // max-tokens, reading-order, or languages forces a rebuild — not just
    // language changes. Without this the cached AI translator (which captures key/model/temp
    // at construction and never re-reads prefs) survives a stop+reconfigure+restart. readingOrder
    // MUST be included because it's cached at construction too. apiKeyHash is a
    // short non-reversible digest so secrets are never stored/logged.
    @Volatile
    internal var currentTranslatorSignature: EngineSignature
        private set

    /**
     * Captures the full set of preferences that determine which [TextTranslator]
     * gets built. Two equal signatures guarantee the cached translator reflects
     * exactly this configuration; any difference means a rebuild is required.
     */
    internal data class EngineSignature(
        val category: tachiyomi.domain.translation.TranslationEngineCategory,
        val standardEngine: tachiyomi.domain.translation.StandardEngine,
        val aiEngine: tachiyomi.domain.translation.AiEngine,
        val apiKeyHash: String,
        val baseUrl: String,
        val modelName: String,
        val temperature: String,
        val maxTokens: String,
        val readingOrder: tachiyomi.domain.translation.TranslationReadingOrder,
        val fromLang: TextRecognizerLanguage,
        val toLang: TextTranslatorLanguage,
        val deeplApiKeyHash: String = "",
        val azureApiKeyHash: String = "",
        val azureRegion: String = "",
        val geminiThinkingMode: tachiyomi.domain.translation.GeminiThinkingMode = tachiyomi.domain.translation.GeminiThinkingMode.DISABLED,
        val glossaryHash: String = "",
        val autoDetectScript: Boolean = true,
    )

    private fun prefString(fallback: String = "", block: () -> String): String =
        try {
            (block() as Any?) as? String ?: fallback
        } catch (_: ClassCastException) {
            fallback
        }

    private fun prefBoolean(fallback: Boolean, block: () -> Boolean): Boolean =
        try {
            (block() as Any?) as? Boolean ?: fallback
        } catch (_: ClassCastException) {
            fallback
        }

    private inline fun <reified E : Enum<E>> prefEnum(fallback: E, block: () -> E): E =
        try {
            (block() as Any?) as? E ?: fallback
        } catch (_: ClassCastException) {
            fallback
        }

    /**
     * Reads every engine-selection preference live and folds it into an
     * [EngineSignature]. Called at the top of each translate path so the rebuild
     * gate sees the user's current configuration, not whatever was selected when
     * the singleton was first constructed.
     */
    private fun computeTranslatorSignature(
        fromLang: TextRecognizerLanguage,
        toLang: TextTranslatorLanguage,
    ): EngineSignature {
        val aiEngine = prefEnum(tachiyomi.domain.translation.AiEngine.entries.first()) {
            translationPreferences.translationAiEngine().get()
        }
        return EngineSignature(
            category = prefEnum(tachiyomi.domain.translation.TranslationEngineCategory.entries.first()) {
                translationPreferences.translationEngineCategory().get()
            },
            standardEngine = prefEnum(tachiyomi.domain.translation.StandardEngine.entries.first()) {
                translationPreferences.translationStandardEngine().get()
            },
            aiEngine = aiEngine,
            apiKeyHash = ShortHash.hash(prefString { translationPreferences.translationAiApiKey(aiEngine).get() }),
            baseUrl = prefString { translationPreferences.translationAiBaseUrlLmStudio().get() },
            modelName = prefString { translationPreferences.translationAiModel(aiEngine).get() },
            temperature = prefString { translationPreferences.translationAiTemperature().get() },
            maxTokens = prefString { translationPreferences.translationAiOutputTokens().get() },
            readingOrder = prefEnum(tachiyomi.domain.translation.TranslationReadingOrder.AUTO) {
                translationPreferences.translationReadingOrder().get()
            },
            fromLang = fromLang,
            toLang = toLang,
            deeplApiKeyHash = ShortHash.hash(prefString { translationPreferences.translationDeeplApiKey().get() }),
            azureApiKeyHash = ShortHash.hash(prefString { translationPreferences.translationAzureApiKey().get() }),
            azureRegion = prefString { translationPreferences.translationAzureRegion().get() },
            geminiThinkingMode = prefEnum(tachiyomi.domain.translation.GeminiThinkingMode.DISABLED) {
                translationPreferences.translationGeminiThinkingMode().get()
            },
            glossaryHash = ShortHash.hash(prefString { translationPreferences.translationGlossary().get() }),
            autoDetectScript = prefBoolean(true) { translationPreferences.translationAutoDetectScript().get() },
        )
    }

    @Volatile
    private var enginesClosed = false

    init {
        val testState = testState
        if (testState != null) {
            currentFromLang = testState.fromLang
            currentOcrModel = testState.ocrModel
            currentReadingOrder = testState.readingOrder
            currentInpaintingMode = testState.inpaintingMode
            currentNeuralInpaintModel = testState.neuralInpaintModel
            currentInpaintingHardwareOverride = testState.inpaintingHardwareOverride
            requestedInpaintingHardwareOverride = testState.inpaintingHardwareOverride
            textTranslator = testState.translator
            recognitionEngine = testState.recognitionEngine
            currentTranslatorSignature = testState.translatorSignature
        } else {
            // Defer heavy ONNX / MLKit / translator instantiation out of the constructor
            // (which runs on the Main thread when a ViewModel first resolves TranslationManager).
            // Marking enginesClosed = true ensures ensureEnginesBuiltFor() constructs the real
            // recognition engine and translator lazily off the Main thread on first translation.
            enginesClosed = true
            currentFromLang = TextRecognizerLanguage.JAPANESE
            currentOcrModel = OcrModel.MLKIT
            currentInpaintingMode = InpaintingMode.FAST
            currentNeuralInpaintModel = NeuralInpaintModel.DEFAULT
            currentInpaintingHardwareOverride = InpaintingHardwareOverride.CPU
            currentReadingOrder = tachiyomi.domain.translation.TranslationReadingOrder.AUTO
            recognitionEngine = object : PageRecognitionEngine {
                override suspend fun analyze(bitmap: android.graphics.Bitmap): PageTranslation {
                    throw IllegalStateException("Recognition engine not initialized yet")
                }
                override fun close() {}
            }
            textTranslator = object : TextTranslator {
                override val fromLang = TextRecognizerLanguage.JAPANESE
                override val toLang = TextTranslatorLanguage.ENGLISH
                override suspend fun translate(pages: MutableMap<String, PageTranslation>) {
                    throw IllegalStateException("Translation pipeline not initialized yet")
                }
                override fun close() {}
            }
            currentTranslatorSignature = computeTranslatorSignature(
                currentFromLang,
                TextTranslatorLanguage.ENGLISH,
            )
        }
    }

    internal fun inpaintingModeFromPref(): InpaintingMode =
        InpaintingMode.fromPref(translationPreferences.translationInpaintingMode().get())

    internal fun neuralInpaintModelFromPref(): NeuralInpaintModel =
        translationPreferences.translationInpaintingNeuralModel().get()

    internal fun setInpaintingHardwareOverride(override: InpaintingHardwareOverride) {
        requestedInpaintingHardwareOverride = override
    }

    /** Neural availability is unknown until the recognition engine is built. */
    internal fun inpaintingStampDecision(): InpaintStampDecision {
        val mode = inpaintingModeFromPref()
        val neuralReady = (recognitionEngine as? RoiPageRecognitionEngine)?.neuralInpaintAvailable()
        return InpaintStampDecision(mode, neuralReady, neuralInpaintModelFromPref())
    }

    private fun createRecognitionEngine(
        lang: TextRecognizerLanguage,
        ocrModel: OcrModel,
        mode: InpaintingMode,
        neuralModel: NeuralInpaintModel,
        hardwareOverride: InpaintingHardwareOverride,
    ): PageRecognitionEngine {
        if (testState != null) {
            return testState.recognitionEngine
        }
        val onnx = RoiPageRecognitionEngine(
            context,
            lang,
            ocrModel,
            mode,
            neuralModel,
            hardwareOverride,
        )
        if (onnx.isAvailable) {
            logcat(LogPriority.INFO) { "Using ONNX recognition engine for $lang with OCR model $ocrModel" }
            return onnx
        }
        onnx.close()
        throw IllegalStateException("ONNX recognition unavailable for $lang/$ocrModel")
    }

    /**
     * Warms up the recognition engine before it enters page processing.
     */
    internal suspend fun warmUp() {
        (recognitionEngine as? RoiPageRecognitionEngine)?.warmUp()
    }

    internal fun closeEngines(onClosed: (() -> Unit)? = null) {
        // A stop invalidates cached engines immediately, but actual teardown may
        // only happen while no admitted native call is alive. If the lane is
        // occupied, the next admitted call rebuilds after the real native exit.
        enginesClosed = true
        engineEpoch.incrementAndGet()
        // Snapshot the engine references at close time and close those objects —
        // a one-shot drain that
        // fires after a rebuild must never kill the NEW engines. The [enginesClosed]
        // flag stays the rebuild authority.
        val recognitionToClose = recognitionEngine
        val translatorToClose = textTranslator
        val drained = CompletableDeferred<Unit>()
        // Publish waiter BEFORE checking count so an in-flight endTranslatorUse()
        // dropping to 0 cannot slip past without signalling.
        drainWaiters.add(drained)
        if (translatorUseCount.get() == 0 || drainGraceMs <= 0L) {
            drainWaiters.remove(drained)
            // Fast path (idle lane, today's behavior) or a zero/expired-by-config
            // grace: close synchronously.
            closeEnginesNow(recognitionToClose, translatorToClose, onClosed)
            return
        }
        val scope = drainScope
        if (scope == null) {
            drainWaiters.remove(drained)
            closeEnginesNow(recognitionToClose, translatorToClose, onClosed)
            return
        }
        // Bounded NON-BLOCKING borrow drain (stop callers are on the main thread;
        // nothing joins): await the borrow release event, then close the SNAPSHOTTED
        // engines. Grace expiry closes anyway.
        scope.launch {
            var drainedInTime = true
            try {
                withTimeout(drainGraceMs) { drained.await() }
            } catch (_: TimeoutCancellationException) {
                drainedInTime = false
                logcat(LogPriority.WARN) {
                    "TachiyomiAT engine drain grace expired: graceMs=$drainGraceMs — closing the " +
                        "engines under the in-flight borrow (the epoch guard retries the racing page)"
                }
            } finally {
                drainWaiters.remove(drained)
            }
            if (drainedInTime) {
                logcat(LogPriority.INFO) {
                    "TachiyomiAT engine close drained: borrow ended, closing the snapshotted engines"
                }
            }
            closeEnginesNow(recognitionToClose, translatorToClose, onClosed)
        }
    }

    /** Closes the given engine references when the native lane is momentarily idle. */
    private fun closeEnginesNow(
        recognitionToClose: PageRecognitionEngine,
        translatorToClose: TextTranslator,
        onClosed: (() -> Unit)? = null,
    ) {
        val closedNow = nativeRunQuarantine.tryRunExclusive {
            inFlightPageKeys.clear()
            try {
                recognitionToClose.close()
            } catch (_: Exception) {}
            try {
                translatorToClose.close()
            } catch (_: Exception) {}
        }
        if (closedNow) {
            onClosed?.invoke()
            return
        }
        val scope = drainScope
        if (scope != null) {
            logcat(LogPriority.WARN) {
                "TachiyomiAT engine close deferred until native quarantine exits"
            }
            scope.launch {
                nativeRunQuarantine.runExclusive {
                    inFlightPageKeys.clear()
                    try {
                        recognitionToClose.close()
                    } catch (_: Exception) {}
                    try {
                        translatorToClose.close()
                    } catch (_: Exception) {}
                }
                onClosed?.invoke()
            }
        } else {
            logcat(LogPriority.WARN) {
                "TachiyomiAT engine close deferred: reason=native invocation still alive"
            }
        }
    }

    /**
     * Rebuilds only the translator for the epoch guard's single retry. The HTTP
     * translate phase runs outside the native permit and has no native needs,
     * so this repairs only the closed translator. The full recognition and
     * translator rebuild remains the authority for the next admitted invocation;
     * [enginesClosed] is intentionally not reset here. The replacement comes
     * from [translatorFactory] (production:
     * the same `TranslationEngineBuilder` the rebuild gate uses), so the retry
     * never re-uses the closed instance.
     */
    internal suspend fun ensureTranslatorRebuiltForEpochRetry(
        fromLang: TextRecognizerLanguage,
        toLang: TextTranslatorLanguage,
    ) = rebuildMutex.withLock {
        if (!enginesClosed) return@withLock
        val retired = textTranslator
        withContext(Dispatchers.IO) {
            try {
                retired.close()
            } catch (_: Exception) {}
        }
        textTranslator = translatorFactory(fromLang, toLang)
        currentTranslatorSignature = computeTranslatorSignature(fromLang, toLang)
        logcat(LogPriority.INFO) {
            "TachiyomiAT D7 epoch retry: rebuilt the closed translator for the in-flight HTTP phase"
        }
    }

    /**
     * rebuild the recognition engine + text translator when the
     * current configuration (languages, OCR model, engine signature, or a prior
     * closeEngines()) differs from the cached instances. Shared by the per-page
     * path and the staged batch path so both honor the same rebuild gate without
     * duplicating the (subtle) signature/OcrModel logic.
     *
     * Reads every engine-selection preference live and is idempotent: a no-op
     * when the cached instances already match. Call it at the top of each
     * translation entry point before touching [recognitionEngine] / [textTranslator].
     */
    internal suspend fun ensureEnginesBuiltFor(
        fromLang: TextRecognizerLanguage,
        toLang: TextTranslatorLanguage,
        runScopedOcrModel: OcrModel? = null,
    ) = rebuildMutex.withLock {
        val selectedOcrModel = runScopedOcrModel ?: OcrModelCatalog.selectedModel(translationPreferences, fromLang)
        val desiredInpaintingMode = inpaintingModeFromPref()
        val desiredNeuralInpaintModel = neuralInpaintModelFromPref()
        val desiredInpaintingHardwareOverride = requestedInpaintingHardwareOverride
        val desiredReadingOrder = translationPreferences.translationReadingOrder().get()
        val desiredIgnoreWatermarks = translationPreferences.translationIgnoreScanlatorWatermarks().get()
        val desiredDiagnostics = translationPreferences.translationDiagnostics().get()
        val rebuildClosedEngines = enginesClosed
        val shouldRebuildRecognition = rebuildClosedEngines ||
            fromLang != currentFromLang ||
            selectedOcrModel != currentOcrModel ||
            shouldRebuildRecognitionForInpainting(
                oldMode = currentInpaintingMode,
                newMode = desiredInpaintingMode,
                oldModel = currentNeuralInpaintModel,
                newModel = desiredNeuralInpaintModel,
                oldHardwareOverride = currentInpaintingHardwareOverride,
                newHardwareOverride = desiredInpaintingHardwareOverride,
            ) ||
            desiredReadingOrder != currentReadingOrder ||
            desiredIgnoreWatermarks != currentIgnoreWatermarks ||
            desiredDiagnostics != currentDiagnostics
        if (shouldRebuildRecognition) {
            val retiredRecognition = recognitionEngine
            nativeRunQuarantine.runExclusive {
                runCatching { retiredRecognition.close() }
            }
            currentFromLang = fromLang
            currentOcrModel = selectedOcrModel
            currentInpaintingMode = desiredInpaintingMode
            currentNeuralInpaintModel = desiredNeuralInpaintModel
            currentInpaintingHardwareOverride = desiredInpaintingHardwareOverride
            currentReadingOrder = desiredReadingOrder
            currentIgnoreWatermarks = desiredIgnoreWatermarks
            currentDiagnostics = desiredDiagnostics
            recognitionEngine = createRecognitionEngine(
                fromLang,
                currentOcrModel,
                currentInpaintingMode,
                currentNeuralInpaintModel,
                currentInpaintingHardwareOverride,
            )
        }
        // Rebuild the translator whenever the full engine configuration differs — not just
        // on language change. The AI translators capture these at construction and never re-read.
        val desiredSignature = computeTranslatorSignature(fromLang, toLang)
        if (rebuildClosedEngines || desiredSignature != currentTranslatorSignature) {
            withContext(Dispatchers.IO) { textTranslator.close() }
            textTranslator = translatorFactory(fromLang, toLang)
            currentTranslatorSignature = desiredSignature
        }
        if (rebuildClosedEngines) {
            enginesClosed = false
        }
    }
}
