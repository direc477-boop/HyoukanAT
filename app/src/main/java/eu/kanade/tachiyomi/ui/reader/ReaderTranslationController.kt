package eu.kanade.tachiyomi.ui.reader

import android.app.Application
import androidx.lifecycle.viewModelScope
import eu.kanade.presentation.more.settings.widget.AiModelListState
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.database.models.toDomainChapter
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.translation.PageColorizeOutcome
import eu.kanade.translation.TranslationManager
import eu.kanade.translation.coordinator.ReaderPageWork
import eu.kanade.translation.coordinator.ReaderSessionToken
import eu.kanade.translation.coordinator.ReaderSubmission
import eu.kanade.translation.coordinator.ReaderTrigger
import eu.kanade.translation.diagnostics.AutoSmoothnessTelemetry
import eu.kanade.translation.diagnostics.NativeVisionTelemetry
import eu.kanade.translation.engines.inpainting.litert.LiteRTMangaInpaintingEngine
import eu.kanade.translation.engines.translator.TranslatorComputeClass
import eu.kanade.translation.engines.translator.providers.AiModelFetcher
import eu.kanade.translation.engines.vision.ocr.OcrModelCatalog
import eu.kanade.translation.model.StageStatus
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.Translation
import eu.kanade.translation.model.displayImageName
import eu.kanade.translation.model.isColorizeOnlyComplete
import eu.kanade.translation.model.isTranslationDisplayReady
import eu.kanade.translation.model.shouldShowTranslationOverlay
import eu.kanade.translation.persistence.ChapterTranslationStore
import eu.kanade.translation.persistence.PageWriteOrigin
import eu.kanade.translation.processing.MemoryPressureClass
import eu.kanade.translation.processing.MemoryPressurePolicy
import eu.kanade.translation.processing.execution.TranslationStreamRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.translation.AiEngine
import tachiyomi.domain.translation.ColorizationModel
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.OcrModel
import tachiyomi.domain.translation.StandardEngine
import tachiyomi.domain.translation.TranslationEngineCategory
import tachiyomi.domain.translation.TranslationPreferences
import tachiyomi.domain.translation.UpscalingModel
import tachiyomi.i18n.at.ATMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.lang.ref.WeakReference

