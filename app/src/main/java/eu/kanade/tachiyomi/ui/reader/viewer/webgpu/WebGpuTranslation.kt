// Mihon -->
package eu.kanade.tachiyomi.ui.reader.viewer.webgpu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat
import ca.mpreg.webgpuviewer.renderer.Image
import ca.mpreg.webgpuviewer.renderer.Image.Companion.invoke
import ca.mpreg.webgpuviewer.viewer.ImagePage
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderTranslationOverlayBinding
import eu.kanade.tachiyomi.ui.reader.viewer.selectReaderTranslationOverlayBinding
import eu.kanade.translation.engines.rendering.BlockLayout
import eu.kanade.translation.engines.rendering.ComponentClipCache
import eu.kanade.translation.engines.rendering.TextAlign
import eu.kanade.translation.engines.rendering.TextLayoutPlanner
import eu.kanade.translation.engines.rendering.TextMeasurer
import eu.kanade.translation.model.PageTranslationView
import eu.kanade.translation.model.TranslationBlockView
import eu.kanade.translation.model.displayImageName
import eu.kanade.translation.model.isColorizeOnlyComplete
import eu.kanade.translation.model.isTranslationDisplayReady
import eu.kanade.translation.model.shouldShowTranslationOverlay
import eu.kanade.translation.processing.PageDecode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.math.max

private val translationRenderSemaphore = Semaphore(2)

@Volatile
private var cachedOverlayTypeface: Typeface? = null

private fun resolveOverlayTypeface(context: Context): Typeface {
    cachedOverlayTypeface?.let { return it }
    val resolved = ResourcesCompat.getFont(context.applicationContext, R.font.comic_neue_bold)?.let {
        Typeface.create(it, Typeface.BOLD)
    } ?: Typeface.DEFAULT_BOLD
    cachedOverlayTypeface = resolved
    return resolved
}

private fun buildTranslationRenderKey(
    displayImageName: String?,
    streamAvailable: Boolean,
    translation: PageTranslationView?,
    overlay: ReaderTranslationOverlayBinding,
): String {
    var blockHash = 1
    for (block in overlay.blocks) {
        blockHash = 31 * blockHash + block.translation.hashCode()
        blockHash = 31 * blockHash + block.x.toBits()
        blockHash = 31 * blockHash + block.y.toBits()
        blockHash = 31 * blockHash + block.width.toBits()
        blockHash = 31 * blockHash + block.height.toBits()
        blockHash = 31 * blockHash + block.textColor.hashCode()
        blockHash = 31 * blockHash + block.strokeColor.hashCode()
        blockHash = 31 * blockHash + (block.userEditedAt?.hashCode() ?: 0)
    }
    return buildString(96) {
        append(displayImageName ?: "")
        append('|')
        append(if (streamAvailable) '1' else '0')
        append('|')
        append(translation?.cleanedImageContentHash ?: "")
        append('|')
        append(translation?.coloredImageContentHash ?: "")
        append('|')
        append(overlay.pageWidth)
        append('x')
        append(overlay.pageHeight)
        append('|')
        append(overlay.blocks.size)
        append('|')
        append(blockHash)
    }
}

private fun computeSampleSize(width: Int, height: Int, maxPixels: Long): Int {
    if (width <= 0 || height <= 0 || maxPixels <= 0L) return 1
    var sample = 1
    while ((width.toLong() / sample) * (height.toLong() / sample) > maxPixels) {
        sample *= 2
    }
    return sample
}

private fun decodeStreamBounded(
    streamFn: (() -> InputStream)?,
    maxPixels: Long,
    decodeOpts: BitmapFactory.Options,
): Bitmap? {
    if (streamFn == null) return null
    val bytes = runCatching { streamFn().use { it.readBytes() } }.getOrNull() ?: return null
    val bounds = PageDecode.decodeBoundsWithFallback(bytes)
    val sample = if (bounds != null) computeSampleSize(bounds.first, bounds.second, maxPixels) else 1
    return PageDecode.decodeBitmapWithFallback(bytes, sampleSize = sample, mutable = decodeOpts.inMutable)
}

/**
 * Bridges ATVibe's 2-layer translation/colorization model onto WebGPU's texture pipeline.
 *
 * When translated display is active for [viewerPage], composites the cleaned/colored base bitmap
 * with ATVibe's planned text blocks onto a Canvas and swaps the resulting [ImagePage.ImageSingle]
 * into the cached WebGPU page, keeping [ViewerReaderPage.compareOriginal] intact for instant
 * original/translated compare toggling.
 */
