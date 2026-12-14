package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.graphics.PointF
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.LinearInterpolator
import androidx.annotation.ColorInt
import androidx.core.app.ActivityCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.WebtoonLayoutManager
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.JoystickScrollHelper
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation.NavigationRegion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import mihon.app.di.globalAppGraph
import tachiyomi.core.common.util.system.logcat
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Implementation of a [Viewer] to display pages with a [RecyclerView].
 */
class WebtoonViewer(
    val activity: ReaderActivity,
    val isContinuous: Boolean = true,
    private val tapByPage: Boolean = false,
    // KMK -->
    @param:ColorInt private val seedColor: Int? = null,
    private val readerPreferences: ReaderPreferences = globalAppGraph.readerPreferences,
    // KMK <--
) : Viewer {

    val downloadManager: DownloadManager by lazy { globalAppGraph.downloadManager }

    private val scope = MainScope()

    /**
     * Recycler view used by this viewer.
     */
    val recycler = WebtoonRecyclerView(activity)

    /**
     * Frame containing the recycler view.
     */
    private val frame = WebtoonFrame(activity)

    /**
     * Distance to scroll when the user taps on one side of the recycler view.
     */
    private val scrollDistance = activity.resources.displayMetrics.heightPixels * 3 / 4

    /**
     * Layout manager of the recycler view.
     */
    private val layoutManager = WebtoonLayoutManager(activity, scrollDistance)

    /**
     * Configuration used by this viewer, like allow taps, or crop image borders.
     */
    val config = WebtoonConfig(scope)

    val translationPrefs = WebtoonTranslationPrefs(this, scope)

    // KMK -->
    /** Accumulates fractional stick deltas so slow tilts are not truncated by [RecyclerView.scrollBy]. */
    private var joystickScrollRemainder = 0f
    private val joystickScroll = JoystickScrollHelper(
        scrollByPx = { dy ->
            joystickScrollRemainder += dy
            val step = joystickScrollRemainder.toInt()
            if (step != 0) {
                joystickScrollRemainder -= step
                recycler.scrollBy(0, step)
            }
        },
        maxSpeedPxPerSec = ::controllerMaxSpeedPxPerSec,
        isEnabled = { !activity.viewModel.state.value.menuVisible },
    )
    // KMK <--

    /**
     * Adapter of the recycler view.
     */
    private val adapter = WebtoonAdapter(
        this,
        // KMK -->
        seedColor = seedColor,
        // KMK <--
    )

    /**
     * Currently active item. It can be a chapter page or a chapter transition.
     */
    /* [EXH] private */
    var currentPage: Any? = null

    private val threshold: Int =
        // KMK -->
        readerPreferences
            // KMK <--
            .readerHideThreshold()
            .get()
            .threshold

    init {
        recycler.setItemViewCacheSize(RECYCLER_VIEW_CACHE_SIZE)
        recycler.isVisible = false // Don't let the recycler layout yet
        recycler.layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        recycler.isFocusable = false
        recycler.itemAnimator = null
        recycler.layoutManager = layoutManager
        recycler.adapter = adapter
        recycler.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    onScrolled()

                    if ((dy > threshold || dy < -threshold) && activity.viewModel.state.value.menuVisible) {
                        activity.hideMenu()
                    }

                    if (dy < 0) {
                        val firstIndex = layoutManager.findFirstVisibleItemPosition()
                        val firstItem = adapter.items.getOrNull(firstIndex)
                        if (firstItem is ChapterTransition.Prev && firstItem.to != null) {
                            activity.requestPreloadChapter(firstItem.to)
                        }
                    }

                    val lastIndex = layoutManager.findLastEndVisibleItemPosition()
                    val lastItem = adapter.items.getOrNull(lastIndex)
                    if (lastItem is ChapterTransition.Next && lastItem.to == null) {
                        activity.showMenu()
                    }
                }
            },
        )
        recycler.tapListener = { event ->
            val viewPosition = IntArray(2)
            recycler.getLocationOnScreen(viewPosition)
            val viewPositionRelativeToWindow = IntArray(2)
            recycler.getLocationInWindow(viewPositionRelativeToWindow)
            val pos = PointF(
                (event.rawX - viewPosition[0] + viewPositionRelativeToWindow[0]) / recycler.width,
                (event.rawY - viewPosition[1] + viewPositionRelativeToWindow[1]) / recycler.originalHeight,
            )
            when (config.navigator.getAction(pos)) {
                NavigationRegion.MENU -> activity.toggleMenu()
                NavigationRegion.NEXT, NavigationRegion.RIGHT -> scrollDown()
                NavigationRegion.PREV, NavigationRegion.LEFT -> scrollUp()
            }
        }
        recycler.longTapListener = f@{ event ->
            if (activity.viewModel.state.value.menuVisible || config.longTapEnabled) {
                val child = recycler.findChildViewUnder(event.x, event.y)
                if (child != null) {
                    val position = recycler.getChildAdapterPosition(child)
                    val item = adapter.items.getOrNull(position)
                    if (item is ReaderPage) {
                        activity.onPageLongTap(item)
                        return@f true
                    }
                }
            }
            false
        }

        config.imagePropertyChangedListener = {
            refreshAdapter()
        }

        config.themeChangedListener = {
            ActivityCompat.recreate(activity)
        }

        config.doubleTapZoomChangedListener = {
            frame.doubleTapZoom = it
        }

        // KMK -->
        config.pinchToZoomChangedListener = {
            frame.pinchToZoom = it
        }

        config.webtoonScaleTypeChangedListener = f@{ scaleType ->
            if (!isContinuous && !readerPreferences.longStripGapSmartScale().get()) return@f

            recycler.post {
                recycler.doOnLayout doOnLayout@{
                    val currentWidth = recycler.width
                    val currentHeight = recycler.originalHeight
                    if (currentWidth <= 0 || currentHeight <= 0) return@doOnLayout

                    if (scaleType == ReaderPreferences.WebtoonScaleType.FIT) {
                        recycler.scaleTo(1f)
                        return@doOnLayout
                    }

                    val desiredRatio = scaleType.ratio
                    val screenRatio = currentWidth.toFloat() / currentHeight
                    val desiredWidth = currentHeight * desiredRatio
                    val desiredScale = desiredWidth / currentWidth

                    if (screenRatio > desiredRatio) {
                        recycler.scaleTo(desiredScale)
                    } else {
                        recycler.scaleTo(1f)
                    }
                }
            }
        }
        // KMK <--

        config.zoomPropertyChangedListener = {
            frame.zoomOutDisabled = it
        }

        config.navigationModeChangedListener = {
            val showOnStart = config.navigationOverlayOnStart || config.forceNavigationOverlay
            activity.binding.navigationOverlay.setNavigation(config.navigator, showOnStart)
        }

        frame.layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        frame.addView(recycler)
    }

    private fun checkAllowPreload(page: ReaderPage?): Boolean {
        // Page is transition page - preload allowed
        page ?: return true

        // Initial opening - preload allowed
        currentPage ?: return true

        val nextItem = adapter.items.getOrNull(adapter.items.size - 1)
        val nextChapter = (nextItem as? ChapterTransition.Next)?.to ?: (nextItem as? ReaderPage)?.chapter

        // Allow preload for
        // 1. Going between pages of same chapter
        // 2. Next chapter page
        return when (page.chapter) {
            (currentPage as? ReaderPage)?.chapter -> true
            nextChapter -> true
            else -> false
        }
    }

    /**
     * Returns the view this viewer uses.
     */
    override fun getView(): View {
        return frame
    }

    /**
     * Destroys this viewer. Called when leaving the reader or swapping viewers.
     */
    override fun destroy() {
        // KMK -->
        joystickScroll.stop()
        joystickScrollRemainder = 0f
        // KMK <--
        super.destroy()
        scope.cancel()
    }

    /**
     * Called from the RecyclerView listener when a [page] is marked as active. It notifies the
     * activity of the change and requests the preload of the next chapter if this is the last page.
     */
    private fun onPageSelected(page: ReaderPage, allowPreload: Boolean) {
        val pages = page.chapter.pages ?: return
        logcat { "onPageSelected: ${page.number}/${pages.size}" }
        activity.onPageSelected(page)

        // Preload next chapter once we're within the last 5 pages of the current chapter
        val inPreloadRange = pages.size - page.number < 5
        if (inPreloadRange && allowPreload && page.chapter == adapter.currentChapter) {
            logcat { "Request preload next chapter because we're at page ${page.number} of ${pages.size}" }
            val nextItem = adapter.items.getOrNull(adapter.items.size - 1)
            val transitionChapter = (nextItem as? ChapterTransition.Next)?.to ?: (nextItem as?ReaderPage)?.chapter
            if (transitionChapter != null) {
                logcat { "Requesting to preload chapter ${transitionChapter.chapter.chapter_number}" }
                activity.requestPreloadChapter(transitionChapter)
            }
        }
    }

    /**
     * Called from the RecyclerView listener when a [transition] is marked as active. It request the
     * preload of the destination chapter of the transition.
     */
    private fun onTransitionSelected(transition: ChapterTransition) {
        logcat { "onTransitionSelected: $transition" }
        val toChapter = transition.to
        if (toChapter != null) {
            logcat { "Request preload destination chapter because we're on the transition" }
            activity.requestPreloadChapter(toChapter)
        }
    }

    /**
     * Tells this viewer to set the given [chapters] as active.
     */
    override fun setChapters(chapters: ViewerChapters) {
        val forceTransition = config.alwaysShowChapterTransition || currentPage is ChapterTransition
        adapter.setChapters(chapters, forceTransition)

        if (recycler.isGone) {
            logcat { "Recycler first layout" }
            val pages = chapters.currChapter.pages ?: return
            moveToPage(pages[min(chapters.currChapter.requestedPage, pages.lastIndex)])
            recycler.isVisible = true
        }
    }

    /**
     * Tells this viewer to move to the given [page].
     */
    override fun moveToPage(page: ReaderPage) {
        val position = adapter.items.indexOf(page)
        if (position != -1) {
            layoutManager.scrollToPositionWithOffset(position, 0)
            if (layoutManager.findLastEndVisibleItemPosition() == -1) {
                onScrolled(pos = position)
            }
        } else {
            logcat { "Page $page not found in adapter" }
        }
    }

    fun onScrolled(pos: Int? = null) {
        // A page too tall for the decoder was replaced by its segments after this viewer built its
        // item list, so the position below has to be resolved against the rebuilt one.
        val reconciled = syncPageList()
        // An explicit position is an index into the list the rebuild just replaced, so it only
        // survives when nothing changed.
        val position = if (reconciled || pos == null) layoutManager.findLastEndVisibleItemPosition() else pos
        val item = adapter.items.getOrNull(position)
        val allowPreload = checkAllowPreload(item as? ReaderPage)
        if (item != null && currentPage != item) {
            currentPage = item
            when (item) {
                is ReaderPage -> onPageSelected(item, allowPreload)
                is ChapterTransition -> onTransitionSelected(item)
            }
        }
    }

    /**
     * Rebuilds the item list if the chapter's page list was replaced underneath us, and drops
     * [currentPage] when it is the page the split removed.
     *
     * Clearing it matters because [onScrolled] only reports an item it has not reported before: left
     * in place, the page that has taken its slot would be skipped and the progress display would
     * keep naming a page the chapter no longer lists.
     *
     * Returns true when the list changed, so an explicit position can be discarded.
     */
    private fun syncPageList(): Boolean {
        val chapter = adapter.currentChapter ?: return false
        if (!adapter.syncPageList(chapter)) return false
        if ((currentPage as? ReaderPage)?.supersededBySplit == true) {
            // KMK --> The split removed the page on screen and put its segments in that slot. The
            // anchor the recycler keeps across the diff is whatever it happened to preserve - on a
            // long strip that was somewhere inside the replacement's segments, which read as
            // "opening a chapter landed me in the middle of a page". A parent page never rendered:
            // it was too tall to decode, the reader saw a spinner, so its place is the top - the
            // first segment - and going there explicitly is what the pager's re-anchor already
            // does by index. KMK <--
            val superseded = currentPage as ReaderPage
            currentPage = null
            adapter.items.filterIsInstance<ReaderPage>()
                .firstOrNull { it.splitSourcePage === superseded }
                ?.let(::moveToPage)
        }
        return true
    }

    /**
     * Rebuilds the item list once a page reaches [Page.State.Ready], if that load split it.
     *
     * The loader cuts a too-tall image as it finishes loading, which lengthens the chapter's page
     * list while the recycler still holds the shorter one. Scroll callbacks do not cover that on
     * their own - the items beyond the split are simply not there to scroll to.
     *
     * The version compare is the only guard, and it is the one that terminates: this fires for the
     * page the split replaced, whose load did the cutting, and stops firing once the rebuilt list
     * has caught up. Gating on the page instead would skip exactly the page that needs rebuilding.
     *
     * Posted rather than called inline, because the caller is a holder mid-decode and the rebuild
     * rebinds holders - including the one that asked.
     */
    internal fun onPageReady(page: ReaderPage) {
        val chapter = adapter.currentChapter ?: return
        // A page of an adjacent chapter finishing its load says nothing about this chapter's list,
        // and it is not the current chapter the adapter would rebuild from either.
        if (page.chapter !== chapter) return
        if (chapter.pageListVersion == adapter.currentPageListVersion) return
        recycler.post { onScrolled() }
    }

    /**
     * Scrolls up by [scrollDistance].
     */
    private fun scrollUp() {
        if (config.usePageTransitions) {
            recycler.smoothScrollBy(0, -scrollDistance)
        } else {
            recycler.scrollBy(0, -scrollDistance)
        }
    }

    /**
     * Scrolls one screen over a period of time
     */
    fun linearScroll(duration: Duration) {
        recycler.smoothScrollBy(
            0,
            activity.resources.displayMetrics.heightPixels,
            LinearInterpolator(),
            duration.inWholeMilliseconds.toInt(),
        )
    }

    override val isVertical: Boolean = true

    override fun moveToNext() {
        if (readerPreferences.smoothAutoScroll().get()) {
            linearScroll(readerPreferences.autoscrollInterval().get().toDouble().seconds)
        } else {
            scrollDown()
        }
    }

    override fun retryTranslation() {
        val page = currentReaderPage ?: return
        activity.viewModel.translateSinglePage(page)
    }

    override fun refreshTranslationPages(pages: Set<ReaderPage>) {
        if (pages.isEmpty()) return
        val changedPositions = pages.mapNotNullTo(HashSet()) { page ->
            val idx = adapter.items.indexOf(page)
            if (idx == -1) null else idx
        }
        for (i in 0 until recycler.childCount) {
            val child = recycler.getChildAt(i) ?: continue
            val holder = recycler.getChildViewHolder(child)
            if (holder is WebtoonPageHolder && holder.bindingAdapterPosition in changedPositions) {
                holder.refreshTranslation()
            }
        }
    }

    override val currentReaderPage: ReaderPage?
        get() = currentPage as? ReaderPage

    /**
     * Scrolls down by [scrollDistance].
     */
    /* [EXH] private */
    fun scrollDown() {
        // SY -->
        if (!isContinuous && tapByPage) {
            val currentPage = currentPage
            if (currentPage is ReaderPage) {
                val position = adapter.items.indexOf(currentPage)
                val nextItem = adapter.items.getOrNull(position + 1)
                if (nextItem is ReaderPage) {
                    if (config.usePageTransitions) {
                        recycler.smoothScrollToPosition(position + 1)
                    } else {
                        recycler.scrollToPosition(position + 1)
                    }
                    return
                }
            }
        }
        scrollDownBy()
    }

    private fun scrollDownBy() {
        // SY <--
        if (config.usePageTransitions) {
            recycler.smoothScrollBy(0, scrollDistance)
        } else {
            recycler.scrollBy(0, scrollDistance)
        }
    }

    /**
     * Called from the containing activity when a key [event] is received. It should return true
     * if the event was handled, false otherwise.
     */
    override fun handleKeyEvent(event: KeyEvent): Boolean {
        val isUp = event.action == KeyEvent.ACTION_UP

        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (!config.volumeKeysEnabled || activity.viewModel.state.value.menuVisible) {
                    return false
                } else if (isUp) {
                    if (!config.volumeKeysInverted) scrollDown() else scrollUp()
                }
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (!config.volumeKeysEnabled || activity.viewModel.state.value.menuVisible) {
                    return false
                } else if (isUp) {
                    if (!config.volumeKeysInverted) scrollUp() else scrollDown()
                }
            }
            KeyEvent.KEYCODE_MENU -> if (isUp) activity.toggleMenu()

            // KMK --> Stick-emulated / held D-pad: continuous scroll. Page keys stay discrete.
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            -> return joystickScroll.onDpadKeyEvent(event)

            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_PAGE_UP,
            -> if (isUp) scrollUp()

            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_PAGE_DOWN,
            -> if (isUp) scrollDown()
            // KMK <--
            else -> return false
        }
        return true
    }

    /**
     * Called from the containing activity when a generic motion [event] is received. It should
     * return true if the event was handled, false otherwise.
     */
    override fun handleGenericMotionEvent(event: MotionEvent): Boolean {
        // KMK -->
        return joystickScroll.onGenericMotionEvent(event)
        // KMK <--
    }

    // KMK -->
    private fun controllerMaxSpeedPxPerSec(): Float {
        val speed = readerPreferences.controllerScrollSpeed().get()
            .coerceIn(
                ReaderPreferences.CONTROLLER_SCROLL_SPEED_MIN,
                ReaderPreferences.CONTROLLER_SCROLL_SPEED_MAX,
            )
        val viewport = activity.resources.displayMetrics.heightPixels.toFloat()
        return speed * viewport / ReaderPreferences.CONTROLLER_SCROLL_SPEED_DEFAULT
    }
    // KMK <--

    /**
     * Notifies adapter of changes around the current page to trigger a relayout in the recycler.
     * Used when an image configuration is changed.
     */
    private fun refreshAdapter() {
        val position = layoutManager.findLastEndVisibleItemPosition()
        adapter.refresh()
        adapter.notifyItemRangeChanged(
            max(0, position - 3),
            min(position + 3, adapter.itemCount - 1),
        )
    }
}