internal class ReaderTranslationController(
    internal val owner: ReaderViewModel,
) {
    internal val mutableState get() = owner.mutableState
    internal val state get() = owner.state
    internal val eventChannel get() = owner.eventChannel
    internal val viewModelScope get() = owner.viewModelScope
    internal val sourceManager: tachiyomi.domain.source.service.SourceManager get() = owner.sourceManager
    internal val downloadManager: DownloadManager get() = owner.downloadManager
    internal val translationManager: TranslationManager get() = owner.translationManager
    internal val readerCoordinator get() = translationManager.readerCoordinator
    internal val streamRegistry: TranslationStreamRegistry get() = owner.streamRegistry
    internal val chapterCache: ChapterCache get() = owner.chapterCache
    internal val translationPreferences: tachiyomi.domain.translation.TranslationPreferences get() = owner.translationPreferences
    internal val aiModelFetchState get() = owner.aiModelFetchState
    internal val manga get() = owner.manga
    internal val chapterPageIndex get() = owner.chapterPageIndex
    internal val translationDiagnosticsEnabled get() = owner.translationDiagnosticsEnabled
    internal var translationStoreJob: Job?
        get() = owner.translationStoreJob
        set(value) {
            owner.translationStoreJob = value
        }
    internal var translationBatchProgressJob: Job?
        get() = owner.translationBatchProgressJob
        set(value) {
            owner.translationBatchProgressJob = value
        }
    internal var translationStateJob: Job?
        get() = owner.translationStateJob
        set(value) {
            owner.translationStateJob = value
        }
    internal var currentTranslationStore: ChapterTranslationStore?
        get() = owner.currentTranslationStore
        set(value) {
            owner.currentTranslationStore = value
        }
    private val pageArrivalTimes get() = owner.pageArrivalTimes
    private val autoColorizeInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // Presence can't change mid-process, so the auto path toasts once.
    private var autoInpaintMissingToasted = false

    /** BALANCE/QUALITY starts are impossible while the selected model's assets are absent; FAST never blocks. */
    private fun inpaintModelMissing(): Boolean =
        LiteRTMangaInpaintingEngine.isNeuralStartBlocked(translationPreferences, Injekt.get<Application>())

    private fun maybeToastAutoInpaintMissing() {
        if (autoInpaintMissingToasted) return
        autoInpaintMissingToasted = true
        Injekt.get<Application>().toast(ATMR.strings.reader_auto_inpaint_model_missing_toast)
    }

    internal fun recordArrivalWait(pageIndex: Int, pageKey: String) {
        val arrivalEpoch = pageArrivalTimes.remove(pageIndex) ?: return
        val waitMs = (System.currentTimeMillis() - arrivalEpoch).coerceAtLeast(0L).toDouble()
        AutoSmoothnessTelemetry.logArrivalWaitRecorded(
            pageIndex = pageIndex,
            pageKey = pageKey,
            waitMs = waitMs,
            hadToWait = waitMs > 50.0,
        )
    }
    internal val autoPageResolver get() = owner.autoPageResolver
    private val autoReadinessLock get() = owner.autoReadinessLock
    private val autoReadinessGeneration get() = owner.autoReadinessGeneration
    private var autoReadinessLoader: PageLoader?
        get() = owner.autoReadinessLoader
        set(value) {
            owner.autoReadinessLoader = value
        }
    private var autoReadinessPokeInFlight: Boolean
        get() = owner.autoReadinessPokeInFlight
        set(value) {
            owner.autoReadinessPokeInFlight = value
        }
    internal var batchTranslationState: Translation.State
        get() = owner.batchTranslationState
        set(value) {
            owner.batchTranslationState = value
        }
    internal var liveTranslationState: Translation.State
        get() = owner.liveTranslationState
        set(value) {
            owner.liveTranslationState = value
        }

    internal fun recomputeTranslationState() = owner.recomputeTranslationState()
    internal fun getCurrentChapter(): ReaderChapter? = owner.getCurrentChapter()
    internal fun getMangaReadingMode(resolveDefault: Boolean = true): Int =
        owner.getMangaReadingMode(resolveDefault)

    internal suspend fun updateTranslationWorkingSet(
        chapter: ReaderChapter,
        currentIndex: Int,
        dispatchRefresh: Boolean,
    ) {
        val manga = manga ?: return
        val chapterId = chapter.chapter.id ?: return
        val source = sourceManager.get(manga.source) as? HttpSource ?: return
        val pages = chapter.pages?.filterIsInstance<ReaderPage>() ?: return
        if (pages.isEmpty()) return

        val keepPageKeys = HashSet<String>()
        val changedPages = linkedSetOf<ReaderPage>()
        val readingMode = ReadingMode.fromPreference(getMangaReadingMode())
        val attachRadius = ReaderPageWarmWindow.attachRadiusFor(readingMode)
        val evictionRadius = ReaderPageWarmWindow.evictionRadiusFor(readingMode)
        for ((listIndex, page) in pages.withIndex()) {
            val shouldAttach = ReaderPageWarmWindow.contains(listIndex, currentIndex, pages.lastIndex, radius = attachRadius)
            val shouldEvict = !ReaderPageWarmWindow.contains(listIndex, currentIndex, pages.lastIndex, radius = evictionRadius)
            if (shouldAttach) {
                keepPageKeys += resolvePageKey(page)
                val hadStream = page.translatedStream != null
                val hadShow = page.showTranslatedImage
                attachTranslatedStreamIfWarm(page, manga, chapter, source)
                if (dispatchRefresh && (hadStream != (page.translatedStream != null) || hadShow != page.showTranslatedImage)) {
                    changedPages += page
                }
            } else if (shouldEvict) {
                page.translatedStream = null
            } else {
                // Hysteresis deadband: retain already-attached streams without thrashing
                if (page.translatedStream != null) {
                    keepPageKeys += resolvePageKey(page)
                }
            }
        }

        streamRegistry.clearOutsideWindow(
            sourceId = source.id,
            mangaId = manga.id,
            chapterId = chapterId,
            keepPageKeys = keepPageKeys,
        )
        if (translationDiagnosticsEnabled) {
            logcat(LogPriority.INFO) {
                "[translation_working_set] chapterId=$chapterId current=$currentIndex " +
                    "warm=${keepPageKeys.size} cold=${pages.size - keepPageKeys.size} " +
                    "registrySize=${streamRegistry.size()}"
            }
        }
        if (dispatchRefresh && changedPages.isNotEmpty()) {
            eventChannel.trySend(ReaderViewModel.Event.RefreshTranslationPages(changedPages))
            mutableState.update { it.copy(translationRefreshToken = System.currentTimeMillis()) }
        }
    }

    internal suspend fun attachTranslatedStreamIfWarm(
        page: ReaderPage,
        manga: Manga,
        chapter: ReaderChapter,
        source: HttpSource,
    ) {
        val pageKey = resolvePageKey(page)
        val batchActive = chapter.chapter.id?.let { translationManager.isChapterBatchActive(it, includePaused = false) } == true
        if (!batchActive && !isInTranslationWarmWindow(page)) {
            page.translatedStream = null
            return
        }
        bindTranslatedStream(page, manga, chapter, source, pageKey)
        val translation = page.translation
        if (translation?.isTranslationDisplayReady == true || page.translatedStream != null || page.showTranslatedImage) {
            recordArrivalWait(page.index, pageKey)
        }
    }

    /**
     * Re-binds the display stream after a colorization-gate toggle without the
     * warm-window gate: the page already has durable artifacts, and a gated
     * re-attach would drop the stream for cold chapters. Never nulls; the
     * caller's refresh re-evaluates which projected image decodes. Uses the
     * page's own chapter — a holder for an adjacent chapter rebinds too, and
     * the active chapter's file names would resolve the wrong directory.
     */
    internal suspend fun rebindTranslatedStreamForPref(page: ReaderPage) {
        val manga = manga ?: return
        val chapter = page.chapter
        val source = sourceManager.get(manga.source) as? HttpSource ?: return
        bindTranslatedStream(page, manga, chapter, source, resolvePageKey(page))
    }

    private suspend fun bindTranslatedStream(
        page: ReaderPage,
        manga: Manga,
        chapter: ReaderChapter,
        source: HttpSource,
        pageKey: String,
    ) {
        val store = currentTranslationStore
        if (store != null) {
            val storeDisplay = store.resolveDisplayPage(pageKey)
            if (storeDisplay != null) {
                page.translation = storeDisplay
            }
            val translation = page.translation
            if (translation != null && translation.blocks.isEmpty()) {
                val hydrated = withContext(Dispatchers.IO) { store.getOrLoadPageSnapshot(pageKey) }
                if (hydrated != null) {
                    page.translation = hydrated
                }
            }
        }
        val translation = page.translation
        val colorizationEnabled = translationPreferences.translationColorizationEnabled().get()
        val displayImage = translation?.displayImageName(colorizationEnabled)
        page.translatedStream = when {
            displayImage != null -> translationManager.getCleanedImageStream(
                manga.title,
                source,
                chapter.chapter.name,
                chapter.chapter.scanlator,
                displayImage,
                pageKey = pageKey,
                mangaId = manga.id,
                chapterId = chapter.chapter.id,
            )
            else -> null
        }
        if (!page.translationToggled) {
            val translationEnabled = translationPreferences.translationEnabled().get()
            val isDisplayReady = translation?.let {
                it.isColorizeOnlyComplete || it.isTranslationDisplayReady
            } == true
            if (page.translatedStream != null || (isDisplayReady && translation?.shouldShowTranslationOverlay == true)) {
                if (translationEnabled) {
                    page.showTranslatedImage = true
                }
            } else if (translation == null || !translation.shouldShowTranslationOverlay) {
                page.showTranslatedImage = false
            }
        }
        NativeVisionTelemetry.logDisplayAttach(
            pageKey = pageKey,
            streamAttached = page.translatedStream != null,
            showTranslatedImage = page.showTranslatedImage,
            displayImageName = displayImage != null,
        )
    }

    /**
     * TachiyomiAT: eagerly resolve a page's translated image stream from the
     * store, callable from a page holder's [setImage] path BEFORE deciding
     * which image to decode.
     *
     * Background: the per-holder `observePageView` collector attaches the
     * translated stream on `Dispatchers.Main.immediate`, which in the common
     * case delivers the store value synchronously inside the holder `init`
     * block — so the stream is usually attached before `setImage()` runs. But
     * there is NO explicit ordering guarantee, and the attachment is bypassed
     * in two real paths: (a) a holder built just outside the warm window,
     * where [attachTranslatedStreamIfWarm] actively nulls the stream until
     * scrolling makes the page warm; (b) `observePageView` bails on a null
     * store/source. In both, `setImage()` reads `page.translatedStream == null`
     * and decodes the ORIGINAL image, then a later collector emission flips
     * it to the translated image — the user sees a brief flash of the source
     * page. The in-code diagnostic at observePageView confirms this is a real,
     * unfixed display-path bug.
     *
     * This public wrapper lets the holder guarantee the stream is attached
     * (when the page is in the warm window and has a rendered/cleaned result)
     * before the single decode pass, eliminating the flash. It is main-thread
     * safe: [TranslationManager.getRenderedImageStream] / getCleanedImageStream
     * return LAZY `(() -> InputStream)?` factories — no disk I/O happens here,
     * only when Coil invokes the lambda on its decoder thread.
     */
    internal suspend fun attachTranslatedStreamForPage(page: ReaderPage) {
        val manga = manga ?: return
        val chapter = page.chapter
        val source = sourceManager.get(manga.source) as? HttpSource ?: return
        val pageKey = resolvePageKey(page)
        bindTranslatedStream(page, manga, chapter, source, pageKey)
        val translation = page.translation
        if (translation?.isTranslationDisplayReady == true || page.translatedStream != null || page.showTranslatedImage) {
            recordArrivalWait(page.index, pageKey)
        }
    }

    internal fun isInTranslationWarmWindow(page: ReaderPage): Boolean {
        val pages = page.chapter.pages?.filterIsInstance<ReaderPage>() ?: return false
        val pageIndex = pages.indexOfFirst { it === page }.takeIf { it >= 0 } ?: page.index
        val currentIndex = if (page.chapter === getCurrentChapter()) {
            if (chapterPageIndex >= 0) chapterPageIndex else page.chapter.requestedPage
        } else {
            page.chapter.requestedPage
        }
        return ReaderPageWarmWindow.contains(
            pageIndex,
            currentIndex,
            pages.lastIndex,
            radius = ReaderPageWarmWindow.radiusFor(ReadingMode.fromPreference(getMangaReadingMode())),
        )
    }

    /**
     * Auto viewport entry point. Records the latest desired viewport and arms
     * it on the captured queue session immediately — scroll updates the
     * viewport without debounce, so async store/source preparation can never
     * drop the newest position. A session bind still in flight dispatches the
     * latest viewport when it completes.
     *
     * [kickCurrentPage] submits the initiating page as manual-lane work so a
     * user-intent dispatch (toggle on, reader entry) cannot be dropped by the
     * viewport's stale-revision guard when a newer scroll dispatch lands first.
     */
    internal fun handleAutoTranslation(
        currentPage: ReaderPage,
        kickCurrentPage: Boolean = false,
    ) {
        if (!translationPreferences.autoTranslate().get() ||
            !translationPreferences.translationEnabled().get()
        ) {
            return
        }
        if (inpaintModelMissing()) {
            maybeToastAutoInpaintMissing()
            return
        }
        val chapterKey = currentPage.chapter.chapter.id?.toString() ?: return
        readerCoordinator.sessionTokenForChapter(chapterKey)?.let { token ->
            dispatchViewport(token, currentPage, kickCurrentPage)
            return
        }
        readerCoordinator.beginSessionPreparation()
        viewModelScope.launchIO {
            try {
                if (!translationPreferences.autoTranslate().get() ||
                    !translationPreferences.translationEnabled().get()
                ) {
                    return@launchIO
                }
                val token = ensureQueueSession(currentPage.chapter) ?: return@launchIO
                if (!translationPreferences.autoTranslate().get() ||
                    !translationPreferences.translationEnabled().get()
                ) {
                    return@launchIO
                }
                val latestPage = owner.currentPageReaderPage()
                    ?.takeIf { it.chapter === currentPage.chapter }
                    ?: return@launchIO
                dispatchViewport(token, latestPage, kickCurrentPage)
            } finally {
                withContext(NonCancellable) {
                    readerCoordinator.endSessionPreparationAndReleaseIfIdle()
                }
            }
        }
    }

    /**
     * Binds (or reuses) the reader queue session for [chapter]: opens the
     * admitted translation session, binds the queue with the live compute
     * class, and installs the page work resolver. The async preparation joins
     * a concurrent bind instead of duplicating it.
     */
    internal suspend fun ensureQueueSession(chapter: ReaderChapter): ReaderSessionToken? {
        val manga = manga ?: return null
        val chapterId = chapter.chapter.id ?: return null
        val source = sourceManager.get(manga.source) as? HttpSource ?: return null
        val domainChapter = chapter.chapter.toDomainChapter() ?: return null
        val chapterKey = chapterId.toString()
        val expectedKey = "${source.id}:${manga.id}:$chapterId"
        val session = readerCoordinator.sessionForChapter(chapterKey)
            ?.takeIf { it.key == expectedKey }
            ?: readerCoordinator.openSession(manga, domainChapter, source)
            ?: return null
        val computeClass = currentTranslatorComputeClass()
        val previousToken = readerCoordinator.sessionTokenForChapter(chapterKey)
        val token = readerCoordinator.bindSession(session, computeClass) ?: return null
        val pages = chapter.pages.orEmpty()
        if (previousToken != token || autoReadinessLoader !== chapter.pageLoader) {
            installReaderSourceReadiness(chapter, token)
        }
        logcat(LogPriority.INFO) {
            "TachiyomiAT reader queue session bound: chapterId=$chapterId " +
                "generation=${token.readerGeneration} computeClass=${computeClass.name} pageCount=${pages.size}"
        }
        return token
    }

    /** Re-drives this chapter's queued demands after a lifecycle/memory/source event. */
    private fun reconcileCapturedSession() {
        val chapterKey = getCurrentChapter()?.chapter?.id?.toString() ?: return
        readerCoordinator.reconcileChapter(chapterKey)
    }

    /**
     * Arms the auto window demand set (exactly N, N+1) on the captured session
     * for the latest viewport. Rebinding the resolver keeps already-issued
     * stream handles valid when the reader replaced its page list.
     *
     * [kickCurrentPage] additionally submits the visible page through the
     * manual lane, whose work survives both a stale-revision dispatch drop and
     * the next viewport window trim — the viewport lanes alone are advisory
     * prefetch and may be superseded mid-flight by a scroll.
     */
    private fun dispatchViewport(
        token: ReaderSessionToken,
        currentPage: ReaderPage,
        kickCurrentPage: Boolean = false,
    ) {
        val session = readerCoordinator.sessionFor(token) ?: return
        val pages = currentPage.chapter.pages ?: return
        val currentIndex = pages.indexOfFirst { it === currentPage }
        if (currentIndex < 0) return
        val resolve = autoPageResolver.bind(token, session.store, pages)
        val configuredAheadTarget = 1
        logcat(LogPriority.INFO) {
            "TachiyomiAT auto-translate window: visible=$currentIndex " +
                "ahead=$configuredAheadTarget pageCount=${pages.size} pageKey=${resolvePageKey(currentPage)}"
        }
        readerCoordinator.updateViewport(
            token = token,
            pageIndex = currentIndex,
            pageCount = pages.size,
            resolve = resolve,
        )
        if (kickCurrentPage) {
            kickCurrentPageNow(token, currentIndex, resolve, currentPage)
        }
    }

    /**
     * Submits the initiating page as foreground demand. A scroll that lands
     * before the window dispatch runs drops the window enqueue entirely, so
     * without this lane the page the action started on is never enqueued.
     */
    private fun kickCurrentPageNow(
        token: ReaderSessionToken,
        pageIndex: Int,
        resolve: (Int) -> ReaderPageWork?,
        page: ReaderPage,
    ) {
        viewModelScope.launchIO {
            val work = resolve(pageIndex) ?: run {
                logcat(LogPriority.INFO) {
                    "TachiyomiAT auto-toggle kick: page ${page.index} stream not ready; " +
                        "loader readiness reconcile will re-drive it"
                }
                return@launchIO
            }
            when (val submission = readerCoordinator.submitPage(token, work, ReaderTrigger.MANUAL_TAP)) {
                is ReaderSubmission.Rejected -> logcat(LogPriority.WARN) {
                    "TachiyomiAT auto-toggle kick rejected for ${work.pageKey}: ${submission.outcome}"
                }
                else -> Unit
            }
        }
    }

    /**
     * Installs one loader-level source-readiness callback shared by pager and webtoon holders.
     * Both holders call PageLoader.loadPage(page), and HttpPageLoader invokes this hook after
     * originalStream is assigned. Weak references avoid making a loader retain the ViewModel or
     * chapter while the callback is waiting for a late network page.
     */
    private fun installReaderSourceReadiness(
        chapter: ReaderChapter,
        token: ReaderSessionToken,
    ) {
        synchronized(autoReadinessLock) {
            clearReaderSourceReadinessLocked()
            val pageLoader = chapter.pageLoader
            if (pageLoader != null) {
                val generation = autoReadinessGeneration.incrementAndGet()
                val controllerRef = WeakReference(this@ReaderTranslationController)
                val boundChapter = WeakReference(chapter)
                autoReadinessLoader = pageLoader
                pageLoader.onPageStreamReady = {
                    val controller = controllerRef.get()
                    val activeChapter = boundChapter.get()
                    if (controller != null && activeChapter != null) {
                        controller.onReaderSourceReady(activeChapter, token, generation)
                    }
                }
            }
        }
    }

    private fun onReaderSourceReady(
        chapter: ReaderChapter,
        token: ReaderSessionToken,
        readinessGeneration: Long,
    ) {
        synchronized(autoReadinessLock) {
            val activeToken = chapter.chapter.id?.let { readerCoordinator.sessionTokenForChapter(it.toString()) }
            val isActive = autoReadinessLoader != null &&
                readinessGeneration == autoReadinessGeneration.get() &&
                shouldReconcileReaderSourceReady(
                    currentChapter = state.value.currentChapter,
                    boundChapter = chapter,
                    activeSession = activeToken,
                    boundSession = token,
                    activeReadinessGeneration = autoReadinessGeneration.get(),
                    boundReadinessGeneration = readinessGeneration,
                    translationEnabled = translationPreferences.translationEnabled().get(),
                )
            if (isActive && !autoReadinessPokeInFlight) {
                autoReadinessPokeInFlight = true
                try {
                    readerCoordinator.reconcileChapter(chapter.chapter.id.toString())
                } finally {
                    autoReadinessPokeInFlight = false
                }
            }
        }
    }

    private fun clearReaderSourceReadinessLocked() {
        autoReadinessGeneration.incrementAndGet()
        autoReadinessLoader?.onPageStreamReady = null
        autoReadinessLoader = null
        autoReadinessPokeInFlight = false
    }

    private fun clearReaderSourceReadiness() {
        synchronized(autoReadinessLock) {
            clearReaderSourceReadinessLocked()
        }
    }

    private fun currentTranslatorComputeClass(): TranslatorComputeClass =
        TranslatorComputeClass.forConfiguration(
            category = translationPreferences.translationEngineCategory().get(),
            standardEngineName = translationPreferences.translationStandardEngine().get().name,
            aiEngineName = translationPreferences.translationAiEngine().get().name,
        )

    /**
     * Translates just the page the user is currently viewing. Used when the
     * Auto toggle is switched ON so the current page starts processing
     * immediately, instead of waiting for the next page-change event. The
     * manual-lane kick keeps that promise even when a quick scroll supersedes
     * the viewport dispatch while session preparation is still in flight.
     */
    internal fun translateCurrentPageForAuto() {
        val pages = getCurrentChapter()?.pages ?: return
        val page = pages.getOrNull(chapterPageIndex) as? ReaderPage ?: return
        handleAutoTranslation(page, kickCurrentPage = true)
    }

    /** Reader auto-toggle transition; explicit taps remain in the captured session after auto-off. */
    internal fun onReaderAutoToggled(enabled: Boolean) {
        if (enabled && !translationPreferences.translationEnabled().get()) return
        val chapterKey = getCurrentChapter()?.chapter?.id?.toString() ?: return
        if (enabled && inpaintModelMissing()) {
            // The UI switch is bound to the pref; revert it so Auto stays off.
            translationPreferences.autoTranslate().set(false)
            Injekt.get<Application>().toast(ATMR.strings.reader_auto_inpaint_model_missing_toast)
            return
        }
        val hadAutomaticDemand = readerCoordinator.setAutoEnabled(chapterKey, enabled)
        if (enabled) {
            if (translationPreferences.translationEnabled().get()) {
                translateCurrentPageForAuto()
            }
            return
        }
        if (hadAutomaticDemand) {
            val context = Injekt.get<Application>()
            context.toast(ATMR.strings.auto_translation_disabled_toast)
        }
    }

    /**
     * Engine-family change with Auto on: drop the captured binding so the next
     * dispatch rebinds the queue session with the fresh compute class — the
     * queue's rebind drains the old epoch's demand set — then re-kick the
     * current page through the same viewport path.
     */
    internal fun rebindForComputeEpochChange() {
        if (!translationPreferences.autoTranslate().get() ||
            !translationPreferences.translationEnabled().get()
        ) {
            return
        }
        readerCoordinator.beginSessionPreparation()
        viewModelScope.launchIO {
            try {
                if (translationPreferences.autoTranslate().get() &&
                    translationPreferences.translationEnabled().get()
                ) {
                    val chapter = getCurrentChapter() ?: return@launchIO
                    val token = ensureQueueSession(chapter) ?: return@launchIO
                    if (!translationPreferences.autoTranslate().get() ||
                        !translationPreferences.translationEnabled().get()
                    ) {
                        return@launchIO
                    }
                    val currentPage = owner.currentPageReaderPage() ?: return@launchIO
                    if (currentPage.chapter === chapter) dispatchViewport(token, currentPage, kickCurrentPage = true)
                }
            } finally {
                withContext(NonCancellable) {
                    readerCoordinator.endSessionPreparationAndReleaseIfIdle()
                }
            }
        }
    }

    internal fun resetAutoTranslationState() {
        // Invalidate loader callbacks and resolver-held page/stream handles before any caller
        // cancels a queue session or unreferences the chapter's loader resources.
        autoColorizeInFlight.clear()
        clearReaderSourceReadiness()
        autoPageResolver.invalidate()
    }

    private val actions by lazy { ReaderTranslationActions(this) }
    private val observation by lazy { ReaderTranslationObservationController(this) }

    internal suspend fun cancelTranslationForChapter(chapter: ReaderChapter) = actions.cancelTranslationForChapter(chapter)
    internal fun deleteCurrentChapterTranslation() = actions.deleteCurrentChapterTranslation()
    internal fun translateSinglePage(page: ReaderPage, force: Boolean? = null) = actions.translateSinglePage(page, force)
    internal fun confirmPageRetranslation(page: ReaderPage) = actions.confirmPageRetranslation(page)

    internal fun colorizeCurrentChapter() = actions.colorizeCurrentChapter()

    internal fun colorizeCurrentPage() = actions.colorizeCurrentPage()
    internal fun confirmBatchReaderSwitch(request: ReaderViewModel.Dialog.BatchReaderSwitch) = actions.confirmBatchReaderSwitch(request)
    internal fun cancelSinglePageTranslation(page: ReaderPage) = actions.cancelSinglePageTranslation(page)
    internal fun stopAllTranslation() = actions.stopAllTranslation()
    internal fun retryCurrentBatch(force: Boolean = false) = actions.retryCurrentBatch(force)
    internal fun setTranslationEnabled(enabled: Boolean) {
        translationPreferences.translationEnabled().set(enabled)
    }

    internal fun setAutoTranslate(auto: Boolean) {
        translationPreferences.autoTranslate().set(auto)
    }

    internal fun handleAutoColorize(currentPage: ReaderPage) {
        if (!translationPreferences.translationColorizationEnabled().get() ||
            !translationPreferences.autoColorize().get()
        ) {
            return
        }
        val pages = currentPage.chapter.pages ?: return
        val currentIndex = pages.indexOfFirst { it === currentPage }
        if (currentIndex < 0) return

        val targets = listOfNotNull(
            pages.getOrNull(currentIndex),
            pages.getOrNull(currentIndex + 1),
        ).filterIsInstance<ReaderPage>()

        val manga = manga ?: return
        val source = sourceManager.get(manga.source) as? HttpSource ?: return

        for (targetPage in targets) {
            val pageKey = resolvePageKey(targetPage)
            val inFlightKey = "${targetPage.chapter.chapter.id ?: targetPage.chapter.chapter.name}:$pageKey"
            if (!autoColorizeInFlight.add(inFlightKey)) {
                continue
            }

            viewModelScope.launchIO {
                try {
                    val store = currentTranslationStore
                    if (store != null) {
                        val translation = targetPage.translation
                        if (translation == null || translation.blocks.isEmpty()) {
                            val hydrated = store.getOrLoadPageSnapshot(pageKey)
                            if (hydrated != null) {
                                targetPage.translation = hydrated
                            }
                        }
                    }

                    if (targetPage.translation?.coloredImageName != null &&
                        targetPage.translation?.coloringStatus == StageStatus.READY
                    ) {
                        // Reuse valid saved colors without text detection or color re-execution
                        rebindTranslatedStreamForPref(targetPage)
                        targetPage.showTranslatedImage = true
                        eventChannel.trySend(ReaderViewModel.Event.RefreshTranslationPages(setOf(targetPage)))
                        mutableState.update { it.copy(translationRefreshToken = System.currentTimeMillis()) }
                        return@launchIO
                    }

                    val streamFn = actions.resolveColorizePageStreamFn(targetPage, source)
                    if (streamFn == null) {
                        logcat(LogPriority.WARN) { "Auto-colorize stream resolution failed for $pageKey" }
                        reportAutoColorizeFailure(targetPage, currentPage, PageColorizeOutcome.DECODE_FAILED)
                        return@launchIO
                    }
                    val domainChapter = targetPage.chapter.chapter.toDomainChapter() ?: return@launchIO
                    // AUTO origin: denied while a pipeline stage owns the page,
                    // never preempting it — the pipeline colorizes its own pages
                    // as a post-inpaint stage when it finishes.
                    val outcome = translationManager.colorizeCurrentPage(
                        manga = manga,
                        chapter = domainChapter,
                        source = source,
                        pageKey = pageKey,
                        streamFn = streamFn,
                        origin = PageWriteOrigin.AUTO,
                    )
                    if (outcome == PageColorizeOutcome.COMPLETED) {
                        rebindTranslatedStreamForPref(targetPage)
                        targetPage.showTranslatedImage = true
                        eventChannel.trySend(ReaderViewModel.Event.RefreshTranslationPages(setOf(targetPage)))
                        mutableState.update { it.copy(translationRefreshToken = System.currentTimeMillis()) }
                    } else {
                        logcat(LogPriority.WARN) {
                            "Auto-colorize did not complete for $pageKey: $outcome"
                        }
                        reportAutoColorizeFailure(targetPage, currentPage, outcome)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Throwable) {
                    logcat(LogPriority.WARN, e) { "Auto-colorize error on page $pageKey" }
                } finally {
                    autoColorizeInFlight.remove(inFlightKey)
                }
            }
        }
    }

    /**
     * Surfaces an auto-colorize failure for the page the user is looking at —
     * every non-COMPLETED outcome was silently dropped before. Pages ahead of
     * the viewport only log: toast storms while flipping pages are worse.
     */
    private suspend fun reportAutoColorizeFailure(
        targetPage: ReaderPage,
        currentPage: ReaderPage,
        outcome: PageColorizeOutcome,
    ) {
        if (targetPage !== currentPage) return
        withUIContext {
            val app = Injekt.get<Application>()
            when (outcome) {
                PageColorizeOutcome.UNAVAILABLE -> app.toast(ATMR.strings.manga_colorize_unavailable)
                PageColorizeOutcome.PAGE_BUSY -> app.toast(ATMR.strings.reader_colorize_page_busy)
                else -> app.toast(ATMR.strings.reader_colorize_page_failed)
            }
        }
    }

    internal fun colorizeCurrentPageForAuto() {
        val page = owner.currentPageReaderPage() ?: return
        handleAutoColorize(page)
    }

    internal fun setAutoColorize(auto: Boolean) {
        translationPreferences.autoColorize().set(auto)
        if (auto && translationPreferences.translationColorizationEnabled().get()) {
            colorizeCurrentPageForAuto()
        }
    }

    /** TachiyomiAT: idle translate button ghost vs. show-only-with-controls. */
    internal fun setTranslateButtonWithControls(withControls: Boolean) {
        translationPreferences.translateButtonWithControls().set(withControls)
    }

    internal fun setTranslateFromLanguage(language: String) {
        translationPreferences.translateFromLanguage().set(language)
        val recent = TranslationPreferences.decodeRecentLanguages(translationPreferences.translationRecentLanguagesFrom().get())
        val updated = TranslationPreferences.encodeRecentLanguages(listOf(language) + recent)
        translationPreferences.translationRecentLanguagesFrom().set(updated)
    }

    internal fun setTranslateToLanguage(language: String) {
        translationPreferences.translateToLanguage().set(language)
        val recent = TranslationPreferences.decodeRecentLanguages(translationPreferences.translationRecentLanguagesTo().get())
        val updated = TranslationPreferences.encodeRecentLanguages(listOf(language) + recent)
        translationPreferences.translationRecentLanguagesTo().set(updated)
    }

    internal fun setOcrModel(model: OcrModel) {
        val fromValue = translationPreferences.translateFromLanguage().get()
        val language = TextRecognizerLanguage.entries.firstOrNull { it.name == fromValue } ?: TextRecognizerLanguage.CHINESE
        OcrModelCatalog.preferenceFor(translationPreferences, language).set(model)
    }

    internal fun setTranslationInpaintingMode(mode: String) {
        translationPreferences.translationInpaintingMode().set(mode)
    }

    internal fun setTranslationInpaintingNeuralModel(model: NeuralInpaintModel) {
        translationPreferences.translationInpaintingNeuralModel().set(model)
    }

    internal fun setTranslationColorizationEnabled(enabled: Boolean) {
        translationPreferences.translationColorizationEnabled().set(enabled)
    }

    internal fun setTranslationColorizationModel(model: ColorizationModel) {
        translationPreferences.translationColorizationModel().set(model)
    }

    internal fun setTranslationUpscalingEnabled(enabled: Boolean) {
        translationPreferences.translationUpscalingEnabled().set(enabled)
    }

    internal fun setTranslationUpscalingModel(model: UpscalingModel) {
        translationPreferences.translationUpscalingModel().set(model)
    }

    internal fun setTranslationEngineCategory(category: TranslationEngineCategory) {
        translationPreferences.translationEngineCategory().set(category)
    }

    internal fun setTranslationStandardEngine(engine: StandardEngine) {
        translationPreferences.translationStandardEngine().set(engine)
    }

    internal fun setTranslationDeeplApiKey(key: String) {
        translationPreferences.translationDeeplApiKey().set(key)
    }

    internal fun setTranslationAzureApiKey(key: String) {
        translationPreferences.translationAzureApiKey().set(key)
    }

    internal fun setTranslationAzureRegion(region: String) {
        translationPreferences.translationAzureRegion().set(region.trim())
    }

    internal fun setTranslationAiEngine(engine: AiEngine) {
        translationPreferences.translationAiEngine().set(engine)
    }

    internal fun setTranslationAiApiKey(key: String) {
        val engine = translationPreferences.translationAiEngine().get()
        translationPreferences.translationAiApiKey(engine).set(key)
    }

    internal fun setTranslationAiBaseUrl(url: String) {
        val engine = translationPreferences.translationAiEngine().get()
        translationPreferences.translationAiBaseUrl(engine)?.set(url)
    }

    internal fun setTranslationAiModel(model: String) {
        val engine = translationPreferences.translationAiEngine().get()
        translationPreferences.translationAiModel(engine).set(model)
        val recentPref = translationPreferences.translationAiRecentModels(engine)
        val recentModels = TranslationPreferences.decodeRecentModels(recentPref.get())
        recentPref.set(TranslationPreferences.encodeRecentModels(listOf(model) + recentModels))
    }

    internal fun fetchAiModels() {
        val aiEngine = translationPreferences.translationAiEngine().get()
        val key = translationPreferences.translationAiApiKey(aiEngine).get()
        val url = translationPreferences.translationAiBaseUrl(aiEngine)?.get().orEmpty()

        aiModelFetchState.value = AiModelListState.Loading(if (aiEngine == AiEngine.LMSTUDIO) url else key)
        viewModelScope.launch {
            try {
                val result = AiModelFetcher.fetch(aiEngine, key, url)
                aiModelFetchState.value = when (result) {
                    is AiModelFetcher.Result.Success -> AiModelListState.Loaded(result.models)
                    is AiModelFetcher.Result.InvalidKey -> AiModelListState.Failed("Invalid or expired API key")
                    is AiModelFetcher.Result.NoModels -> AiModelListState.Loaded(emptyList())
                    is AiModelFetcher.Result.Error -> AiModelListState.Failed(result.message)
                }
            } catch (e: Exception) {
                aiModelFetchState.value = AiModelListState.Failed(e.message ?: "Unknown error")
            }
        }
    }

    /**
     * TachiyomiAT: cancel all translation work when the reader
     * is backgrounded or the activity is finishing. Previously, only onCleared()
     * (ViewModel destruction) cancelled translation work, which meant background
     * translation kept consuming battery, bandwidth, and the single translator
     * permit for minutes after the user switched apps. Called from onPause()
     * and finish() in ReaderActivity.
     */
    internal fun cancelTranslationsOnBackground() {
        resetAutoTranslationState()
        translationManager.stopReaderTranslations("reader backgrounded")
        // TachiyomiAT: evict registered reader page streams so their captured
        // page bytes are freed while the reader sits in the background, instead
        // of pinning them in the process-lifetime map.
        streamRegistry.clearAll()
    }

    /**
     * TachiyomiAT: counterpart to [cancelTranslationsOnBackground]. On resume,
     * re-arm auto-translation only when the user still has it enabled: re-attach
     * the translated-image streams background evicted ([streamRegistry.clearAll]),
     * bounded to the warm window, then re-kick the current page through the
     * existing auto dispatch path ([translateCurrentPageForAuto]).
     *
     * Manual-stop gating: there is NO separate "stopped" sentinel in this VM.
     * The only reliable stop signal is autoTranslate()==false — the init block
     * forces it off on reader entry, and the settings sheet flips it off when the
     * user stops Auto (its .changes() collector then cancels). Backgrounding does
     * NOT touch the pref, so a still-on Auto surviving a background trip is
     * exactly the case to resume, while a user-stopped Auto stays false and is
     * skipped. translationEnabled() is gated as well to match the live auto
     * dispatch sites (onPageSelected / loadChapter), which all require both.
     */
    internal fun resumeTranslationsOnForeground() {
        // Foreground resume is a real lifecycle/memory-recovery signal for
        // deferred demands (memory/source); it must not wait for a page change
        // before re-driving the captured session's queued work.
        reconcileCapturedSession()
        if (!translationPreferences.translationEnabled().get()) return
        if (!translationPreferences.autoTranslate().get()) return
        val chapter = getCurrentChapter() ?: return
        if (chapterPageIndex < 0) return
        viewModelScope.launch {
            updateTranslationWorkingSet(chapter, chapterPageIndex, dispatchRefresh = true)
            translateCurrentPageForAuto()
        }
    }

    internal fun onMemoryPressure(level: Int) {
        translationManager.onMemoryPressure(level)
        // The trim callback is the reader's real memory-budget signal. A later
        // callback or foreground resume re-opens admission without navigation.
        reconcileCapturedSession()
        // CP8: only reset the live display state under genuine foreground memory pressure.
        // The previous `level >= TRIM_MEMORY_RUNNING_LOW` check fired on UI_HIDDEN(20)/
        // BACKGROUND(40)/MODERATE(60) too (they all exceed RUNNING_LOW(15)), so every
        // app-background trip blanked the translation indicator. Gate on the classified
        // Critical class instead so a benign background trim leaves the display state alone.
        if (MemoryPressurePolicy.classify(level) == MemoryPressureClass.Critical) {
            liveTranslationState = Translation.State.NOT_TRANSLATED
            recomputeTranslationState()
        }
    }

    internal suspend fun refreshWorkingSetOnBatchComplete(chapter: ReaderChapter, currentIndex: Int) {
        val manga = manga ?: return
        val source = sourceManager.get(manga.source) as? HttpSource ?: return
        val pages = chapter.pages?.filterIsInstance<ReaderPage>() ?: return
        if (pages.isEmpty()) return

        val colorizationEnabled = translationPreferences.translationColorizationEnabled().get()
        val translationEnabled = translationPreferences.translationEnabled().get()
        val changedPages = linkedSetOf<ReaderPage>()
        val readingMode = ReadingMode.fromPreference(getMangaReadingMode())
        val attachRadius = ReaderPageWarmWindow.attachRadiusFor(readingMode)

        for ((listIndex, page) in pages.withIndex()) {
            val isWarm = ReaderPageWarmWindow.contains(listIndex, currentIndex, pages.lastIndex, radius = attachRadius)
            if (isWarm) {
                bindTranslatedStream(page, manga, chapter, source, resolvePageKey(page))
                val isDisplayReady = page.translation?.let {
                    it.isColorizeOnlyComplete || it.isTranslationDisplayReady || it.displayImageName(colorizationEnabled) != null
                } == true
                if (isDisplayReady && translationEnabled && !page.translationToggled) {
                    page.showTranslatedImage = true
                }
                if (page.showTranslatedImage || isDisplayReady) {
                    changedPages += page
                }
            }
        }
        if (changedPages.isNotEmpty()) {
            eventChannel.trySend(ReaderViewModel.Event.RefreshTranslationPages(changedPages))
            mutableState.update { it.copy(translationRefreshToken = System.currentTimeMillis()) }
        }
    }

    internal fun observeTranslationState() = observation.observeTranslationState()
    internal suspend fun observeLiveTranslationStore() = observation.observeLiveTranslationStore()
    internal fun observePageView(page: ReaderPage): Flow<eu.kanade.translation.model.PageView>? = observation.observePageView(page)
    internal fun observePageWork(page: ReaderPage): Flow<ReaderTranslationObservationController.PageWork>? =
        observation.observePageWork(page)
    internal fun resolvePageKey(page: ReaderPage): String = observation.resolvePageKeyFor(page)
}