internal fun WebGpuViewer.applyAtvibeTranslation(
    viewerPage: ViewerReaderPage,
    fallbackOriginalBytes: ByteArray? = null,
) {
    if (isDestroyed) return
    val readerPage = viewerPage.page
    val requestId = synchronized(lock) { ++viewerPage.translationGeneration }

    scope.launch(Dispatchers.Default) {
        try {
            val showTranslations = readerPreferences.showTranslations().get()
            val colorizationEnabled = translationPreferences.translationColorizationEnabled().get()

            if (readerPage.translatedStream == null && showTranslations) {
                activity.viewModel.attachTranslatedStreamForPage(readerPage)
            }

            val streamAvailable = readerPage.translatedStream != null
            val displayImageName = readerPage.translation?.displayImageName(colorizationEnabled)
            val hasDisplayImage = displayImageName != null
            val isDisplayReady = readerPage.translation?.let {
                it.isColorizeOnlyComplete || it.isTranslationDisplayReady
            } == true
            val hasOverlay = readerPage.translation?.shouldShowTranslationOverlay == true

            val wantTranslated = if (readerPage.translationToggled) {
                readerPage.showTranslatedImage && (streamAvailable || hasDisplayImage || hasOverlay)
            } else {
                showTranslations && (streamAvailable || hasDisplayImage || isDisplayReady || hasOverlay)
            }

            if (!wantTranslated) {
                synchronized(lock) {
                    if (viewerPage.translationGeneration != requestId || isDestroyed) return@launch
                    val original = viewerPage.compareOriginal
                    if (viewerPage.hasTranslation && original != null && !original.destroyed) {
                        val old = viewerPage.imagePage
                        if (old !== original) {
                            viewerPage.compareTranslated?.let {
                                if (it !== old) runCatching { it.cleanup() }
                            }
                            viewerPage.compareTranslated = old as? ImagePage.ImageSingle
                            viewerPage.imagePage = original
                            pager.state.invalidate()
                        }
                    }
                }
                return@launch
            }

            readerPage.showTranslatedImage = true
            val overlay = selectReaderTranslationOverlayBinding(true, readerPage.translation)

            // Nothing to render yet (e.g. still queued/running without cleaned image or overlay blocks).
            if (!streamAvailable && displayImageName == null && overlay.blocks.isEmpty()) {
                return@launch
            }

            val renderKey = buildTranslationRenderKey(
                displayImageName = displayImageName,
                streamAvailable = streamAvailable,
                translation = readerPage.translation,
                overlay = overlay,
            )
            synchronized(lock) {
                if (viewerPage.translationGeneration != requestId || isDestroyed) return@launch
                if (viewerPage.hasTranslation && viewerPage.translationRenderKey == renderKey) {
                    val current = viewerPage.imagePage
                    if (config.compareTranslation) {
                        val original = viewerPage.compareOriginal
                        if (original != null && !original.destroyed && current !== original) {
                            viewerPage.compareTranslated?.let { if (it !== current) runCatching { it.cleanup() } }
                            viewerPage.compareTranslated = current as? ImagePage.ImageSingle
                            viewerPage.imagePage = original
                            pager.state.invalidate()
                        }
                        return@launch
                    } else {
                        if (current !== viewerPage.compareOriginal && !current.destroyed) {
                            return@launch
                        }
                        val parked = viewerPage.compareTranslated
                        if (parked != null && !parked.destroyed) {
                            viewerPage.compareTranslated = null
                            viewerPage.imagePage = parked
                            pager.state.invalidate()
                            return@launch
                        }
                    }
                }
            }

            val compositeBitmap = translationRenderSemaphore.withPermit {
                buildCompositeTranslationBitmap(
                    context = activity,
                    viewer = this@applyAtvibeTranslation,
                    viewerPage = viewerPage,
                    displayImageName = displayImageName,
                    overlayBlocks = overlay.blocks,
                    overlayPageWidth = overlay.pageWidth,
                    overlayPageHeight = overlay.pageHeight,
                    fallbackOriginalBytes = fallbackOriginalBytes,
                )
            } ?: return@launch

            try {
                val translatedImage = Image(
                    ByteBuffer.allocateDirect(compositeBitmap.width * compositeBitmap.height * 4).apply {
                        compositeBitmap.copyPixelsToBuffer(this)
                        rewind()
                    },
                    compositeBitmap.width,
                    compositeBitmap.height,
                    createMipMaps = true,
                    backgroundColor = if (config.automaticBackground) null else readerBackgroundColor(),
                )
                val translatedPage = ImagePage.ImageSingle(translatedImage)
                synchronized(lock) {
                    if (viewerPage.translationGeneration != requestId || isDestroyed) {
                        translatedPage.cleanup()
                        return@launch
                    }
                    val current = viewerPage.imagePage
                    if (pageInCache(viewerPage) && current is ImagePage.ImageSingle && !current.destroyed) {
                        if (!viewerPage.hasTranslation) {
                            viewerPage.compareOriginal?.let {
                                if (it !== current) runCatching { it.cleanup() }
                            }
                            viewerPage.compareOriginal = current
                            viewerPage.hasTranslation = true
                        }
                        viewerPage.translationRenderKey = renderKey
                        if (config.compareTranslation) {
                            viewerPage.compareTranslated?.let {
                                if (it !== translatedPage) runCatching { it.cleanup() }
                            }
                            viewerPage.compareTranslated = translatedPage
                        } else {
                            viewerPage.compareTranslated?.let { runCatching { it.cleanup() } }
                            viewerPage.compareTranslated = null
                            val old = viewerPage.imagePage
                            viewerPage.imagePage = translatedPage
                            if (viewerPage.hasTranslation && old !== viewerPage.compareOriginal) {
                                runCatching { old.cleanup() }
                            }
                        }
                        (viewerPage.imagePage as? ImagePage.ImageSingle)?.let { tp ->
                            if (viewerPage.spreadPosition == SpreadPosition.SINGLE) {
                                if (!applyWideZoomIfNeeded(tp)) applyFitModeAnchor(tp)
                            }
                            applyDoubleTapZoomPolicy(tp)
                        }
                        pager.state.invalidate()
                    } else {
                        translatedPage.cleanup()
                    }
                }
            } finally {
                if (!compositeBitmap.isRecycled) compositeBitmap.recycle()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) {
                "WebGpuTranslation overlay render failed"
            }
        }
    }
}

