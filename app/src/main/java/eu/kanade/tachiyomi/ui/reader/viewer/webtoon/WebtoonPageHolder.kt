package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.annotation.ColorInt
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.TranslateButtonMode
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.shouldGhostTranslateButton
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.reader.viewer.selectReaderTranslationOverlayBinding
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.dpToPx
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
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import okio.Buffer
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.util.Locale

internal data class ReaderHolderBindFence<T : Any>(
    val generation: Int,
    val page: T,
) {
    fun isCurrent(currentGeneration: Int, currentPage: T?): Boolean =
        generation == currentGeneration && page === currentPage

    fun dispatchIfCurrent(currentGeneration: Int, currentPage: T?, action: () -> Unit): Boolean {
        if (!isCurrent(currentGeneration, currentPage)) return false
        action()
        return true
    }
}

/**
 * Holder of the webtoon reader for a single page of a chapter.
 */
class WebtoonPageHolder(
    private val frame: ReaderPageImageView,
    viewer: WebtoonViewer,
    // KMK -->
    @ColorInt private val seedColor: Int? = null,
    // KMK <--
) : WebtoonBaseHolder(frame, viewer) {

    private val showTranslations get() = viewer.translationPrefs.showTranslations
    private val translationEnabled get() = viewer.translationPrefs.translationEnabled
    private val colorizationEnabled get() = viewer.translationPrefs.colorizationEnabled

    private val progressIndicator = createProgressIndicator()
    private lateinit var progressContainer: ViewGroup
    private var errorLayout: ReaderErrorBinding? = null

    private val parentHeight
        get() = viewer.recycler.height.takeIf { it > 0 }
            ?: itemView.resources.displayMetrics.heightPixels

    private var page: ReaderPage? = null

    private var holderScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var loadJob: Job? = null
    private var pageViewJob: Job? = null
    private var lastShownImageName: String? = null
    private var handoffBitmap: Bitmap? = null
    private var bindGeneration: Int = 0

    private fun releaseHandoffBitmap() {
        handoffBitmap?.let { if (!it.isRecycled) it.recycle() }
        handoffBitmap = null
    }

    private fun imageConfig() = ReaderPageImageView.Config(
        zoomDuration = viewer.config.doubleTapAnimDuration,
        minimumScaleType = SubsamplingScaleImageView.SCALE_TYPE_FIT_WIDTH,
        cropBorders =
        (viewer.config.imageCropBorders && viewer.isContinuous) ||
            (viewer.config.continuousCropBorders && !viewer.isContinuous),
    )

    init {
        refreshLayoutParams()

        frame.onImageLoaded = { onImageDecoded() }
        frame.onImageLoadError = { error -> setError(error) }
        frame.onScaleChanged = { viewer.activity.hideMenu() }

        frame.onTranslateClicked = {
            page?.let { viewer.activity.viewModel.translateSinglePage(it) }
        }
        frame.onCancelTranslateClicked = {
            page?.let { viewer.activity.viewModel.cancelSinglePageTranslation(it) }
        }
    }

    private fun isPageBeingTranslated(): Boolean = page?.translation?.isStageRunning == true

    private fun isShowingCommittedTranslatedImage(): Boolean {
        val boundPage = page ?: return false
        val translation = boundPage.translation ?: return false
        val display = translation.toPageDisplayProjection()
        return display.displayReady && boundPage.showTranslatedImage
    }

    private fun syncTranslateButtonState() {
        val isBeingTranslated = isPageBeingTranslated()
        frame.setTranslationDimmed(isBeingTranslated && !isShowingCommittedTranslatedImage())
        frame.setTranslationGhost(
            shouldGhostTranslateButton(
                mode = if (viewer.translationPrefs.translateButtonWithControls) {
                    TranslateButtonMode.WITH_CONTROLS
                } else {
                    TranslateButtonMode.ADAPTIVE
                },
                menuVisible = viewer.translationPrefs.menuVisible,
                translating = isBeingTranslated,
            ),
        )
        if (isBeingTranslated) {
            frame.showTranslateButton(true)
            frame.setTranslating(true)
        } else {
            frame.showTranslateButton(
                translationEnabled && !(viewer.translationPrefs.translateButtonWithControls && !viewer.translationPrefs.menuVisible),
            )
            frame.setTranslating(false)
        }
    }

    fun bind(page: ReaderPage) {
        bindGeneration++
        val generation = bindGeneration
        val boundPage = page
        pageViewJob?.cancel()
        pageViewJob = null
        loadJob?.cancel()
        loadJob = null
        frame.recycle()
        releaseHandoffBitmap()
        removeErrorLayout()
        progressIndicator.setProgress(0)
        progressContainer.isVisible = true
        lastShownImageName = null
        if (!holderScope.isActive) {
            holderScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
        this.page = page
        val bindFence = ReaderHolderBindFence(generation, boundPage)
        syncTranslateButtonState()
        pageViewJob = viewer.activity.viewModel.observePageView(boundPage)
            ?.onEach {
                bindFence.dispatchIfCurrent(bindGeneration, this.page) { refreshTranslation() }
            }
            ?.launchIn(holderScope)
        loadJob = holderScope.launch { loadPageAndProcessStatus() }
        refreshLayoutParams()
    }

    private fun refreshLayoutParams() {
        frame.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            if (!viewer.isContinuous) {
                bottomMargin = 15.dpToPx
            }

            val margin = Resources.getSystem().displayMetrics.widthPixels * (viewer.config.sidePadding / 100f)
            marginEnd = margin.toInt()
            marginStart = margin.toInt()
        }
    }

    override fun recycle() {
        loadJob?.cancel()
        loadJob = null
        pageViewJob?.cancel()
        pageViewJob = null

        holderScope.cancel()
        page = null
        lastShownImageName = null
        bindGeneration++
        releaseHandoffBitmap()

        removeErrorLayout()
        frame.recycle()
        progressIndicator.setProgress(0)
        progressContainer.isVisible = true
    }

    private suspend fun loadPageAndProcessStatus() {
        val page = page ?: return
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
                            progressIndicator.setProgress(value)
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
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    private fun setLoading() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    private fun setDownloading() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    private suspend fun setImage() {
        progressIndicator.setProgress(0)

        val myGeneration = bindGeneration
        val boundPage = page ?: return

        if (boundPage.translatedStream == null && showTranslations) {
            viewer.activity.viewModel.attachTranslatedStreamForPage(boundPage)
        }
        if (!boundPage.translationToggled) {
            boundPage.showTranslatedImage = showTranslations &&
                (boundPage.translatedStream != null || boundPage.translation?.shouldShowTranslationOverlay == true)
        }
        val streamFn = boundPage.stream ?: return
        frame.prepareTranslationImage(boundPage.showTranslatedImage)
        selectReaderTranslationOverlayBinding(boundPage.showTranslatedImage, boundPage.translation).let { overlay ->
            frame.setTranslationBlocks(overlay.blocks, overlay.pageWidth, overlay.pageHeight)
        }

        lastShownImageName = if (boundPage.showTranslatedImage) {
            boundPage.translation?.displayImageName(colorizationEnabled)
        } else {
            null
        }

        syncTranslateButtonState()

        if (boundPage.showTranslatedImage) {
            val handoffName = boundPage.translation?.displayImageName(colorizationEnabled)
            val handoff = handoffName?.let(viewer.activity.viewModel::pollColoredBitmapHandoff)
            if (handoff != null) {
                val previous = handoffBitmap
                handoffBitmap = handoff
                frame.setImage(
                    BitmapDrawable(context.resources, handoff),
                    imageConfig(),
                )
                syncTranslateButtonState()
                removeErrorLayout()
                previous?.let { if (!it.isRecycled) it.recycle() }
                return
            }
        }

        try {
            val (source, isAnimated) = withIOContext {
                val startNanos = System.nanoTime()
                val source = streamFn().use { process(Buffer().readFrom(it)) }
                val isAnimated = ImageUtil.isAnimatedAndSupported(source)
                val durationMs = (System.nanoTime() - startNanos) / 1_000_000.0
                TelemetryTrace.log(
                    domain = "viewer",
                    event = "page_stream_process",
                    "pageIndex" to boundPage.index,
                    "isAnimated" to isAnimated,
                    "durationMs" to String.format(Locale.US, "%.2f", durationMs),
                )
                Pair(source, isAnimated)
            }
            if (myGeneration != bindGeneration || !holderScope.isActive) return
            withUIContext {
                if (myGeneration != bindGeneration) return@withUIContext
                frame.setImage(
                    source,
                    isAnimated,
                    imageConfig(),
                )
                releaseHandoffBitmap()
                syncTranslateButtonState()
                removeErrorLayout()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (myGeneration != bindGeneration) return
            logcat(LogPriority.ERROR, e)
            TelemetryTrace.log(
                domain = "viewer",
                event = "page_stream_process_error",
                "pageIndex" to boundPage.index,
                "errorType" to e.javaClass.simpleName,
                "errorMessage" to (e.message ?: "none"),
            )
            withUIContext {
                if (myGeneration != bindGeneration) return@withUIContext
                setError(e)
            }
        }
    }

    fun refreshTranslation() {
        val currentPage = page ?: return
        val streamAvailable = currentPage.translatedStream != null
        val isBeingTranslated = isPageBeingTranslated()
        val newName = currentPage.translation?.displayImageName(colorizationEnabled)
        val hasDisplayImage = newName != null
        val isDisplayReady = currentPage.translation?.let {
            it.isColorizeOnlyComplete || it.isTranslationDisplayReady
        } == true

        val wantTranslated = if (currentPage.translationToggled) {
            currentPage.showTranslatedImage && (streamAvailable || hasDisplayImage)
        } else {
            showTranslations && (
                streamAvailable ||
                    hasDisplayImage ||
                    isDisplayReady ||
                    currentPage.translation?.shouldShowTranslationOverlay == true
                )
        }

        val alreadyShowingCorrectImage = if (wantTranslated) {
            if (newName != null) {
                currentPage.showTranslatedImage && newName == lastShownImageName
            } else {
                currentPage.showTranslatedImage && lastShownImageName == null
            }
        } else {
            !currentPage.showTranslatedImage && lastShownImageName == null
        }

        when {
            isBeingTranslated -> {
                syncTranslateButtonState()
                frame.setTranslating(true)
            }
            wantTranslated -> {
                if (alreadyShowingCorrectImage) {
                    syncTranslateButtonState()
                    frame.showTranslateButton(translationEnabled)
                    frame.setTranslating(false)
                } else {
                    currentPage.showTranslatedImage = true
                    syncTranslateButtonState()
                    frame.showTranslateButton(translationEnabled)
                    frame.setTranslating(false)
                    loadJob?.cancel()
                    loadJob = holderScope.launch { setImage() }
                }
            }
            else -> {
                if (alreadyShowingCorrectImage) {
                    syncTranslateButtonState()
                    frame.showTranslateButton(translationEnabled)
                    frame.setTranslating(false)
                } else {
                    currentPage.showTranslatedImage = false
                    syncTranslateButtonState()
                    frame.showTranslateButton(translationEnabled)
                    frame.setTranslating(false)
                    loadJob?.cancel()
                    loadJob = holderScope.launch { setImage() }
                }
            }
        }
        syncTranslateButtonState()

        val overlay = selectReaderTranslationOverlayBinding(currentPage.showTranslatedImage, currentPage.translation)
        frame.setTranslationBlocks(overlay.blocks, overlay.pageWidth, overlay.pageHeight)
    }

    fun onColorizationGateChanged() {
        val currentPage = page ?: return
        holderScope.launch {
            viewer.activity.viewModel.rebindTranslatedStreamForPref(currentPage)
            refreshTranslation()
        }
    }

    private fun setError(error: Throwable? = null) {
        progressContainer.isVisible = false
        frame.setTranslationDimmed(false)
        initErrorLayout(error)
    }

    private fun onImageDecoded() {
        progressContainer.isVisible = false
        removeErrorLayout()
    }

    private fun createProgressIndicator(): ReaderProgressIndicator {
        progressContainer = FrameLayout(context)
        frame.addView(progressContainer, MATCH_PARENT, parentHeight)

        val progress = ReaderProgressIndicator(
            context,
            // KMK -->
            seedColor = seedColor,
            // KMK <--
        ).apply {
            updateLayoutParams<FrameLayout.LayoutParams> {
                updateMargins(top = parentHeight / 4)
            }
        }
        progressContainer.addView(progress)
        return progress
    }

    private fun initErrorLayout(error: Throwable?): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), frame, true)
            errorLayout?.root?.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, (parentHeight * 0.8).toInt())
            errorLayout?.actionRetry?.setOnClickListener {
                page?.let { it.chapter.pageLoader?.retryPage(it) }
            }
        }

        val imageUrl = page?.imageUrl
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl != null) {
            if (imageUrl.startsWith("http", true)) {
                errorLayout?.actionOpenInWebView?.setOnClickListener {
                    val sourceId = viewer.activity.viewModel.manga?.source
                    val intent = WebViewActivity.newIntent(context, imageUrl, sourceId)
                    context.startActivity(intent)
                }
            }
        }

        errorLayout?.errorMessage?.text = with(context) { error?.formattedMessage }
            ?: context.stringResource(MR.strings.decode_image_error)

        return errorLayout!!
    }

    private fun removeErrorLayout() {
        errorLayout?.let {
            frame.removeView(it.root)
            errorLayout = null
        }
    }
}
