package eu.kanade.tachiyomi.ui.reader.viewer

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.annotation.AttrRes
import androidx.annotation.CallSuper
import androidx.annotation.StyleRes
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.os.postDelayed
import androidx.core.view.isVisible
import coil3.BitmapImage
import coil3.asDrawable
import coil3.dispose
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.size.Precision
import coil3.size.ViewSizeResolver
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.EASE_IN_OUT_QUAD
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.EASE_OUT_QUAD
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE
import com.github.chrisbanes.photoview.PhotoView
import eu.kanade.tachiyomi.data.coil.cropBorders
import eu.kanade.tachiyomi.data.coil.customDecoder
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences.LandscapeZoomScaleType
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonSubsamplingImageView
import eu.kanade.tachiyomi.util.system.animatorDurationScale
import eu.kanade.tachiyomi.util.view.isVisibleOnScreen
import mihon.app.di.globalAppGraph
import okio.BufferedSource
import tachiyomi.core.common.util.system.ImageUtil

/**
 * Identity fence shared by delayed reader callbacks. Generation protects a
 * recycled holder; identity protects a replaced view within the same holder
 * generation.
 */
internal data class ReaderImageCallbackFence<T : Any>(
    val generation: Long,
    val view: T,
) {
    fun isCurrent(currentGeneration: Long, currentView: T?): Boolean =
        generation == currentGeneration && view === currentView

    fun dispatchIfCurrent(currentGeneration: Long, currentView: T?, action: () -> Unit): Boolean {
        if (!isCurrent(currentGeneration, currentView)) return false
        action()
        return true
    }
}

/**
 * A wrapper view for showing page image.
 *
 * Animated image will be drawn by [PhotoView] while [SubsamplingScaleImageView] will take non-animated image.
 *
 * @param isWebtoon if true, [WebtoonSubsamplingImageView] will be used instead of [SubsamplingScaleImageView]
 * and [AppCompatImageView] will be used instead of [PhotoView]
 */