private fun buildCompositeTranslationBitmap(
    context: Context,
    viewer: WebGpuViewer,
    viewerPage: ViewerReaderPage,
    displayImageName: String?,
    overlayBlocks: List<TranslationBlockView>,
    overlayPageWidth: Int,
    overlayPageHeight: Int,
    fallbackOriginalBytes: ByteArray?,
): Bitmap? {
    val readerPage = viewerPage.page
    val maxPixels = viewer.memoryBudget.maxDecodedPixels()
    val decodeOpts = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inMutable = true
    }

    val handoff = displayImageName?.let(viewer.activity.viewModel::pollColoredBitmapHandoff)
    val baseBitmap = when {
        handoff != null -> {
            if (handoff.config == Bitmap.Config.ARGB_8888 && (handoff.isMutable || overlayBlocks.isEmpty())) {
                handoff
            } else {
                val copy = handoff.copy(Bitmap.Config.ARGB_8888, true)
                if (!handoff.isRecycled) handoff.recycle()
                copy
            }
        }
        readerPage.translatedStream != null -> {
            decodeStreamBounded(readerPage.translatedStream, maxPixels, decodeOpts)
        }
        fallbackOriginalBytes != null && fallbackOriginalBytes.isNotEmpty() -> {
            val bounds = PageDecode.decodeBoundsWithFallback(fallbackOriginalBytes)
            val sample = if (bounds != null) computeSampleSize(bounds.first, bounds.second, maxPixels) else 1
            PageDecode.decodeBitmapWithFallback(fallbackOriginalBytes, sampleSize = sample, mutable = decodeOpts.inMutable)
        }
        readerPage.originalStream != null -> {
            decodeStreamBounded(readerPage.originalStream, maxPixels, decodeOpts)
        }
        else -> null
    } ?: return null

    val argbBitmap = if (baseBitmap.config == Bitmap.Config.ARGB_8888 && (baseBitmap.isMutable || overlayBlocks.isEmpty())) {
        baseBitmap
    } else {
        val copy = baseBitmap.copy(Bitmap.Config.ARGB_8888, true)
        baseBitmap.recycle()
        copy ?: return null
    }

    if (overlayBlocks.isNotEmpty()) {
        val targetW = if (overlayPageWidth > 0) overlayPageWidth else argbBitmap.width
        val targetH = if (overlayPageHeight > 0) overlayPageHeight else argbBitmap.height
        val canvas = Canvas(argbBitmap)
        val scaleX = argbBitmap.width.toFloat() / targetW.toFloat()
        val scaleY = argbBitmap.height.toFloat() / targetH.toFloat()
        canvas.save()
        canvas.scale(scaleX, scaleY)
        drawAtvibeBlocks(context, canvas, overlayBlocks, targetW, targetH)
        canvas.restore()
    }

    return argbBitmap
}

