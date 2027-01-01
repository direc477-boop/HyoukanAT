package eu.kanade.translation.processing

import com.hippo.unifile.UniFile
import eu.kanade.translation.coordinator.BatchTranslationCoordinator
import eu.kanade.translation.engines.translator.TextTranslator
import eu.kanade.translation.engines.vision.ocr.PageRecognitionEngine
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.PageTranslationView
import eu.kanade.translation.model.StageStatus
import eu.kanade.translation.model.detachedCopy
import eu.kanade.translation.model.isColorizeOnlyComplete
import eu.kanade.translation.model.isTextlessTerminal
import eu.kanade.translation.model.toDraft
import eu.kanade.translation.persistence.ChapterTranslationStore
import eu.kanade.translation.persistence.PageWriteOrigin
import eu.kanade.translation.processing.planning.BatchExpectedFingerprints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.InputStream

/**
 * Ordered batch translation coordinator for full chapter execution.
 *
 * Architecture:
 * 1. Ordered source inventory -> pre-register totals in [ChapterTranslationStore].
 * 2. Durable progress rebuilding: scans existing valid committed page bundles and skips them.
 * 3. Full-chapter OCR barrier: detects and recognizes text across all remaining pages first.
 * 4. Bounded 2-task concurrency: translation chunk loop and sequential inpainting loop overlap.
 * 5. Fail-closed resume safety: errors or cancellation never wipe committed bundles on disk.
 */