open class ReaderPageImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttrs: Int = 0,
    @StyleRes defStyleRes: Int = 0,
    private val isWebtoon: Boolean = false,
) : FrameLayout(context, attrs, defStyleAttrs, defStyleRes) {

    private val alwaysDecodeLongStripWithSSIV by lazy {
        globalAppGraph.basePreferences.alwaysDecodeLongStripWithSSIV().get()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        relayoutTranslateButton()
    }

    override fun onDetachedFromWindow() {
        cancelLandscapeZoom()
        super.onDetachedFromWindow()
        imageGeneration++
        pageView?.animate()?.cancel()
        pageView?.alpha = 1.0f
        previousPageView?.animate()?.cancel()
        previousPageView?.let(::removeAndRecyclePageView)
        previousPageView = null
        crossfadePending = false
        clearTranslationDimScrim()
    }

    // AT --> Exposed for TranslationOverlayView coordinate projection
    var pageView: View? = null
    // AT <--

    private var config: Config? = null

    var onImageLoaded: (() -> Unit)? = null
    var onImageLoadError: ((Throwable?) -> Unit)? = null
    var onScaleChanged: ((newScale: Float) -> Unit)? = null
    var onCenterChanged: ((newCenter: PointF) -> Unit)? = null
    var onViewClicked: (() -> Unit)? = null

    // AT --> Per-page translate / cancel button callbacks
    var onTranslateClicked: (() -> Unit)? = null
    var onCancelTranslateClicked: (() -> Unit)? = null
    private var translateButtonShowingCancel = false
    // AT <--

    /**
     * For automatic background. Will be set as background color when [onImageLoaded] is called.
     */
    var pageBackground: Drawable? = null

    @CallSuper
    open fun onImageLoaded() {
        onImageLoaded?.invoke()
        background = pageBackground
        finishImageTransition()
        translationImageReady = translationImageSelected
        val hasTier1Blocks = !translationImageSelected && pendingTranslationBlocks.isNotEmpty()
        if (!translationImageSelected && !hasTier1Blocks) {
            translationOverlay?.isVisible = false
        }
        relayoutTranslateButton()
        if ((translationImageReady || hasTier1Blocks) && pendingTranslationBlocks.isNotEmpty()) {
            val imageView = pageView as? SubsamplingScaleImageView
            if (imageView != null) {
                ensureTranslationOverlay()
                translationOverlay?.isVisible = true
                translationOverlay?.bind(
                    imageView,
                    pendingTranslationBlocks,
                    pendingPageWidth,
                    pendingPageHeight,
                )
            }
        }
        translationOverlay?.onImageTransformChanged()
    }

    @CallSuper
    open fun onImageLoadError(error: Throwable? = null) {
        cancelLandscapeZoom()
        restorePreviousImageAfterLoadError()
        translationImageReady = false
        pendingTranslationBlocks = emptyList()
        pendingPageWidth = 0
        pendingPageHeight = 0
        translationOverlay?.bind(null, emptyList(), 0, 0)
        translationOverlay?.isVisible = false
        onImageLoadError?.invoke(error)
    }

    private fun finishImageTransition() {
        val oldView = previousPageView ?: run {
            pageView?.alpha = 1f
            return
        }
        val newView = pageView ?: return
        val transitionGeneration = imageGeneration
        val transitionFence = ReaderImageCallbackFence(transitionGeneration, oldView)
        crossfadePending = false
        newView.alpha = 0f
        newView.animate()
            .alpha(1f)
            .setDuration(TRANSLATION_CROSSFADE_DURATION_MS)
            .withEndAction {
                transitionFence.dispatchIfCurrent(imageGeneration, previousPageView) {
                    removeAndRecyclePageView(oldView)
                    previousPageView = null
                }
            }
            .start()
    }

    private fun restorePreviousImageAfterLoadError() {
        val newView = pageView
        val oldView = previousPageView ?: return
        newView?.animate()?.cancel()
        newView?.let(::removeAndRecyclePageView)
        pageView = oldView
        previousPageView = null
        pageView?.alpha = 1f
        crossfadePending = false
        restoreOverlayOrder()
    }

    private fun cancelLandscapeZoom() {
        landscapeZoomRunnable?.let { runnable ->
            landscapeZoomHandler?.removeCallbacks(runnable)
        }
        landscapeZoomRunnable = null
        landscapeZoomHandler = null
    }

    @CallSuper
    open fun onScaleChanged(newScale: Float) {
        onScaleChanged?.invoke(newScale)
        relayoutTranslateButton()
        translationOverlay?.onImageTransformChanged()
    }

    @CallSuper
    open fun onCenterChanged(newCenter: PointF?) {
        if (newCenter != null) onCenterChanged?.invoke(newCenter)
        relayoutTranslateButton()
        translationOverlay?.onImageTransformChanged()
    }

    @CallSuper
    open fun onViewClicked() {
        onViewClicked?.invoke()
    }

    fun isPageZoomed(): Boolean = when (val view = pageView) {
        is SubsamplingScaleImageView -> view.isReady && view.scale > view.minScale * ZOOMED_THRESHOLD
        is PhotoView -> view.scale > ZOOMED_THRESHOLD
        else -> false
    }

    fun animateZoomReset() {
        when (val view = pageView) {
            is SubsamplingScaleImageView -> {
                if (!view.isReady) return
                val center = view.center ?: return
                view.animateScaleAndCenter(view.minScale, center)?.start()
            }
            is PhotoView -> view.setScale(1f, view.width / 2f, view.height / 2f, true)
            else -> Unit
        }
    }

    // AT --> Translation overlay, dim scrim, and per-page translate button
    private var translationDimScrim: View? = null
    private var translateButton: AppCompatImageView? = null
    private var translationOverlay: TranslationOverlayView? = null
    private var translationImageSelected = false
    private var translationImageReady = false

    private var pendingTranslationBlocks: List<eu.kanade.translation.model.TranslationBlockView> = emptyList()
    private var pendingPageWidth = 0
    private var pendingPageHeight = 0

    private var previousPageView: View? = null
    private var imageGeneration: Long = 0L
    private var crossfadePending = false
    private var landscapeZoomRunnable: Runnable? = null
    private var landscapeZoomHandler: android.os.Handler? = null

    private fun ensureTranslationOverlay() {
        if (translationOverlay != null) return
        translationOverlay = TranslationOverlayView(context).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }
        addView(translationOverlay)
        restoreOverlayOrder()
    }

    fun prepareTranslationImage(selected: Boolean) {
        if (translationImageSelected == selected) return
        translationImageSelected = selected
        translationImageReady = false
        translationOverlay?.isVisible = false
        if (!selected) {
            translationOverlay?.clear()
        }
    }

    fun setTranslationBlocks(
        blocks: List<eu.kanade.translation.model.TranslationBlockView>,
        pageWidth: Int,
        pageHeight: Int,
    ) {
        pendingTranslationBlocks = blocks
        pendingPageWidth = pageWidth
        pendingPageHeight = pageHeight
        val imageView = pageView as? SubsamplingScaleImageView
        if (blocks.isNotEmpty() && imageView != null) {
            ensureTranslationOverlay()
            translationOverlay?.isVisible = true
            translationOverlay?.bind(imageView, blocks, pageWidth, pageHeight)
        } else {
            translationOverlay?.isVisible = false
            translationOverlay?.clear()
        }
    }

    private fun ensureTranslateButton() {
        if (translateButton != null) return
        val btn = AppCompatImageView(context).apply {
            setImageResource(eu.kanade.tachiyomi.R.drawable.ic_translate_circle)
            imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            val p = (5 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)

            val mask = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(android.graphics.Color.WHITE)
            }
            val content = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0x33000000.toInt())
            }
            val rippleColor = android.content.res.ColorStateList.valueOf(0x33FFFFFF.toInt())
            background = android.graphics.drawable.RippleDrawable(rippleColor, content, mask)

            isClickable = true
            isFocusable = true
            val btnSize = (32 * resources.displayMetrics.density).toInt()
            layoutParams = FrameLayout.LayoutParams(btnSize, btnSize).apply {
                gravity = Gravity.TOP or Gravity.START
                val margin = (8 * resources.displayMetrics.density).toInt()
                setMargins(margin, margin, 0, 0)
            }
            setOnClickListener { onTranslateClicked?.invoke() }
        }
        addView(btn)
        btn.bringToFront()
        translateButton = btn
        relayoutTranslateButton()
    }

    fun showTranslateButton(visible: Boolean) {
        if (visible) {
            val wasCreated = translateButton == null
            ensureTranslateButton()
            if (wasCreated || translateButton?.visibility != View.VISIBLE) {
                translateButton?.apply {
                    bringToFront()
                    visibility = View.VISIBLE
                }
            }
            lastButtonApplied = false
            relayoutTranslateButton()
            (translateButtonGhosted ?: false).let(::applyGhostAlpha)
        } else {
            translateButton?.visibility = View.GONE
            translateButtonTouchDelegate?.let {
                translateButtonTouchDelegate = null
                touchDelegate = null
            }
        }
    }

    fun setTranslationGhost(ghosted: Boolean) {
        if (translateButtonGhosted == ghosted) return
        translateButtonGhosted = ghosted
        if (translateButton == null && !ghosted) return
        ensureTranslateButton()
        applyGhostAlpha(ghosted)
    }

    private fun applyGhostAlpha(ghosted: Boolean) {
        val btn = translateButton ?: return
        val target = if (ghosted) GHOST_ALPHA else FULL_ALPHA
        btn.animate().cancel()
        if (context.animatorDurationScale > 0f) {
            btn.animate().alpha(target).setDuration(BUTTON_FADE_MS).setStartDelay(0L).start()
        } else {
            btn.alpha = target
        }
    }

    private fun computeImageRect(): RectF? {
        val pv = pageView ?: return null
        if (isWebtoon) {
            return RectF(0f, 0f, width.toFloat(), height.toFloat())
        }
        return when (pv) {
            is SubsamplingScaleImageView -> {
                if (!pv.isReady) return null
                val sWidth = pv.sWidth
                val sHeight = pv.sHeight
                if (sWidth <= 0 || sHeight <= 0) return null
                val topLeft = pv.sourceToViewCoord(0f, 0f) ?: return null
                val bottomRight = pv.sourceToViewCoord(sWidth.toFloat(), sHeight.toFloat()) ?: return null
                RectF(
                    minOf(topLeft.x, bottomRight.x),
                    minOf(topLeft.y, bottomRight.y),
                    maxOf(topLeft.x, bottomRight.x),
                    maxOf(topLeft.y, bottomRight.y),
                )
            }
            is PhotoView -> pv.displayRect?.takeIf { !it.isEmpty }
            is AppCompatImageView -> computeImageViewDrawableRect(pv)
            else -> null
        }
    }

    private fun computeImageViewDrawableRect(imageView: AppCompatImageView): RectF? {
        val drawable = imageView.drawable ?: return null
        val m = imageView.imageMatrix
        m.getValues(imageMatrixValues)
        val bounds = tempDrawableBounds
        drawable.copyBounds(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) return null
        val scaleX = imageMatrixValues[android.graphics.Matrix.MSCALE_X]
        val scaleY = imageMatrixValues[android.graphics.Matrix.MSCALE_Y]
        val transX = imageMatrixValues[android.graphics.Matrix.MTRANS_X]
        val transY = imageMatrixValues[android.graphics.Matrix.MTRANS_Y]
        if (scaleX == 0f || scaleY == 0f) return null
        val left = bounds.left * scaleX + transX + imageView.paddingLeft
        val top = bounds.top * scaleY + transY + imageView.paddingTop
        return RectF(left, top, left + bounds.width() * scaleX, top + bounds.height() * scaleY)
    }

    private val imageMatrixValues = FloatArray(9)
    private val tempDrawableBounds = android.graphics.Rect()

    fun relayoutTranslateButton() {
        val btn = translateButton ?: return
        val lp = btn.layoutParams as? FrameLayout.LayoutParams ?: return
        val density = resources.displayMetrics.density
        val inset = (8 * density).toInt()
        val rect = computeImageRect()
        if (rect == null) {
            val targetLeft = inset
            val targetTop = inset
            if (applyButtonMarginsIfChanged(lp, targetLeft, targetTop)) {
                lastButtonLeft = targetLeft
                lastButtonTop = targetTop
            }
            return
        }
        val targetLeft = rect.left.toInt().coerceIn(0, (width - btn.width).coerceAtLeast(0)) + inset
        val targetTop = rect.top.toInt().coerceIn(0, (height - btn.height).coerceAtLeast(0)) + inset
        if (applyButtonMarginsIfChanged(lp, targetLeft, targetTop)) {
            lastButtonLeft = targetLeft
            lastButtonTop = targetTop
        }
    }

    private fun applyButtonMarginsIfChanged(
        lp: FrameLayout.LayoutParams,
        targetLeft: Int,
        targetTop: Int,
    ): Boolean {
        if (targetLeft == lastButtonLeft && targetTop == lastButtonTop && lastButtonApplied) {
            return false
        }
        lp.gravity = Gravity.TOP or Gravity.START
        lp.setMargins(targetLeft, targetTop, 0, 0)
        translateButton?.layoutParams = lp
        lastButtonApplied = true
        updateTranslateButtonTouchDelegate(targetLeft, targetTop)
        return true
    }

    private fun updateTranslateButtonTouchDelegate(
        targetLeft: Int,
        targetTop: Int,
    ) {
        val btn = translateButton ?: return
        if (btn.visibility != View.VISIBLE) {
            if (translateButtonTouchDelegate != null) {
                translateButtonTouchDelegate = null
                touchDelegate = null
            }
            return
        }
        val density = resources.displayMetrics.density
        val hitSize = (TOUCH_TARGET_DP * density).toInt()
        translateButtonHitBounds.set(targetLeft, targetTop, targetLeft + hitSize, targetTop + hitSize)
        translateButtonHitBounds.intersect(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
        val delegate = if (translateButtonHitBounds.isEmpty) {
            null
        } else {
            android.view.TouchDelegate(translateButtonHitBounds, btn)
        }
        if (delegate != translateButtonTouchDelegate) {
            translateButtonTouchDelegate = delegate
            touchDelegate = delegate
        }
    }

    private var lastButtonLeft: Int = Int.MIN_VALUE
    private var lastButtonTop: Int = Int.MIN_VALUE
    private var lastButtonApplied: Boolean = false
    private var translateButtonTouchDelegate: android.view.TouchDelegate? = null
    private val translateButtonHitBounds = android.graphics.Rect()
    private var translateButtonGhosted: Boolean? = null

    private fun ensureDimScrim() {
        if (translationDimScrim != null) return
        translationDimScrim = View(context).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            alpha = 0f
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }
        addView(translationDimScrim)
        restoreOverlayOrder()
    }

    private fun restoreOverlayOrder() {
        translationDimScrim?.bringToFront()
        translationOverlay?.bringToFront()
        translateButton?.bringToFront()
    }

    fun setTranslating(running: Boolean) {
        if (translateButton == null && running) ensureTranslateButton()
        val btn = translateButton ?: return
        if (running == translateButtonShowingCancel) return
        translateButtonShowingCancel = running
        if (running) {
            btn.setImageResource(eu.kanade.tachiyomi.R.drawable.ic_close_24dp)
            btn.setOnClickListener { onCancelTranslateClicked?.invoke() }
        } else {
            btn.setImageResource(eu.kanade.tachiyomi.R.drawable.ic_translate_circle)
            btn.setOnClickListener { onTranslateClicked?.invoke() }
        }
    }

    private var translationDimApplied: Boolean = false

    fun setTranslationDimmed(dimmed: Boolean) {
        if (dimmed == translationDimApplied) return
        translationDimApplied = dimmed
        translationDimScrim?.animate()?.cancel()
        if (dimmed) {
            ensureDimScrim()
            translationDimScrim?.isVisible = true
            translationDimScrim?.animate()?.alpha(DIM_SCRIM_ALPHA)?.setDuration(DIM_FADE_MS)?.setStartDelay(0L)?.start()
        } else {
            translationDimScrim?.animate()?.alpha(0f)?.setDuration(DIM_FADE_MS)?.withEndAction {
                translationDimScrim?.isVisible = false
            }?.start()
        }
    }

    private fun clearTranslationDimScrim() {
        translationDimScrim?.animate()?.cancel()
        translationDimScrim?.alpha = 0f
        translationDimScrim?.isVisible = false
        translationDimApplied = false
    }
    // AT <--

    open fun onPageSelected(forward: Boolean) {
        val selectedView = pageView as? SubsamplingScaleImageView ?: return
        val callbackFence = ReaderImageCallbackFence(imageGeneration, selectedView)
        if (selectedView.isReady) {
            selectedView.landscapeZoom(forward)
        } else {
            selectedView.setOnImageEventListener(
                object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                    override fun onReady() {
                        callbackFence.dispatchIfCurrent(imageGeneration, pageView as? SubsamplingScaleImageView) {
                            selectedView.setupZoom(this@ReaderPageImageView.config)
                            selectedView.landscapeZoom(forward)
                            this@ReaderPageImageView.onImageLoaded()
                        }
                    }

                    override fun onImageLoadError(e: Exception) {
                        callbackFence.dispatchIfCurrent(imageGeneration, pageView as? SubsamplingScaleImageView) {
                            this@ReaderPageImageView.onImageLoadError(e)
                        }
                    }
                },
            )
        }
    }

    private fun SubsamplingScaleImageView.landscapeZoom(forward: Boolean) {
        cancelLandscapeZoom()
        val config = config
        if (config != null &&
            config.landscapeZoom &&
            config.minimumScaleType == SCALE_TYPE_CENTER_INSIDE &&
            sWidth > sHeight &&
            scale == minScale
        ) {
            val h = handler ?: return
            val runnable = h.postDelayed(500) {
                val point = when (config.zoomStartPosition) {
                    ZoomStartPosition.LEFT -> if (forward) PointF(0F, 0F) else PointF(sWidth.toFloat(), 0F)
                    ZoomStartPosition.RIGHT -> if (forward) PointF(sWidth.toFloat(), 0F) else PointF(0F, 0F)
                    ZoomStartPosition.CENTER -> center
                }

                val targetScale = when (config.landscapeZoomScaleType) {
                    LandscapeZoomScaleType.DOUBLE -> scale * 2
                    else -> height.toFloat() / sHeight.toFloat()
                }
                (animateScaleAndCenter(targetScale, point) ?: return@postDelayed)
                    .withDuration(500)
                    .withEasing(EASE_IN_OUT_QUAD)
                    .withInterruptible(true)
                    .start()
            }
            landscapeZoomHandler = h
            landscapeZoomRunnable = runnable
        }
    }

    fun setImage(drawable: Drawable, config: Config) {
        beginImageTransition()
        translationImageReady = false
        translationOverlay?.isVisible = false
        this.config = config
        if (drawable is Animatable) {
            prepareAnimatedImageView()
            setAnimatedImage(drawable, config)
        } else {
            prepareNonAnimatedImageView()
            setNonAnimatedImage(drawable, config)
        }
        restoreOverlayOrder()
    }

    fun setImage(source: BufferedSource, isAnimated: Boolean, config: Config) {
        beginImageTransition()
        translationImageReady = false
        translationOverlay?.isVisible = false
        this.config = config
        if (isAnimated) {
            prepareAnimatedImageView()
            setAnimatedImage(source, config)
        } else {
            prepareNonAnimatedImageView()
            setNonAnimatedImage(source, config)
        }
        restoreOverlayOrder()
    }

    fun recycle() {
        cancelLandscapeZoom()
        imageGeneration++
        pageView?.animate()?.cancel()
        previousPageView?.animate()?.cancel()
        translationImageSelected = false
        translationImageReady = false
        pendingTranslationBlocks = emptyList()
        pendingPageWidth = 0
        pendingPageHeight = 0
        translationOverlay?.isVisible = false
        translationOverlay?.clear()
        clearTranslationDimScrim()
        clearTranslateButtonFeedback()
        pageView?.let(::removeAndRecyclePageView)
        previousPageView?.let(::removeAndRecyclePageView)
        pageView = null
        previousPageView = null
        crossfadePending = false
    }

    private fun clearTranslateButtonFeedback() {
        translateButton?.animate()?.cancel()
        if (translateButtonTouchDelegate != null) {
            translateButtonTouchDelegate = null
            touchDelegate = null
        }
        translateButtonGhosted = null
    }

    fun canPanLeft(): Boolean = canPan { it.left }

    fun canPanRight(): Boolean = canPan { it.right }

    // KMK -->
    fun canPanUp(): Boolean = canPan { it.top }

    fun canPanDown(): Boolean = canPan { it.bottom }
    // KMK <--

    private fun canPan(fn: (RectF) -> Float): Boolean {
        (pageView as? SubsamplingScaleImageView)?.let { view ->
            RectF().let {
                view.getPanRemaining(it)
                return fn(it) > 1
            }
        }
        return false
    }

    fun panLeft() {
        pan { center, view -> center.also { it.x -= view.width / view.scale } }
    }

    fun panRight() {
        pan { center, view -> center.also { it.x += view.width / view.scale } }
    }

    // KMK -->
    fun panDown() {
        pan { center, view -> center.also { it.y += view.height / view.scale } }
    }

    fun panUp() {
        pan { center, view -> center.also { it.y -= view.height / view.scale } }
    }
    // KMK <--

    private fun pan(fn: (PointF, SubsamplingScaleImageView) -> PointF) {
        (pageView as? SubsamplingScaleImageView)?.let { view ->
            val target = fn(view.center ?: return, view)
            view.animateCenter(target)!!
                .withEasing(EASE_OUT_QUAD)
                .withDuration(250)
                .withInterruptible(true)
                .start()
        }
    }

    private fun beginImageTransition() {
        cancelLandscapeZoom()
        imageGeneration++
        pageView?.animate()?.cancel()
        previousPageView?.animate()?.cancel()
        previousPageView?.let(::removeAndRecyclePageView)
        previousPageView = pageView?.takeIf { it.isVisible }
        if (previousPageView != null) {
            previousPageView?.alpha = 1f
            crossfadePending = true
        } else {
            pageView?.let(::removeAndRecyclePageView)
            crossfadePending = false
        }
        pageView = null
    }

    private fun removeAndRecyclePageView(view: View) {
        removeView(view)
        when (view) {
            is SubsamplingScaleImageView -> view.recycle()
            is AppCompatImageView -> view.dispose()
        }
        view.isVisible = false
    }

    private fun prepareNonAnimatedImageView() {
        pageView = if (isWebtoon) {
            WebtoonSubsamplingImageView(context)
        } else {
            SubsamplingScaleImageView(context)
        }.apply {
            setMaxTileSize(ImageUtil.hardwareBitmapThreshold)
            setDoubleTapZoomStyle(SubsamplingScaleImageView.ZOOM_FOCUS_CENTER)
            setPanLimit(SubsamplingScaleImageView.PAN_LIMIT_INSIDE)
            setMinimumTileDpi(180)
            setOnStateChangedListener(
                object : SubsamplingScaleImageView.OnStateChangedListener {
                    override fun onScaleChanged(newScale: Float, origin: Int) {
                        this@ReaderPageImageView.onScaleChanged(newScale)
                    }

                    override fun onCenterChanged(newCenter: PointF?, origin: Int) {
                        this@ReaderPageImageView.onCenterChanged(newCenter)
                    }
                },
            )
            setOnClickListener { this@ReaderPageImageView.onViewClicked() }
        }
        pageView?.alpha = if (crossfadePending) 0f else 1f
        addView(pageView, MATCH_PARENT, MATCH_PARENT)
    }

    private fun SubsamplingScaleImageView.setupZoom(config: Config?) {
        maxScale = scale * MAX_ZOOM_SCALE
        // KMK -->
        isZoomEnabled = config?.disableZoomIn != true
        setQuickScaleEnabled(config?.doubleTapZoom != false)
        if (config?.doubleTapZoom == false) {
            setDoubleTapZoomScale(scale)
        } else {
            // KMK <--
            setDoubleTapZoomScale(scale * 2)
        }

        when (config?.zoomStartPosition) {
            ZoomStartPosition.LEFT -> setScaleAndCenter(scale, PointF(0F, 0F))
            ZoomStartPosition.RIGHT -> setScaleAndCenter(scale, PointF(sWidth.toFloat(), 0F))
            ZoomStartPosition.CENTER -> setScaleAndCenter(scale, center)
            null -> {}
        }
    }

    private fun setNonAnimatedImage(
        data: Any,
        config: Config,
    ) = (pageView as? SubsamplingScaleImageView)?.apply {
        val generation = imageGeneration
        val selectedView = this
        val callbackFence = ReaderImageCallbackFence(generation, selectedView)
        setDoubleTapZoomDuration(config.zoomDuration.getSystemScaledDuration())
        setMinimumScaleType(config.minimumScaleType)
        setMinimumDpi(1)
        setCropBorders(config.cropBorders)
        setOnImageEventListener(
            object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                override fun onReady() {
                    callbackFence.dispatchIfCurrent(imageGeneration, pageView as? SubsamplingScaleImageView) {
                        setupZoom(config)
                        if (isVisibleOnScreen()) landscapeZoom(true)
                        this@ReaderPageImageView.onImageLoaded()
                    }
                }

                override fun onImageLoadError(e: Exception) {
                    callbackFence.dispatchIfCurrent(imageGeneration, pageView as? SubsamplingScaleImageView) {
                        this@ReaderPageImageView.onImageLoadError(e)
                    }
                }
            },
        )

        when (data) {
            is BitmapDrawable -> {
                setImage(ImageSource.bitmap(data.bitmap))
                isVisible = true
            }
            is BufferedSource -> {
                if (!isWebtoon || alwaysDecodeLongStripWithSSIV) {
                    setHardwareConfig(ImageUtil.canUseHardwareBitmap(data))
                    setImage(ImageSource.inputStream(data.inputStream()))
                    isVisible = true
                    return@apply
                }

                ImageRequest.Builder(context)
                    .data(data)
                    .memoryCachePolicy(CachePolicy.ENABLED)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .target(
                        onSuccess = { result ->
                            callbackFence.dispatchIfCurrent(imageGeneration, pageView as? SubsamplingScaleImageView) {
                                val image = result as BitmapImage
                                setImage(ImageSource.bitmap(image.bitmap))
                                isVisible = true
                            }
                        },
                    )
                    .listener(
                        onError = { _, result ->
                            callbackFence.dispatchIfCurrent(imageGeneration, pageView as? SubsamplingScaleImageView) {
                                this@ReaderPageImageView.onImageLoadError(result.throwable)
                            }
                        },
                    )
                    .size(ViewSizeResolver(this@ReaderPageImageView))
                    .precision(Precision.INEXACT)
                    .cropBorders(config.cropBorders)
                    .customDecoder(true)
                    .crossfade(false)
                    .build()
                    .let(context.imageLoader::enqueue)
            }
            else -> {
                throw IllegalArgumentException("Not implemented for class ${data::class.simpleName}")
            }
        }
    }

    private fun prepareAnimatedImageView() {
        pageView = if (isWebtoon) {
            AppCompatImageView(context)
        } else {
            PhotoView(context)
        }.apply {
            adjustViewBounds = true

            if (this is PhotoView) {
                setScaleLevels(1F, 2F, MAX_ZOOM_SCALE)
                setOnScaleChangeListener { _, _, _ ->
                    this@ReaderPageImageView.onScaleChanged(scale)
                }
            }
        }
        pageView?.alpha = if (crossfadePending) 0f else 1f
        addView(pageView, MATCH_PARENT, MATCH_PARENT)
    }

    private fun setAnimatedImage(
        data: Any,
        config: Config,
    ) = (pageView as? AppCompatImageView)?.apply {
        val generation = imageGeneration
        val selectedView = this
        val callbackFence = ReaderImageCallbackFence(generation, selectedView)
        if (this is PhotoView) {
            setZoomTransitionDuration(config.zoomDuration.getSystemScaledDuration())
            // KMK -->
            setZoomable(!config.disableZoomIn)
            setOnDoubleTapListener(
                object : GestureDetector.SimpleOnGestureListener() {
                    override fun onDoubleTap(e: MotionEvent): Boolean {
                        if (config.doubleTapZoom) {
                            if (scale > 1F) {
                                setScale(1F, e.x, e.y, true)
                            } else {
                                setScale(2F, e.x, e.y, true)
                            }
                        }
                        return true
                    }

                    override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                        this@ReaderPageImageView.onViewClicked()
                        return super.onSingleTapConfirmed(e)
                    }
                },
            )
            // KMK <--
        }

        val request = ImageRequest.Builder(context)
            .data(data)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .target(
                onSuccess = { result ->
                    callbackFence.dispatchIfCurrent(imageGeneration, pageView as? AppCompatImageView) {
                        val drawable = result.asDrawable(context.resources)
                        setImageDrawable(drawable)
                        (drawable as? Animatable)?.start()
                        isVisible = true
                        this@ReaderPageImageView.onImageLoaded()
                    }
                },
            )
            .listener(
                onError = { _, result ->
                    callbackFence.dispatchIfCurrent(imageGeneration, pageView as? AppCompatImageView) {
                        this@ReaderPageImageView.onImageLoadError(result.throwable)
                    }
                },
            )
            .crossfade(false)
            // KMK -->
            .allowHardware(false)
            // KMK <--
            .build()
        context.imageLoader.enqueue(request)
    }

    private fun Int.getSystemScaledDuration(): Int {
        return (this * context.animatorDurationScale).toInt().coerceAtLeast(1)
    }

    data class Config(
        val zoomDuration: Int,
        val minimumScaleType: Int = SCALE_TYPE_CENTER_INSIDE,
        val cropBorders: Boolean = false,
        val zoomStartPosition: ZoomStartPosition = ZoomStartPosition.CENTER,
        val landscapeZoom: Boolean = false,
        // KMK -->
        val disableZoomIn: Boolean = false,
        val doubleTapZoom: Boolean = true,
        val landscapeZoomScaleType: LandscapeZoomScaleType = LandscapeZoomScaleType.FIT,
        // KMK <--
    )

    enum class ZoomStartPosition {
        LEFT,
        CENTER,
        RIGHT,
    }
}

private const val MAX_ZOOM_SCALE = 5F
private const val ZOOMED_THRESHOLD = 1.01F
private const val TRANSLATION_CROSSFADE_DURATION_MS = 180L
private const val GHOST_ALPHA = 0.40f
private const val FULL_ALPHA = 1.00f
private const val DIM_SCRIM_ALPHA = 0.15f
private const val BUTTON_FADE_MS = 150L
private const val DIM_FADE_MS = 180L
private const val TOUCH_TARGET_DP = 48