private fun drawAtvibeBlocks(
    context: Context,
    canvas: Canvas,
    blocks: List<TranslationBlockView>,
    pageWidth: Int,
    pageHeight: Int,
) {
    val typeface = resolveOverlayTypeface(context)
    val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        this.typeface = typeface
    }
    val stroke = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        this.typeface = typeface
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    val measurer = object : TextMeasurer {
        private val p = Paint(fill)
        override fun measureTextWidth(text: String, fontSizePx: Float): Float {
            p.textSize = fontSizePx
            return p.measureText(text)
        }
        override fun lineHeight(fontSizePx: Float): Float {
            p.textSize = fontSizePx
            val fm = p.fontMetrics
            return fm.descent - fm.ascent
        }
    }

    val layouts = TextLayoutPlanner.plan(blocks, pageWidth.toFloat(), pageHeight.toFloat(), 1, false, measurer)
    val clipCache = ComponentClipCache<Path>(64, 100_000) { component ->
        Path().apply {
            fillType = Path.FillType.WINDING
            for (span in component.spans) {
                addRect(span.start.toFloat(), span.y.toFloat(), span.endExclusive.toFloat(), span.y + 1f, Path.Direction.CW)
            }
        }
    }

    val backdrop = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    val freeTextBackdropEnabled: Boolean = runCatching {
        Injekt.get<TranslationPreferences>()
            .translationFreeTextBackdrop()
            .get()
    }.getOrDefault(false)
    for (layout in layouts) {
        val geometry = layout.maskGeometry
        val componentPath = if (
            geometry != null &&
            geometry.width == pageWidth &&
            geometry.height == pageHeight &&
            layout.planGeometryId != null &&
            layout.maskComponentId != null
        ) {
            clipCache.resolve(layout.planGeometryId, layout.maskComponentId, geometry)
        } else {
            null
        }
        drawBlockLayout(canvas, layout, componentPath, fill, stroke, backdrop, freeTextBackdropEnabled)
    }
}

private val WEBGPU_VERTICAL_PUNCTUATION_MAP = mapOf(
    'ー' to '︱', '―' to '︱', '─' to '︱', '-' to '︱',
    '「' to '﹁', '」' to '﹂', '『' to '﹃', '』' to '﹄',
    '（' to '︵', '）' to '︶', '(' to '︵', ')' to '︶',
    '【' to '︻', '】' to '︼', '〔' to '︹', '〕' to '︺',
    '［' to '﹇', '］' to '﹈', '[' to '﹇', ']' to '﹈',
    '{' to '︷', '}' to '︸', '｛' to '︷', '｝' to '︸',
)