internal class BatchPageOperation(
    private val processor: TranslationProcessor,
    private val recognitionEngineProvider: () -> PageRecognitionEngine,
    private val translatorProvider: () -> TextTranslator,
    private val prepareEngines: suspend () -> Unit = {},
    private val expectedFingerprintsProvider: (() -> BatchExpectedFingerprints?)? = null,
) {

    data class Progress(
        val chapterKey: String,
        val completedPages: Int,
        val totalPages: Int,
        val currentStage: String,
        val isFinished: Boolean = false,
        val error: String? = null,
    ) {
        val fraction: Float get() = if (totalPages > 0) completedPages.toFloat() / totalPages else 0f
    }

    /**
     * Runs the page stages for one admitted chapter. Queue admission, active-run state, and the
     * progress flow remain owned by [BatchTranslationCoordinator].
     */
    suspend fun execute(
        chapterKey: String,
        orderedPageKeys: List<String>,
        streamProvider: (String) -> InputStream,
        store: ChapterTranslationStore,
        progress: MutableStateFlow<Progress>,
        companionDir: UniFile? = null,
        inpaintingEnabled: Boolean = true,
        chunkSize: Int = 5,
        onProgress: ((Progress) -> Unit)? = null,
        colorizeOnly: Boolean = false,
        prepareStream: (suspend (String) -> Unit)? = null,
        stagedLowRam: Boolean = false,
    ): Progress = when {
        colorizeOnly -> executeColorizeOnly(
            chapterKey = chapterKey,
            orderedPageKeys = orderedPageKeys,
            streamProvider = streamProvider,
            store = store,
            companionDir = companionDir,
            progress = progress,
            onProgress = onProgress,
            prepareStream = prepareStream,
        )
        stagedLowRam -> executeBatchStaged(
            chapterKey = chapterKey,
            orderedPageKeys = orderedPageKeys,
            streamProvider = streamProvider,
            store = store,
            companionDir = companionDir,
            inpaintingEnabled = inpaintingEnabled,
            chunkSize = chunkSize,
            progress = progress,
            onProgress = onProgress,
        )
        else -> executeBatch(
            chapterKey = chapterKey,
            orderedPageKeys = orderedPageKeys,
            streamProvider = streamProvider,
            store = store,
            companionDir = companionDir,
            inpaintingEnabled = inpaintingEnabled,
            chunkSize = chunkSize,
            progress = progress,
            onProgress = onProgress,
        )
    }

    /**
     * Colorize-only pass: decode each original page and colorize it directly —
     * no OCR barrier, no translation, no inpaint, no translator/OCR engine
     * preparation (colorization inits lazily). Pages already carrying real OCR
     * data are never clobbered; colorized-from-original pages are the resume
     * scan's completed set. [prepareStream] is awaited before each decode so a
     * streamed chapter's page can be fetched from its source on demand.
     *
     * A per-page colorization failure (decode, engine, upscale, commit) is
     * isolated: the page is durably marked FAILED with [PageTranslation.coloringError]
     * and the run continues, because each page's colorization is independent
     * work. The chapter then completes as READY_WITH_WARNINGS (see
     * [BatchProgressReconciler.reconcileFlaggedCompleted]) and the failed pages
     * retry on the next colorize run. Only RUN-LEVEL failures — the colorization
     * runtime being unavailable, or a streamed page that cannot be fetched from
     * the source (transient, affects every remaining page) — end the run early.
     */
    private suspend fun executeColorizeOnly(
        chapterKey: String,
        orderedPageKeys: List<String>,
        streamProvider: (String) -> InputStream,
        store: ChapterTranslationStore,
        companionDir: UniFile?,
        progress: MutableStateFlow<Progress>,
        onProgress: ((Progress) -> Unit)?,
        prepareStream: (suspend (String) -> Unit)? = null,
    ): Progress {
        val totalCount = orderedPageKeys.size
        val currentState = store.state.value

        val completedKeys = orderedPageKeys.filter { key ->
            val page = currentState[key]
            // OCR-READY pages keep their real data (never clobbered). Coloring
            // reuse is NOT asserted here: identity-unverified coloring is
            // re-verified against the fresh decode fingerprint in the loop.
            page?.ocrStatus == StageStatus.READY
        }.toSet()

        var completedCount = completedKeys.size
        var failedCount = 0
        publish(progress, Progress(chapterKey, completedCount, totalCount, "RESUME_CHECK"), onProgress)
        logcat(LogPriority.INFO) {
            "BatchColorizeOnly: chapter $chapterKey has $completedCount/$totalCount pages already complete"
        }

        val remainingKeys = orderedPageKeys.filter { it !in completedKeys }
        if (remainingKeys.isEmpty()) {
            val finalProgress = Progress(chapterKey, totalCount, totalCount, "COMPLETED", isFinished = true)
            publish(progress, finalProgress, onProgress)
            return finalProgress
        }

        // First call builds the colorization runtime; absence (missing assets or
        // a failed session) is a chapter-level failure, not a per-page skip.
        val coloringEngine = processor.activeColorizationEngine()
        if (coloringEngine == null) {
            val err = "Colorization is disabled or its model is unavailable"
            logcat(LogPriority.ERROR) { "BatchColorizeOnly: $err for chapter $chapterKey" }
            val failProgress = Progress(chapterKey, completedCount, totalCount, "FAILED", isFinished = true, error = err)
            publish(progress, failProgress, onProgress)
            return failProgress
        }
        coloringEngine.resetChapterPalette()

        for (pageKey in remainingKeys) {
            try {
                prepareStream?.invoke(pageKey)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                val err = "Failed to fetch page image for $pageKey during colorize pass: ${t.message}"
                logcat(LogPriority.ERROR) { "BatchColorizeOnly: $err" }
                store.updatePageFromCurrentSnapshot(pageKey, "batch:colorize-fetch-failed") { current ->
                    (current ?: PageTranslation(sourceFileName = pageKey)).apply {
                        ocrStatus = StageStatus.SKIPPED
                        translationStatus = StageStatus.SKIPPED
                        inpaintStatus = StageStatus.SKIPPED
                        coloringStatus = StageStatus.FAILED
                        coloringError = err
                    }
                }
                val failProgress = Progress(chapterKey, completedCount, totalCount, "FAILED", isFinished = true, error = err)
                publish(progress, failProgress, onProgress)
                return failProgress
            }
            val decoded = try {
                processor.decodeImage(pageKey, { streamProvider(pageKey) }) { recognitionEngineProvider() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (deferred: LowMemoryDecodeDeferredException) {
                logcat(LogPriority.WARN, deferred) { "BatchColorizeOnly: deferred low-memory decode for $pageKey" }
                null
            }
            if (decoded == null) {
                val err = "Failed to decode page image for $pageKey during colorize pass"
                logcat(LogPriority.ERROR) { "BatchColorizeOnly: $err" }
                store.updatePageFromCurrentSnapshot(pageKey, "batch:colorize-decode-failed") { current ->
                    (current ?: PageTranslation(sourceFileName = pageKey)).apply {
                        ocrStatus = StageStatus.SKIPPED
                        translationStatus = StageStatus.SKIPPED
                        inpaintStatus = StageStatus.SKIPPED
                        coloringStatus = StageStatus.FAILED
                        coloringError = err
                    }
                }
                // Isolated page failure: the decode is page-local (corrupt or
                // oversized image), so remaining pages still get colored.
                failedCount++
                publish(progress, Progress(chapterKey, completedCount, totalCount, "COLORING"), onProgress)
                continue
            }
            // Reuse only identity-verified coloring: the stored fingerprint
            // must match the bytes just decoded; otherwise recolor.
            val prior = store.state.value[pageKey]
            if (
                prior?.isColorizeOnlyComplete == true &&
                prior.sourceFingerprint != null &&
                prior.sourceFingerprint == decoded.sourceFingerprint
            ) {
                processor.releaseDecoded(decoded)
                completedCount++
                publish(progress, Progress(chapterKey, completedCount, totalCount, "COLORING"), onProgress)
                continue
            }
            if (PageSpacerDetector.isBlankSpacerStrip(decoded.bitmap)) {
                val spacerPage = PageTranslation(sourceFileName = pageKey).apply {
                    imgWidth = decoded.bitmap.width.toFloat()
                    imgHeight = decoded.bitmap.height.toFloat()
                    originalImgWidth = decoded.originalWidth.toFloat()
                    originalImgHeight = decoded.originalHeight.toFloat()
                    decodeSampleSize = decoded.sampleSize
                    sourceFingerprint = decoded.sourceFingerprint
                    ocrStatus = StageStatus.READY
                    translationStatus = StageStatus.SKIPPED
                    inpaintStatus = StageStatus.SKIPPED
                    coloringStatus = StageStatus.SKIPPED
                    upscalingStatus = StageStatus.SKIPPED
                    originalImageFallback = true
                    updatedAt = System.currentTimeMillis()
                }
                processor.releaseDecoded(decoded)
                store.updatePageFromCurrentSnapshot(pageKey, "batch:colorize-spacer-skip") { spacerPage }
                completedCount++
                publish(progress, Progress(chapterKey, completedCount, totalCount, "COLORING"), onProgress)
                continue
            }
            val page = try {
                // Live indicator: holders and the batch tracker see the page
                // mid-run instead of only the final commit.
                store.markColorizeRunning(pageKey, "batch:colorize-running")
                PageTranslation(sourceFileName = pageKey).apply {
                    imgWidth = decoded.bitmap.width.toFloat()
                    imgHeight = decoded.bitmap.height.toFloat()
                    originalImgWidth = decoded.originalWidth.toFloat()
                    originalImgHeight = decoded.originalHeight.toFloat()
                    decodeSampleSize = decoded.sampleSize
                    sourceFingerprint = decoded.sourceFingerprint
                    ocrStatus = StageStatus.SKIPPED
                    translationStatus = StageStatus.SKIPPED
                    inpaintStatus = StageStatus.SKIPPED
                    originalImageFallback = true
                    updatedAt = System.currentTimeMillis()
                    val currentColoringEngine = processor.activeColorizationEngine() ?: coloringEngine
                    val upscaler = processor.activeUpscalingEngine()
                    processor.colorize(
                        pageKey = pageKey,
                        page = this,
                        coloringEngine = currentColoringEngine,
                        companionDir = if (upscaler != null) null else companionDir,
                        base = decoded.bitmap,
                        fromOriginal = true,
                    )
                    if (upscaler != null && coloringStatus == StageStatus.READY) {
                        try {
                            processor.upscale(pageKey, this, upscaler, companionDir)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (t: Throwable) {
                            if (t is VirtualMachineError || t is ThreadDeath) throw t
                            coloringStatus = StageStatus.FAILED
                            coloringError = t.message ?: "Upscaling failed"
                        }
                    }
                }
            } finally {
                processor.releaseDecoded(decoded)
            }

            val commit = try {
                processor.handOffColoredBitmapForDisplay(page)
                store.updatePageFromCurrentSnapshot(pageKey, "batch:colorize-commit") { page }
            } finally {
                processor.releasePageBitmaps(page)
            }
            if (commit is ChapterTranslationStore.PatchResult.Rejected || page.coloringStatus != StageStatus.READY) {
                val error = if (commit is ChapterTranslationStore.PatchResult.Rejected) {
                    "Failed to save colorized page $pageKey: ${commit.reason}"
                } else {
                    "Failed to colorize page $pageKey: ${page.coloringError ?: "no colorized image was produced"}"
                }
                logcat(LogPriority.ERROR) { "BatchColorizeOnly: $error" }
                // Isolated page failure: the page's durable state carries
                // coloringError (or the superseded RUNNING marker heals via
                // the stranded-page sweep). Keep coloring the rest.
                failedCount++
                publish(progress, Progress(chapterKey, completedCount, totalCount, "COLORING"), onProgress)
                continue
            }
            completedCount++
            publish(
                progress,
                Progress(chapterKey, completedCount, totalCount, "COLORING"),
                onProgress,
            )
        }

        // The terminal chapter status (TRANSLATED vs READY_WITH_WARNINGS vs
        // retryable ERROR) is derived from the store by the coordinator's
        // reconciler; a warning-free run and a run with isolated failures both
        // finish here instead of aborting the queue entry.
        val finalProgress = Progress(chapterKey, completedCount + failedCount, totalCount, "COMPLETED", isFinished = true)
        publish(progress, finalProgress, onProgress)
        return finalProgress
    }

    private suspend fun executeBatch(
        chapterKey: String,
        orderedPageKeys: List<String>,
        streamProvider: (String) -> InputStream,
        store: ChapterTranslationStore,
        companionDir: UniFile?,
        inpaintingEnabled: Boolean,
        chunkSize: Int,
        progress: MutableStateFlow<Progress>,
        onProgress: ((Progress) -> Unit)?,
    ): Progress {
        val totalCount = orderedPageKeys.size
        val currentState = store.state.value

        prepareEngines()
        processor.activeColorizationEngine()?.resetChapterPalette()
        val expectedFingerprints = expectedFingerprintsProvider?.invoke()
        val recognitionEngine = recognitionEngineProvider()
        val translator = translatorProvider()

        // 1. Resume scan: identify already-completed pages from durable store
        val completedKeys = orderedPageKeys.filter { key ->
            val page = currentState[key]
            isTranslationReusable(page, expectedFingerprints, inpaintingEnabled)
        }.toSet()

        var completedCount = completedKeys.size
        publish(progress, Progress(chapterKey, completedCount, totalCount, "RESUME_CHECK"), onProgress)
        logcat(LogPriority.INFO) {
            "BatchTranslationCoordinator: chapter $chapterKey has $completedCount/$totalCount pages already completed"
        }

        val remainingKeys = orderedPageKeys.filter { it !in completedKeys }
        if (remainingKeys.isEmpty()) {
            val finalProgress = Progress(chapterKey, totalCount, totalCount, "COMPLETED", isFinished = true)
            publish(progress, finalProgress, onProgress)
            return finalProgress
        }

        // 2. Full-Chapter OCR Barrier
        publish(progress, Progress(chapterKey, completedCount, totalCount, "OCR_BARRIER"), onProgress)
        val analyzedPages = LinkedHashMap<String, PageTranslation>()

        for (pageKey in remainingKeys) {
            val existing = store.state.value[pageKey]
            val ocrMatches = expectedFingerprints == null ||
                existing?.ocrFingerprint == null ||
                existing.ocrFingerprint == expectedFingerprints.ocr
            if (existing != null && existing.ocrStatus == StageStatus.READY && existing.blocks.isNotEmpty() && ocrMatches) {
                // Reuse existing OCR blocks from store
                analyzedPages[pageKey] = existing.toDraft()
            } else {
                val decoded = try {
                    processor.decodeImage(pageKey, { streamProvider(pageKey) }) { recognitionEngine }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (deferred: LowMemoryDecodeDeferredException) {
                    logcat(LogPriority.ERROR, deferred) { "BatchTranslationCoordinator: low-memory decode deferred for $pageKey" }
                    null
                }
                if (decoded == null) {
                    val err = "Failed to decode page image for $pageKey during OCR pass"
                    logcat(LogPriority.ERROR) { err }
                    store.updatePageFromCurrentSnapshot(pageKey, "batch:decode-failed") { current ->
                        (current ?: PageTranslation(sourceFileName = pageKey)).apply {
                            ocrStatus = StageStatus.FAILED
                            translationStatus = StageStatus.FAILED
                            inpaintStatus = StageStatus.FAILED
                            errorMessage = err
                        }
                    }
                    val failProgress = Progress(chapterKey, completedCount, totalCount, "FAILED", isFinished = true, error = err)
                    publish(progress, failProgress, onProgress)
                    return failProgress
                }

                val page = try {
                    processor.analyze(pageKey, decoded.bitmap, recognitionEngine).apply {
                        originalImgWidth = decoded.originalWidth.toFloat()
                        originalImgHeight = decoded.originalHeight.toFloat()
                        decodeSampleSize = decoded.sampleSize
                        sourceFingerprint = decoded.sourceFingerprint
                        ocrFingerprint = expectedFingerprints?.ocr
                    }
                } finally {
                    processor.releaseDecoded(decoded)
                }
                analyzedPages[pageKey] = page
                // Judged BEFORE the OCR commit replaces the store entry: a
                // prior colorize-only result is valid only with matching
                // source identity.
                val priorColoredFingerprint = store.state.value[pageKey]
                    ?.takeIf { it.isColorizeOnlyComplete && it.sourceFingerprint != null }
                    ?.sourceFingerprint

                // Commit OCR state
                store.updatePageFromCurrentSnapshot(pageKey, "batch:ocr") { page }

                // Textless pages are complete immediately!
                if (page.blocks.isEmpty() || page.isTextlessTerminal) {
                    if (!page.isBlankSpacerTerminal) {
                        val hasColorizer = processor.activeColorizationEngine() != null
                        val hasUpscaler = processor.activeUpscalingEngine() != null
                        // A no-text page still colorizes its original when
                        // colorization is on and no identity-verified colored
                        // result exists — no detector is forced for it.
                        if (hasColorizer && priorColoredFingerprint != page.sourceFingerprint) {
                            processor.colorizeOriginalPage(
                                pageKey = pageKey,
                                streamFn = { streamProvider(pageKey) },
                                store = store,
                                companionDir = companionDir,
                                origin = PageWriteOrigin.BATCH,
                            )
                        } else if (!hasColorizer && hasUpscaler) {
                            processor.upscaleOriginalTextlessPage(
                                pageKey = pageKey,
                                streamFn = { streamProvider(pageKey) },
                                store = store,
                                companionDir = companionDir,
                                origin = PageWriteOrigin.BATCH,
                            )
                        }
                    }
                    completedCount++
                    publish(progress, Progress(chapterKey, completedCount, totalCount, "OCR_BARRIER"), onProgress)
                }
            }
        }

        // Filter pages needing translation and inpaint
        val pagesNeedingWork = analyzedPages.filterValues { it.blocks.isNotEmpty() && !it.isTextlessTerminal }
        if (pagesNeedingWork.isEmpty()) {
            val finalProgress = Progress(chapterKey, totalCount, totalCount, "COMPLETED", isFinished = true)
            publish(progress, finalProgress, onProgress)
            return finalProgress
        }

        // 3. Bounded 2-Task Concurrency: Translation loop + Sequential Inpainting loop
        publish(progress, Progress(chapterKey, completedCount, totalCount, "TRANSLATING_AND_INPAINTING"), onProgress)
        val inpaintChannel = Channel<PageTranslation>(capacity = 2)

        coroutineScope {
            // Task 1: Translation loop (chunks of up to chunkSize)
            val translationTask = launch(Dispatchers.Default) {
                val entries = pagesNeedingWork.entries.toList()
                for (chunk in entries.chunked(chunkSize)) {
                    val chunkMap = chunk.associate { it.key to it.value.detachedCopy() }.toMutableMap()
                    processor.translateBatch(chunkMap, translator)

                    for ((pageKey, translatedPage) in chunkMap) {
                        translatedPage.translationFingerprint = expectedFingerprints?.translation
                        store.updatePageFromCurrentSnapshot(pageKey, "batch:translate") { translatedPage }
                        inpaintChannel.send(translatedPage)
                    }
                }
                inpaintChannel.close()
            }

            // Task 2: Inpainting loop (bounded sequential processing)
            val inpaintingTask = launch(Dispatchers.Default) {
                for (translatedPage in inpaintChannel) {
                    val pageKey = checkNotNull(translatedPage.sourceFileName)

                    if (inpaintingEnabled) {
                        val decoded = try {
                            processor.decodeImage(pageKey, { streamProvider(pageKey) }) { recognitionEngine }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (deferred: LowMemoryDecodeDeferredException) {
                            logcat(LogPriority.WARN, deferred) {
                                "BatchTranslationCoordinator: low-memory decode deferred for inpaint on $pageKey; using original image fallback"
                            }
                            null
                        }
                        if (decoded != null) {
                            var alignedBitmap = decoded.bitmap
                            var scaledTemp: android.graphics.Bitmap? = null
                            try {
                                val targetW = translatedPage.imgWidth.toInt()
                                val targetH = translatedPage.imgHeight.toInt()
                                if (targetW > 0 && targetH > 0 &&
                                    (alignedBitmap.width != targetW || alignedBitmap.height != targetH)
                                ) {
                                    scaledTemp = try {
                                        android.graphics.Bitmap.createScaledBitmap(alignedBitmap, targetW, targetH, true)
                                    } catch (oom: OutOfMemoryError) {
                                        logcat(LogPriority.ERROR, oom) {
                                            "BatchTranslationCoordinator: OOM aligning bitmap for inpaint on $pageKey"
                                        }
                                        null
                                    }
                                    if (scaledTemp != null) {
                                        alignedBitmap = scaledTemp
                                    } else {
                                        translatedPage.inpaintStatus = StageStatus.FAILED
                                        translatedPage.inpaintError = "Out of memory aligning inpaint bitmap"
                                        translatedPage.originalImageFallback = true
                                    }
                                }
                                if (!translatedPage.originalImageFallback || scaledTemp != null ||
                                    (targetW <= 0 || targetH <= 0 || (decoded.bitmap.width == targetW && decoded.bitmap.height == targetH))
                                ) {
                                    processor.inpaint(pageKey, alignedBitmap, translatedPage, recognitionEngine, companionDir)
                                    if (translatedPage.inpaintStatus == StageStatus.READY) {
                                        translatedPage.inpaintFingerprint = expectedFingerprints?.inpaint
                                    }
                                }
                            } finally {
                                if (scaledTemp != null && scaledTemp !== decoded.bitmap && !scaledTemp.isRecycled) {
                                    scaledTemp.recycle()
                                }
                                processor.releaseDecoded(decoded)
                            }
                        } else {
                            translatedPage.inpaintStatus = StageStatus.READY
                            translatedPage.originalImageFallback = true
                        }
                    } else {
                        translatedPage.inpaintStatus = StageStatus.READY
                        translatedPage.originalImageFallback = true
                    }

                    // Colorization is a derived post-inpaint stage that never
                    // re-fails the page (colorize owns that contract).
                    val coloringEngine = processor.activeColorizationEngine()
                    val upscaler = processor.activeUpscalingEngine()
                    if (coloringEngine != null && translatedPage.cleanedBitmap != null) {
                        processor.colorize(
                            pageKey = pageKey,
                            page = translatedPage,
                            coloringEngine = coloringEngine,
                            companionDir = if (upscaler != null) null else companionDir,
                        )
                    } else if (coloringEngine != null) {
                        translatedPage.coloringStatus = StageStatus.SKIPPED
                    }

                    if (upscaler != null) {
                        try {
                            processor.upscale(pageKey, translatedPage, upscaler, companionDir)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (t: Throwable) {
                            if (t is VirtualMachineError || t is ThreadDeath) throw t
                            translatedPage.upscalingStatus = StageStatus.FAILED
                            logcat(LogPriority.WARN, t) {
                                "BatchTranslationCoordinator: upscaling failed for $pageKey; preserving translated/colored output"
                            }
                            processor.persistFallbackColoredImageIfNeeded(pageKey, translatedPage, companionDir)
                        }
                    }

                    // Commit final bundle
                    try {
                        processor.handOffColoredBitmapForDisplay(translatedPage)
                        store.updatePageFromCurrentSnapshot(pageKey, "batch:commit") { translatedPage }
                    } finally {
                        processor.releasePageBitmaps(translatedPage)
                    }

                    completedCount++
                    publish(
                        progress,
                        Progress(
                            chapterKey = chapterKey,
                            completedPages = completedCount,
                            totalPages = totalCount,
                            currentStage = "INPAINTING",
                        ),
                        onProgress,
                    )
                }
            }

            translationTask.join()
            inpaintingTask.join()
        }

        val finalProgress = Progress(chapterKey, totalCount, totalCount, "COMPLETED", isFinished = true)
        publish(progress, finalProgress, onProgress)
        return finalProgress
    }

    /**
     * Staged low-RAM chapter batch execution: runs one model family at a time
     * across the entire chapter and releases each engine before the next stage:
     * 1. Detector + OCR -> releaseDetectionAndOcrSessions()
     * 2. Translation -> translator.releaseResources()
     * 3. Inpainting -> releaseInpaintingSessions()
     * 4. Colorization (+ FFDNet) -> coloringEngine.close()
     * 5. Upscaling -> upscaler.close()
     */
    private suspend fun executeBatchStaged(
        chapterKey: String,
        orderedPageKeys: List<String>,
        streamProvider: (String) -> InputStream,
        store: ChapterTranslationStore,
        companionDir: UniFile?,
        inpaintingEnabled: Boolean,
        chunkSize: Int,
        progress: MutableStateFlow<Progress>,
        onProgress: ((Progress) -> Unit)?,
    ): Progress {
        val totalCount = orderedPageKeys.size
        val currentState = store.state.value

        prepareEngines()
        val expectedFingerprints = expectedFingerprintsProvider?.invoke()
        val recognitionEngine = recognitionEngineProvider()
        val translator = translatorProvider()

        // Resume scan
        val completedKeys = orderedPageKeys.filter { key ->
            val page = currentState[key]
            isTranslationReusable(page, expectedFingerprints, inpaintingEnabled)
        }.toSet()

        var completedCount = completedKeys.size
        publish(progress, Progress(chapterKey, completedCount, totalCount, "RESUME_CHECK"), onProgress)
        logcat(LogPriority.INFO) {
            "BatchStagedLowRam: chapter $chapterKey has $completedCount/$totalCount pages already completed"
        }

        val remainingKeys = orderedPageKeys.filter { it !in completedKeys }
        if (remainingKeys.isEmpty()) {
            val finalProgress = Progress(chapterKey, totalCount, totalCount, "COMPLETED", isFinished = true)
            publish(progress, finalProgress, onProgress)
            return finalProgress
        }

        val hasColorizer = processor.activeColorizationEngine() != null
        val hasUpscaler = processor.activeUpscalingEngine() != null

        // Stage 1: Detector + OCR across the full chapter, then release detector/OCR sessions.
        publish(progress, Progress(chapterKey, completedCount, totalCount, "OCR_BARRIER"), onProgress)
        val analyzedPages = LinkedHashMap<String, PageTranslation>()
        val textlessPendingPostProcess = LinkedHashMap<String, Pair<PageTranslation, String?>>()

        try {
            for (pageKey in remainingKeys) {
                val existing = store.state.value[pageKey]
                val ocrMatches = expectedFingerprints == null ||
                    existing?.ocrFingerprint == null ||
                    existing.ocrFingerprint == expectedFingerprints.ocr
                if (existing != null && existing.ocrStatus == StageStatus.READY && existing.blocks.isNotEmpty() && ocrMatches) {
                    analyzedPages[pageKey] = existing.toDraft()
                } else {
                    val decoded = try {
                        processor.decodeImage(pageKey, { streamProvider(pageKey) }) { recognitionEngine }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (deferred: LowMemoryDecodeDeferredException) {
                        logcat(LogPriority.ERROR, deferred) {
                            "BatchStagedLowRam: low-memory decode deferred for $pageKey"
                        }
                        null
                    }
                    if (decoded == null) {
                        val err = "Failed to decode page image for $pageKey during OCR pass"
                        logcat(LogPriority.ERROR) { err }
                        store.updatePageFromCurrentSnapshot(pageKey, "batch:decode-failed") { current ->
                            (current ?: PageTranslation(sourceFileName = pageKey)).apply {
                                ocrStatus = StageStatus.FAILED
                                translationStatus = StageStatus.FAILED
                                inpaintStatus = StageStatus.FAILED
                                errorMessage = err
                            }
                        }
                        val failProgress = Progress(chapterKey, completedCount, totalCount, "FAILED", isFinished = true, error = err)
                        publish(progress, failProgress, onProgress)
                        return failProgress
                    }

                    val page = try {
                        processor.analyze(pageKey, decoded.bitmap, recognitionEngine).apply {
                            originalImgWidth = decoded.originalWidth.toFloat()
                            originalImgHeight = decoded.originalHeight.toFloat()
                            decodeSampleSize = decoded.sampleSize
                            sourceFingerprint = decoded.sourceFingerprint
                            ocrFingerprint = expectedFingerprints?.ocr
                        }
                    } finally {
                        processor.releaseDecoded(decoded)
                    }
                    analyzedPages[pageKey] = page

                    val priorColoredFingerprint = store.state.value[pageKey]
                        ?.takeIf { it.isColorizeOnlyComplete && it.sourceFingerprint != null }
                        ?.sourceFingerprint

                    store.updatePageFromCurrentSnapshot(pageKey, "batch:ocr") { page }

                    if (page.blocks.isEmpty() || page.isTextlessTerminal) {
                        if (!page.isBlankSpacerTerminal && (hasColorizer || hasUpscaler)) {
                            textlessPendingPostProcess[pageKey] = page to priorColoredFingerprint
                        } else {
                            completedCount++
                            publish(progress, Progress(chapterKey, completedCount, totalCount, "OCR_BARRIER"), onProgress)
                        }
                    }
                }
            }
        } finally {
            runCatching { recognitionEngine.releaseDetectionAndOcrSessions() }
        }

        val pagesNeedingWork = analyzedPages.filterValues { it.blocks.isNotEmpty() && !it.isTextlessTerminal }
        if (pagesNeedingWork.isEmpty() && textlessPendingPostProcess.isEmpty()) {
            runCatching { recognitionEngine.releaseInpaintingSessions() }
            val finalProgress = Progress(chapterKey, totalCount, totalCount, "COMPLETED", isFinished = true)
            publish(progress, finalProgress, onProgress)
            return finalProgress
        }

        // Stage 2: Translation across all pages with text, then release translator resources.
        val translatedPages = LinkedHashMap<String, PageTranslation>()
        if (pagesNeedingWork.isNotEmpty()) {
            publish(progress, Progress(chapterKey, completedCount, totalCount, "TRANSLATING"), onProgress)
            try {
                val entries = pagesNeedingWork.entries.toList()
                for (chunk in entries.chunked(chunkSize)) {
                    val chunkMap = chunk.associate { it.key to it.value.detachedCopy() }.toMutableMap()
                    processor.translateBatch(chunkMap, translator)

                    for ((pageKey, translatedPage) in chunkMap) {
                        translatedPage.translationFingerprint = expectedFingerprints?.translation
                        store.updatePageFromCurrentSnapshot(pageKey, "batch:translate") { translatedPage }
                        translatedPages[pageKey] = translatedPage
                    }
                }
            } finally {
                runCatching { translator.releaseResources() }
            }
        }

        // Stage 3: Inpainting across all translated pages, then release inpainting sessions.
        if (translatedPages.isNotEmpty()) {
            publish(progress, Progress(chapterKey, completedCount, totalCount, "INPAINTING"), onProgress)
            try {
                for ((pageKey, translatedPage) in translatedPages) {
                    if (inpaintingEnabled) {
                        val decoded = try {
                            processor.decodeImage(pageKey, { streamProvider(pageKey) }) { recognitionEngine }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (deferred: LowMemoryDecodeDeferredException) {
                            logcat(LogPriority.WARN, deferred) {
                                "BatchStagedLowRam: low-memory decode deferred for inpaint on $pageKey; using original image fallback"
                            }
                            null
                        }
                        if (decoded != null) {
                            var alignedBitmap = decoded.bitmap
                            var scaledTemp: android.graphics.Bitmap? = null
                            try {
                                val targetW = translatedPage.imgWidth.toInt()
                                val targetH = translatedPage.imgHeight.toInt()
                                if (targetW > 0 && targetH > 0 &&
                                    (alignedBitmap.width != targetW || alignedBitmap.height != targetH)
                                ) {
                                    scaledTemp = try {
                                        android.graphics.Bitmap.createScaledBitmap(alignedBitmap, targetW, targetH, true)
                                    } catch (oom: OutOfMemoryError) {
                                        logcat(LogPriority.ERROR, oom) {
                                            "BatchStagedLowRam: OOM aligning bitmap for inpaint on $pageKey"
                                        }
                                        null
                                    }
                                    if (scaledTemp != null) {
                                        alignedBitmap = scaledTemp
                                    } else {
                                        translatedPage.inpaintStatus = StageStatus.FAILED
                                        translatedPage.inpaintError = "Out of memory aligning inpaint bitmap"
                                        translatedPage.originalImageFallback = true
                                    }
                                }
                                if (!translatedPage.originalImageFallback || scaledTemp != null ||
                                    (targetW <= 0 || targetH <= 0 || (decoded.bitmap.width == targetW && decoded.bitmap.height == targetH))
                                ) {
                                    processor.inpaint(pageKey, alignedBitmap, translatedPage, recognitionEngine, companionDir)
                                    if (translatedPage.inpaintStatus == StageStatus.READY) {
                                        translatedPage.inpaintFingerprint = expectedFingerprints?.inpaint
                                    }
                                }
                            } finally {
                                if (scaledTemp != null && scaledTemp !== decoded.bitmap && !scaledTemp.isRecycled) {
                                    scaledTemp.recycle()
                                }
                                processor.releaseDecoded(decoded)
                            }
                        } else {
                            translatedPage.inpaintStatus = StageStatus.READY
                            translatedPage.originalImageFallback = true
                        }
                    } else {
                        translatedPage.inpaintStatus = StageStatus.READY
                        translatedPage.originalImageFallback = true
                    }

                    if (!hasColorizer && !hasUpscaler) {
                        try {
                            store.updatePageFromCurrentSnapshot(pageKey, "batch:commit") { translatedPage }
                        } finally {
                            processor.releasePageBitmaps(translatedPage)
                        }
                        completedCount++
                        publish(progress, Progress(chapterKey, completedCount, totalCount, "INPAINTING"), onProgress)
                    } else {
                        store.updatePageFromCurrentSnapshot(pageKey, "batch:inpaint") { translatedPage }
                        // Release bitmap immediately when persisted to companionDir so RAM stays flat.
                        if (companionDir != null) {
                            processor.releasePageBitmaps(translatedPage)
                        }
                    }
                }
            } finally {
                runCatching { recognitionEngine.releaseInpaintingSessions() }
            }
        } else {
            runCatching { recognitionEngine.releaseInpaintingSessions() }
        }

        // Stage 4: Colorization (+ FFDNet) across the full chapter, then close colorization runtime.
        if (hasColorizer) {
            val coloringEngine = processor.activeColorizationEngine()
            if (coloringEngine != null) {
                coloringEngine.resetChapterPalette()
                publish(progress, Progress(chapterKey, completedCount, totalCount, "COLORING"), onProgress)
                try {
                    for (pageKey in remainingKeys) {
                        val translatedPage = translatedPages[pageKey]
                        if (translatedPage != null) {
                            val diskBitmap = if (translatedPage.cleanedBitmap == null) {
                                decodeCompanionBitmap(companionDir, translatedPage.cleanedImageName)
                            } else {
                                null
                            }
                            val inputBitmap = translatedPage.cleanedBitmap ?: diskBitmap
                            try {
                                if (inputBitmap != null) {
                                    processor.colorize(
                                        pageKey = pageKey,
                                        page = translatedPage,
                                        coloringEngine = coloringEngine,
                                        companionDir = companionDir,
                                        base = inputBitmap,
                                    )
                                } else {
                                    translatedPage.coloringStatus = StageStatus.SKIPPED
                                }
                            } finally {
                                if (diskBitmap != null && diskBitmap !== translatedPage.coloredBitmap && !diskBitmap.isRecycled) {
                                    diskBitmap.recycle()
                                }
                            }
                            if (!hasUpscaler) {
                                try {
                                    processor.handOffColoredBitmapForDisplay(translatedPage)
                                    store.updatePageFromCurrentSnapshot(pageKey, "batch:commit") { translatedPage }
                                } finally {
                                    processor.releasePageBitmaps(translatedPage)
                                }
                                completedCount++
                                publish(progress, Progress(chapterKey, completedCount, totalCount, "COLORING"), onProgress)
                            } else {
                                store.updatePageFromCurrentSnapshot(pageKey, "batch:colorize") { translatedPage }
                                if (companionDir != null) {
                                    processor.releasePageBitmaps(translatedPage)
                                }
                            }
                        } else {
                            val textlessEntry = textlessPendingPostProcess[pageKey] ?: continue
                            val (textlessPage, priorColoredFingerprint) = textlessEntry
                            if (priorColoredFingerprint != textlessPage.sourceFingerprint) {
                                val decoded = try {
                                    processor.decodeImage(pageKey, { streamProvider(pageKey) }) { recognitionEngine }
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (_: LowMemoryDecodeDeferredException) {
                                    null
                                }
                                if (decoded != null) {
                                    try {
                                        processor.colorize(
                                            pageKey = pageKey,
                                            page = textlessPage,
                                            coloringEngine = coloringEngine,
                                            companionDir = companionDir,
                                            base = decoded.bitmap,
                                            fromOriginal = true,
                                        )
                                    } finally {
                                        processor.releaseDecoded(decoded)
                                    }
                                }
                            }
                            if (!hasUpscaler) {
                                try {
                                    processor.handOffColoredBitmapForDisplay(textlessPage)
                                    store.updatePageFromCurrentSnapshot(pageKey, "batch:colorize-textless") { textlessPage }
                                } finally {
                                    processor.releasePageBitmaps(textlessPage)
                                }
                                completedCount++
                                publish(progress, Progress(chapterKey, completedCount, totalCount, "COLORING"), onProgress)
                            } else {
                                store.updatePageFromCurrentSnapshot(pageKey, "batch:colorize-textless") { textlessPage }
                                if (companionDir != null) {
                                    processor.releasePageBitmaps(textlessPage)
                                }
                            }
                        }
                    }
                } finally {
                    runCatching { coloringEngine.close() }
                }
            } else if (!hasUpscaler) {
                for (pageKey in remainingKeys) {
                    val pendingPage = translatedPages[pageKey] ?: textlessPendingPostProcess[pageKey]?.first ?: continue
                    try {
                        store.updatePageFromCurrentSnapshot(pageKey, "batch:commit") { pendingPage }
                    } finally {
                        processor.releasePageBitmaps(pendingPage)
                    }
                    completedCount++
                    publish(progress, Progress(chapterKey, completedCount, totalCount, "COLORING"), onProgress)
                }
            }
        }

        // Stage 5: Upscaling across the full chapter, then close upscaling runtime.
        if (hasUpscaler) {
            val upscaler = processor.activeUpscalingEngine()
            if (upscaler != null) {
                publish(progress, Progress(chapterKey, completedCount, totalCount, "UPSCALING"), onProgress)
                try {
                    for (pageKey in remainingKeys) {
                        val translatedPage = translatedPages[pageKey]
                        if (translatedPage != null) {
                            if (translatedPage.coloringStatus == StageStatus.READY && translatedPage.coloredBitmap == null) {
                                translatedPage.coloredBitmap = decodeCompanionBitmap(companionDir, translatedPage.coloredImageName)
                            } else if (translatedPage.cleanedBitmap == null) {
                                translatedPage.cleanedBitmap = decodeCompanionBitmap(companionDir, translatedPage.cleanedImageName)
                            }
                            try {
                                processor.upscale(pageKey, translatedPage, upscaler, companionDir)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (t: Throwable) {
                                if (t is VirtualMachineError || t is ThreadDeath) throw t
                                translatedPage.upscalingStatus = StageStatus.FAILED
                                logcat(LogPriority.WARN, t) {
                                    "BatchStagedLowRam: upscaling failed for $pageKey; preserving translated/colored output"
                                }
                                processor.persistFallbackColoredImageIfNeeded(pageKey, translatedPage, companionDir)
                            }
                            try {
                                processor.handOffColoredBitmapForDisplay(translatedPage)
                                store.updatePageFromCurrentSnapshot(pageKey, "batch:commit") { translatedPage }
                            } finally {
                                processor.releasePageBitmaps(translatedPage)
                            }
                            completedCount++
                            publish(progress, Progress(chapterKey, completedCount, totalCount, "UPSCALING"), onProgress)
                        } else {
                            val textlessEntry = textlessPendingPostProcess[pageKey] ?: continue
                            val (textlessPage, _) = textlessEntry
                            if (textlessPage.coloringStatus == StageStatus.READY) {
                                if (textlessPage.coloredBitmap == null) {
                                    textlessPage.coloredBitmap = decodeCompanionBitmap(companionDir, textlessPage.coloredImageName)
                                }
                                try {
                                    processor.upscale(pageKey, textlessPage, upscaler, companionDir)
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (t: Throwable) {
                                    if (t is VirtualMachineError || t is ThreadDeath) throw t
                                    textlessPage.coloringStatus = StageStatus.FAILED
                                    textlessPage.coloringError = t.message ?: "Upscaling failed"
                                }
                                try {
                                    processor.handOffColoredBitmapForDisplay(textlessPage)
                                    store.updatePageFromCurrentSnapshot(pageKey, "batch:upscale-textless") { textlessPage }
                                } finally {
                                    processor.releasePageBitmaps(textlessPage)
                                }
                            } else {
                                processor.upscaleOriginalTextlessPage(
                                    pageKey = pageKey,
                                    streamFn = { streamProvider(pageKey) },
                                    store = store,
                                    companionDir = companionDir,
                                    origin = PageWriteOrigin.BATCH,
                                )
                            }
                            completedCount++
                            publish(progress, Progress(chapterKey, completedCount, totalCount, "UPSCALING"), onProgress)
                        }
                    }
                } finally {
                    runCatching { upscaler.close() }
                }
            } else {
                for (pageKey in remainingKeys) {
                    val pendingPage = translatedPages[pageKey] ?: textlessPendingPostProcess[pageKey]?.first ?: continue
                    try {
                        processor.handOffColoredBitmapForDisplay(pendingPage)
                        store.updatePageFromCurrentSnapshot(pageKey, "batch:commit") { pendingPage }
                    } finally {
                        processor.releasePageBitmaps(pendingPage)
                    }
                    completedCount++
                    publish(progress, Progress(chapterKey, completedCount, totalCount, "UPSCALING"), onProgress)
                }
            }
        }

        val finalProgress = Progress(chapterKey, totalCount, totalCount, "COMPLETED", isFinished = true)
        publish(progress, finalProgress, onProgress)
        return finalProgress
    }

    private fun decodeCompanionBitmap(companionDir: UniFile?, fileName: String?): android.graphics.Bitmap? {
        if (companionDir == null || fileName.isNullOrBlank()) return null
        val file = companionDir.findFile(fileName) ?: return null
        return try {
            file.openInputStream().use { input ->
                android.graphics.BitmapFactory.decodeStream(input)
            }
        } catch (t: Throwable) {
            logcat(LogPriority.WARN, t) { "BatchStagedLowRam: failed to decode companion image $fileName" }
            null
        }
    }

    private fun isTranslationReusable(
        page: PageTranslationView?,
        expected: BatchExpectedFingerprints?,
        inpaintingEnabled: Boolean,
    ): Boolean {
        if (page == null) return false
        val ocrMatches = expected == null || page.ocrFingerprint == null || page.ocrFingerprint == expected.ocr
        if (page.isTextlessTerminal) return ocrMatches
        if (page.translationStatus != StageStatus.READY) return false
        if (page.blocks.any { it.text.isNotBlank() && it.translation.isBlank() }) return false
        val translationMatches = expected == null ||
            page.translationFingerprint == null ||
            page.translationFingerprint == expected.translation
        val inpaintMatches = !inpaintingEnabled ||
            page.originalImageFallback ||
            expected == null ||
            page.inpaintFingerprint == null ||
            page.inpaintFingerprint == expected.inpaint
        return ocrMatches && translationMatches && inpaintMatches
    }

    private fun publish(
        progress: MutableStateFlow<Progress>,
        value: Progress,
        onProgress: ((Progress) -> Unit)?,
    ) {
        progress.value = value
        onProgress?.invoke(value)
    }
}