// Double the cache size to reduce rebinds/recycles incurred by the extra layout space on scroll direction changes
private const val RECYCLER_VIEW_CACHE_SIZE = 4

class WebtoonTranslationPrefs(
    private val viewer: WebtoonViewer,
    private val scope: CoroutineScope,
) {
    private val readerPrefs = globalAppGraph.readerPreferences
    private val translationPrefs = globalAppGraph.translationPreferences

    @Volatile
    var showTranslations: Boolean = readerPrefs.showTranslations().get()
        private set

    @Volatile
    var translationEnabled: Boolean = translationPrefs.translationEnabled().get()
        private set

    @Volatile
    var menuVisible: Boolean = viewer.activity.viewModel.state.value.menuVisible
        private set

    @Volatile
    var translateButtonWithControls: Boolean = translationPrefs.translateButtonWithControls().get()
        private set

    @Volatile
    var colorizationEnabled: Boolean = translationPrefs.translationColorizationEnabled().get()
        private set

    init {
        readerPrefs.showTranslations().changes()
            .onEach {
                showTranslations = it
                refreshVisibleHolders()
            }
            .launchIn(scope)

        translationPrefs.translationEnabled().changes()
            .onEach {
                translationEnabled = it
                refreshVisibleHolders()
            }
            .launchIn(scope)

        translationPrefs.translateButtonWithControls().changes()
            .onEach {
                translateButtonWithControls = it
                refreshVisibleHolders()
            }
            .launchIn(scope)

        translationPrefs.translationColorizationEnabled().changes()
            .onEach {
                colorizationEnabled = it
                rebindVisibleHolders()
            }
            .launchIn(scope)

        viewer.activity.viewModel.state
            .map { it.menuVisible }
            .distinctUntilChanged()
            .onEach {
                menuVisible = it
                refreshVisibleHolders()
            }
            .launchIn(scope)
    }

    private fun refreshVisibleHolders() {
        val recycler = viewer.recycler
        for (i in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(i))
            if (holder is WebtoonPageHolder) {
                holder.refreshTranslation()
            }
        }
    }

    private fun rebindVisibleHolders() {
        val recycler = viewer.recycler
        for (i in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(i))
            if (holder is WebtoonPageHolder) {
                holder.onColorizationGateChanged()
            }
        }
    }
}