private fun drawBlockLayout(
    canvas: Canvas,
    layout: BlockLayout,
    componentPath: Path?,
    fill: Paint,
    stroke: Paint,
    backdrop: Paint,
    freeTextBackdropEnabled: Boolean,
) {
    val textColor = layout.block.textColor.toInt()
    val luma = ((textColor shr 16 and 0xFF) * 299 + (textColor shr 8 and 0xFF) * 587 + (textColor and 0xFF) * 114) / 1000
    fill.color = textColor
    fill.textSize = layout.fontSizePx
    stroke.color = if (luma < 128) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
    stroke.strokeWidth = if (layout.fontSizePx < 12f) {
        minOf(layout.strokeWidth, max(1.2f, layout.fontSizePx * 0.14f))
    } else {
        max(2f, layout.strokeWidth)
    }
    stroke.textSize = layout.fontSizePx

    val saved = canvas.save()
    try {
        componentPath?.let(canvas::clipPath)
        layout.cellRect?.let { cell -> canvas.clipRect(cell.left, cell.top, cell.right, cell.bottom) }
        layout.clipRect?.let { clip -> canvas.clipRect(clip.left, clip.top, clip.right, clip.bottom) }
        val positioned = layout.positionedLines
        if (positioned != null) {
            fill.textAlign = Paint.Align.LEFT
            stroke.textAlign = Paint.Align.LEFT
            val ascent = fill.fontMetrics.ascent
            for (line in positioned) {
                if (line.text.isEmpty()) continue
                val lineSave = canvas.save()
                canvas.translate(line.leftPx.toFloat(), line.topPx.toFloat())
                val baseline = -ascent
                canvas.drawText(line.text, 0f, baseline, stroke)
                canvas.drawText(line.text, 0f, baseline, fill)
                canvas.restoreToCount(lineSave)
            }
        } else if (layout.isVertical) {
            val chars = layout.text.filterNot { it == '\r' || it == '\n' || it == ' ' }
            if (chars.isNotEmpty()) {
                val charStep = layout.fontSizePx * 1.05f
                val colStep = layout.fontSizePx * 1.25f
                val charsPerColumn = max(1, (layout.safeH / charStep).toInt())
                val columnCount = (chars.length + charsPerColumn - 1) / charsPerColumn
                val totalWidth = columnCount * colStep
                val right = layout.originX + totalWidth / 2f
                val metrics = fill.fontMetrics
                fill.textAlign = Paint.Align.CENTER
                stroke.textAlign = Paint.Align.CENTER
                for (columnIndex in 0 until columnCount) {
                    val start = columnIndex * charsPerColumn
                    val end = minOf(chars.length, start + charsPerColumn)
                    val columnX = right - columnIndex * colStep - colStep / 2f
                    val columnHeight = (end - start) * charStep
                    var y = layout.originY - columnHeight / 2f
                    for (index in start until end) {
                        val glyph = WEBGPU_VERTICAL_PUNCTUATION_MAP[chars[index]] ?: chars[index]
                        val baseline = y - metrics.ascent
                        canvas.drawText(glyph.toString(), columnX, baseline, stroke)
                        canvas.drawText(glyph.toString(), columnX, baseline, fill)
                        y += charStep
                    }
                }
            }
        } else {
            val lines = layout.lines
            val fm = fill.fontMetrics
            val lineHeight = fm.descent - fm.ascent
            val topY = layout.originY - lines.size * lineHeight / 2f
            if (freeTextBackdropEnabled && layout.block.label == 2 && lines.isNotEmpty()) {
                val maxLineW = lines.maxOfOrNull { fill.measureText(it) } ?: 0f
                if (maxLineW > 0f) {
                    val boxLeft = when (layout.drawAlign) {
                        TextAlign.LEFT -> layout.originX
                        TextAlign.RIGHT -> layout.originX - maxLineW
                        TextAlign.CENTER -> layout.originX - maxLineW / 2f
                    }
                    val padX = max(4f, layout.fontSizePx * 0.25f)
                    val padY = max(3f, layout.fontSizePx * 0.18f)
                    val radius = max(4f, layout.fontSizePx * 0.3f)
                    backdrop.color = if (luma < 128) 0xCCFFFFFF.toInt() else 0xCC141414.toInt()
                    canvas.drawRoundRect(
                        boxLeft - padX,
                        topY - padY,
                        boxLeft + maxLineW + padX,
                        topY + lines.size * lineHeight + padY,
                        radius,
                        radius,
                        backdrop,
                    )
                }
            }
            var y = topY - fm.ascent
            fill.textAlign = when (layout.drawAlign) {
                TextAlign.LEFT -> Paint.Align.LEFT
                TextAlign.RIGHT -> Paint.Align.RIGHT
                TextAlign.CENTER -> Paint.Align.CENTER
            }
            stroke.textAlign = fill.textAlign
            lines.forEach { line ->
                canvas.drawText(line, layout.originX, y, stroke)
                canvas.drawText(line, layout.originX, y, fill)
                y += lineHeight
            }
        }
    } finally {
        canvas.restoreToCount(saved)
    }
}

internal fun ViewerReaderPage.sourceBytes(): ByteArray {
    val bytes = try {
        page.stream?.invoke()?.use { it.readBytes() }
    } catch (_: Exception) {
        null
    }
    return bytes ?: ByteArray(0)
}
// Mihon <--
