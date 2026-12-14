package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.drawable.BitmapDrawable
import android.view.LayoutInflater
import androidx.annotation.ColorInt
import androidx.core.view.isVisible
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.TranslateButtonMode
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.shouldGhostTranslateButton
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.reader.viewer.selectReaderTranslationOverlayBinding
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.widget.ViewPagerAdapter
import eu.kanade.translation.diagnostics.TelemetryTrace
import eu.kanade.translation.model.displayImageName
import eu.kanade.translation.model.isColorizeOnlyComplete
import eu.kanade.translation.model.isStageRunning
import eu.kanade.translation.model.isTranslationDisplayReady
import eu.kanade.translation.model.shouldShowTranslationOverlay
import eu.kanade.translation.model.toPageDisplayProjection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import mihon.app.di.globalAppGraph
import okio.Buffer
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.util.Locale

/**
 * View of the ViewPager that contains a page of a chapter.
 */
@SuppressLint("ViewConstructor")
class PagerPageHolder(
    readerThemedContext: Context,
    val viewer: PagerViewer,
    val page: ReaderPage,
    internal var extraPage: ReaderPage? = null,
    // KMK -->
    @ColorInt private val seedColor: Int? = null,
    // KMK <--
    private val readerPreferences: ReaderPreferences = globalAppGraph.readerPreferences,
) : ReaderPageImageView(readerThemedContext), ViewPagerAdapter.PositionableView {

    // AT --> Translation state & preferences
    private val translationPreferences = globalAppGraph.translationPreferences
    private var showTranslations = true
    private var translationEnabled = translationPreferences.translationEnabled().get()
    private var menuVisible = viewer.activity.viewModel.state.value.menuVisible
    private var translateButtonWithControls = translationPreferences.translateButtonWithControls().get()
    private var colorizationEnabled = translationPreferences.translationColorizationEnabled().get()
    // AT <--

    /**
     * Item that identifies this view. Needed by the adapter to not recreate views.
     */
    override val item
        get() = page to extraPage

    /**
     * Loading progress bar to indicate the current progress.
     */
    internal var progressIndicator: ReaderProgressIndicator? = null

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderErrorBinding? = null

    private var holderScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    internal val scope: CoroutineScope
        get() = holderScope

    /**
     * Job for loading the page and processing changes to the page's status.
     */
    private var loadJob: Job? = null

    /**
     * Job for loading the extra page.
     */
    private var extraLoadJob: Job? = null

    private var lastShownImageName: String? = null
    private var handoffBitmap: Bitmap? = null

    fun releaseHandoffBitmap() {
        handoffBitmap?.let { if (!it.isRecycled) it.recycle() }
        handoffBitmap = null
    }

    private fun imageConfig() = Config(
        zoomDuration = viewer.config.doubleTapAnimDuration,
        minimumScaleType = viewer.config.imageScaleType,
        cropBorders = viewer.config.imageCropBorders,
        zoomStartPosition = viewer.config.imageZoomType,
        landscapeZoom = viewer.config.landscapeZoom,
        // KMK -->
        disableZoomIn = viewer.config.disableZoomIn,
        doubleTapZoom = viewer.config.doubleTapZoom,
        landscapeZoomScaleType = viewer.config.landscapeZoomScaleType,
        // KMK <--
    )

    init {
        showTranslations = readerPreferences.showTranslations().get()
        onTranslateClicked = {
            viewer.activity.viewModel.translateSinglePage(page)
        }
        onCancelTranslateClicked = {
            viewer.activity.viewModel.cancelSinglePageTranslation(page)
        }
        syncTranslateButtonState()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!holderScope.isActive) {
            holderScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
        loadJob = holderScope.launch { loadPageAndProcessStatus(1) }
        // SY -->
        extraLoadJob = holderScope.launch { loadPageAndProcessStatus(2) }
        // SY <--

        readerPreferences.showTranslations().changes().onEach {
            showTranslations = it
            page.showTranslatedImage = it && page.translatedStream != null
            if (page.originalStream != null && page.translatedStream != null) {
                setImage()
            }
        }.launchIn(holderScope)

        translationPreferences.translationEnabled().changes().onEach { enabled ->
            translationEnabled = enabled
            if (!isPageBeingTranslated()) {
                syncTranslateButtonState()
            }
        }.launchIn(holderScope)

        viewer.activity.viewModel.observePageView(page)
            ?.onEach { refreshTranslation() }
            ?.launchIn(holderScope)

        viewer.activity.viewModel.state
            .map { it.menuVisible }
            .distinctUntilChanged()
            .onEach {
                menuVisible = it
                if (!isPageBeingTranslated()) syncTranslateButtonState()
            }
            .launchIn(holderScope)

        holderScope.launch {
            translationPreferences.translateButtonWithControls().changes()
                .collect { withControls ->
                    translateButtonWithControls = withControls
                    if (!isPageBeingTranslated()) syncTranslateButtonState()
                }
        }

        translationPreferences.translationColorizationEnabled().changes().onEach { enabled ->
            colorizationEnabled = enabled
            viewer.activity.viewModel.rebindTranslatedStreamForPref(page)
            refreshTranslation()
        }.launchIn(holderScope)
    }

    private fun isPageBeingTranslated(): Boolean = page.translation?.isStageRunning == true

    private fun isShowingCommittedTranslatedImage(): Boolean {
        val translation = page.translation ?: return false
        val display = translation.toPageDisplayProjection()
        return display.displayReady && page.showTranslatedImage
    }

    private fun syncTranslateButtonState() {
        val isBeingTranslated = isPageBeingTranslated()
        setTranslationDimmed(isBeingTranslated && !isShowingCommittedTranslatedImage())
        setTranslationGhost(
            shouldGhostTranslateButton(
                mode = if (translateButtonWithControls) TranslateButtonMode.WITH_CONTROLS else TranslateButtonMode.ADAPTIVE,
                menuVisible = menuVisible,
                translating = isBeingTranslated,
            ),
        )
        if (isBeingTranslated) {
            showTranslateButton(true)
            setTranslating(true)
        } else {
            showTranslateButton(translationEnabled && !(translateButtonWithControls && !menuVisible))
            setTranslating(false)
        }
    }

    /**
     * Called when this view is detached from the window. Unsubscribes any active subscription.
     */
    @SuppressLint("ClickableViewAccessibility")
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        loadJob?.cancel()
        loadJob = null
        extraLoadJob?.cancel()
        extraLoadJob = null
        setTranslationDimmed(false)
        holderScope.cancel()
    }

    private fun initProgressIndicator() {
        if (progressIndicator == null) {
            progressIndicator = ReaderProgressIndicator(
                context = context,
                // KMK -->
                seedColor = seedColor,
                // KMK <--
            )
            addView(progressIndicator)
        }
    }

    private suspend fun loadPageAndProcessStatus(pageIndex: Int) {
        // SY -->
        val page = if (pageIndex == 1) page else extraPage
        page ?: return
        // SY <--
        val loader = page.chapter.pageLoader ?: return
        supervisorScope {
            launchIO {
                loader.loadPage(page)
            }
            page.statusFlow.collectLatest { state ->
                when (state) {
                    Page.State.Queue -> setQueued()
                    Page.State.LoadPage -> setLoading()
                    Page.State.DownloadImage -> {
                        setDownloading()
                        page.progressFlow.collectLatest { value ->
                            progressIndicator?.setProgress(value)
                        }
                    }
                    Page.State.Ready -> {
                        setImage()
                        viewer.onPageReady(page)
                    }
                    is Page.State.Error -> setError(state.error)
                }
            }
        }
    }

    private fun setQueued() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    private fun setLoading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    private fun setDownloading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    private suspend fun setImage() {
        if (extraPage == null) {
            progressIndicator?.setProgress(0)
        } else {
            progressIndicator?.setProgress(95)
        }

        // AT --> Eagerly resolve translated stream & overlay bindings
        if (page.translatedStream == null && showTranslations) {
            viewer.activity.viewModel.attachTranslatedStreamForPage(page)
        }
        if (!page.translationToggled) {
            page.showTranslatedImage = showTranslations &&
                (page.translatedStream != null || page.translation?.shouldShowTranslationOverlay == true)
        }

        val streamFn = page.stream ?: return
        val streamFn2 = extraPage?.stream

        prepareTranslationImage(page.showTranslatedImage)
        if (extraPage == null) {
            selectReaderTranslationOverlayBinding(page.showTranslatedImage, page.translation).let { overlay ->
                setTranslationBlocks(overlay.blocks, overlay.pageWidth, overlay.pageHeight)
            }
        } else {
            setTranslationBlocks(emptyList(), 0, 0)
        }

        lastShownImageName = if (page.showTranslatedImage) {
            page.translation?.displayImageName(colorizationEnabled)
        } else {
            null
        }

        syncTranslateButtonState()

        // Fast bitmap handoff from colorize commit when single-page
        if (extraPage == null && page.showTranslatedImage) {
            val handoffName = page.translation?.displayImageName(colorizationEnabled)
            val handoff = handoffName?.let(viewer.activity.viewModel::pollColoredBitmapHandoff)
            if (handoff != null) {
                val previous = handoffBitmap
                handoffBitmap = handoff
                setImage(BitmapDrawable(context.resources, handoff), imageConfig())
                syncTranslateButtonState()
                removeErrorLayout()
                previous?.let { if (!it.isRecycled) it.recycle() }
                return
            }
        }
        // AT <--

        try {
            val (source, isAnimated, background) = withIOContext {
                val startNanos = System.nanoTime()
                val primaryBuffer = streamFn().use { Buffer().readFrom(it) }
                // SY -->
                val secondaryBuffer = if (extraPage != null) {
                    streamFn2?.invoke()?.use { Buffer().readFrom(it) }
                } else {
                    null
                }
                val itemSource = if (viewer.config.dualPageSplit) {
                    secondaryBuffer?.close()
                    process(item.first, primaryBuffer)
                } else {
                    mergePages(primaryBuffer, secondaryBuffer)
                }
                // SY <--
                val isAnimated = ImageUtil.isAnimatedAndSupported(itemSource)
                val durationMs = (System.nanoTime() - startNanos) / 1_000_000.0
                TelemetryTrace.log(
                    domain = "viewer",
                    event = "page_stream_process",
                    "pageIndex" to page.index,
                    "isAnimated" to isAnimated,
                    "durationMs" to String.format(Locale.US, "%.2f", durationMs),
                )
                val background = if (!isAnimated && viewer.config.automaticBackground) {
                    ImageUtil.chooseBackground(context, itemSource.peek())
                } else {
                    null
                }
                Triple(itemSource, isAnimated, background)
            }
            if (!holderScope.isActive) return
            withUIContext {
                if (!holderScope.isActive) return@withUIContext
                setImage(
                    source,
                    isAnimated,
                    imageConfig(),
                )
                releaseHandoffBitmap()
                if (!isAnimated) {
                    pageBackground = background
                }
                syncTranslateButtonState()
                removeErrorLayout()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            TelemetryTrace.log(
                domain = "viewer",
                event = "page_stream_process_error",
                "pageIndex" to page.index,
                "errorType" to e.javaClass.simpleName,
                "errorMessage" to (e.message ?: "none"),
            )
            withUIContext {
                setError(e)
            }
        }
    }

    fun refreshTranslation() {
        val streamAvailable = page.translatedStream != null
        val newName = page.translation?.displayImageName(colorizationEnabled)
        val hasDisplayImage = newName != null
        val isDisplayReady = page.translation?.let {
            it.isColorizeOnlyComplete || it.isTranslationDisplayReady
        } == true

        val wantTranslated = if (page.translationToggled) {
            page.showTranslatedImage && (streamAvailable || hasDisplayImage)
        } else {
            showTranslations && (
                streamAvailable ||
                    hasDisplayImage ||
                    isDisplayReady ||
                    page.translation?.shouldShowTranslationOverlay == true
                )
        }

        val alreadyShowingCorrectImage = if (wantTranslated) {
            if (newName != null) {
                page.showTranslatedImage && newName == lastShownImageName
            } else {
                page.showTranslatedImage && lastShownImageName == null
            }
        } else {
            !page.showTranslatedImage && lastShownImageName == null
        }

        if (wantTranslated) {
            if (!alreadyShowingCorrectImage) {
                page.showTranslatedImage = true
                loadJob?.cancel()
                loadJob = holderScope.launch { setImage() }
            }
        } else {
            if (!alreadyShowingCorrectImage) {
                page.showTranslatedImage = false
                loadJob?.cancel()
                loadJob = holderScope.launch { setImage() }
            }
        }

        syncTranslateButtonState()
        prepareTranslationImage(page.showTranslatedImage)
        val overlay = if (extraPage == null) {
            selectReaderTranslationOverlayBinding(page.showTranslatedImage, page.translation)
        } else {
            eu.kanade.tachiyomi.ui.reader.viewer.ReaderTranslationOverlayBinding(emptyList(), 0, 0)
        }
        viewer.activity.runOnUiThread {
            setTranslationBlocks(overlay.blocks, overlay.pageWidth, overlay.pageHeight)
        }
    }

    private fun setError(error: Throwable? = null) {
        progressIndicator?.hide()
        setTranslationDimmed(false)
        showErrorLayout(error)
    }

    override fun onImageLoaded() {
        super.onImageLoaded()
        progressIndicator?.hide()
    }

    override fun onImageLoadError(error: Throwable?) {
        super.onImageLoadError(error)
        setError(error)
    }

    override fun onScaleChanged(newScale: Float) {
        super.onScaleChanged(newScale)
        viewer.activity.hideMenu()
    }

    override fun onCenterChanged(newCenter: PointF?) {
        super.onCenterChanged(newCenter)
    }

    private fun showErrorLayout(error: Throwable?): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), this, true)
            errorLayout?.actionRetry?.viewer = viewer
            errorLayout?.actionRetry?.setOnClickListener {
                page.chapter.pageLoader?.retryPage(page)
            }
        }

        val imageUrl = page.imageUrl
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl != null) {
            if (imageUrl.startsWith("http", true)) {
                errorLayout?.actionOpenInWebView?.viewer = viewer
                errorLayout?.actionOpenInWebView?.setOnClickListener {
                    val sourceId = viewer.activity.viewModel.manga?.source
                    val intent = WebViewActivity.newIntent(context, imageUrl, sourceId)
                    context.startActivity(intent)
                }
            }
        }

        errorLayout?.errorMessage?.text = with(context) { error?.formattedMessage }
            ?: context.stringResource(MR.strings.decode_image_error)

        errorLayout?.root?.isVisible = true
        return errorLayout!!
    }

    private fun removeErrorLayout() {
        errorLayout?.root?.isVisible = false
        errorLayout = null
    }
}
