package eu.kanade.translation.engines.vision.webtoon

import android.graphics.Bitmap
import eu.kanade.translation.engines.vision.ocr.BoxGeometry
import eu.kanade.translation.model.BubbleMaskRle
import eu.kanade.translation.model.Detection
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Aspect-preserving sliding-window detection runner for tall webtoon images.
 *
 * Slices images with aspect ratio >= 2.0 into standard 1:1.4 aspect windows with overlap,
 * avoiding the extreme aspect ratio distortion caused by forcing tall images into a fixed
 * 640x640 model input. Detections from overlapping windows are mapped to global coordinates
 * and deduplicated via IoU merging.
 */
object WebtoonSlidingDetector {

    const val TALL_ASPECT_RATIO_THRESHOLD = 2.0f
    const val DEFAULT_OVERLAP_PX = 250
    const val MANGA_ASPECT_RATIO = 1.4f

    data class WindowSlice(
        val index: Int,
        val top: Int,
        val bottom: Int,
        val height: Int,
    )

    fun isTallImage(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        return (height.toFloat() / width.toFloat()) >= TALL_ASPECT_RATIO_THRESHOLD
    }

    /**
     * Calculates the window slice boundaries for a tall image.
     */
    fun calculateWindows(
        width: Int,
        height: Int,
        targetWindowHeight: Int = (width * MANGA_ASPECT_RATIO).roundToInt(),
        overlapPx: Int = min(DEFAULT_OVERLAP_PX, targetWindowHeight / 4),
    ): List<WindowSlice> {
        if (width <= 0 || height <= 0) return emptyList()
        if (!isTallImage(width, height)) {
            return listOf(WindowSlice(0, 0, height, height))
        }

        val windowH = max(100, min(height, targetWindowHeight))
        val overlap = max(0, min(overlapPx, windowH / 2))
        val step = max(1, windowH - overlap)

        val count = ceil((height - overlap).toDouble() / step.toDouble()).toInt().coerceAtLeast(1)
        val slices = ArrayList<WindowSlice>(count)

        for (i in 0 until count) {
            val top = i * step
            if (top >= height) break
            val bottom = min(height, top + windowH)
            val h = bottom - top
            slices.add(WindowSlice(i, top, bottom, h))
            if (bottom >= height) break
        }

        return slices
    }

    /**
     * Projects a detection from a local window coordinate space to global image space.
     */
    fun projectDetection(detection: Detection, windowTop: Int): Detection {
        if (windowTop == 0) return detection
        val b = detection.bbox
        val projectedBbox = intArrayOf(
            b[0],
            b[1] + windowTop,
            b[2],
            b[3] + windowTop,
        )
        return detection.copy(bbox = projectedBbox)
    }

    /**
     * Deduplicates and merges overlapping detections from sliding windows.
     * When two detections of the same label significantly overlap, they are merged
     * into a single union bounding box to ensure speech bubbles lying on window seams
     * remain unified.
     */
    fun mergeDetections(
        detections: List<Detection>,
        iouThreshold: Float = 0.40f,
    ): List<Detection> {
        if (detections.size <= 1) return detections

        var working = detections
        var mergedAny = true
        while (mergedAny) {
            mergedAny = false
            val sorted = working.sortedByDescending { it.score }
            val merged = ArrayList<Detection>(sorted.size)
            val consumed = BooleanArray(sorted.size)

            for (i in sorted.indices) {
                if (consumed[i]) continue
                var current = sorted[i]
                consumed[i] = true

                for (j in i + 1 until sorted.size) {
                    if (consumed[j]) continue
                    val candidate = sorted[j]

                    // Only merge detections of the same category (e.g. bubble with bubble)
                    if (current.label != candidate.label) continue

                    val iou = BoxGeometry.iou(current.bbox, candidate.bbox)
                    val interArea = BoxGeometry.intersectionArea(current.bbox, candidate.bbox)
                    val minArea = min(BoxGeometry.bboxArea(current.bbox), BoxGeometry.bboxArea(candidate.bbox))
                    val containment = if (minArea > 0) interArea.toFloat() / minArea.toFloat() else 0f

                    // Check for sliding window seam collinearity: two boxes sharing >60% horizontal span
                    // that meet or overlap along a vertical seam
                    val xOverlap = max(0, min(current.bbox[2], candidate.bbox[2]) - max(current.bbox[0], candidate.bbox[0]))
                    val minWidth = min(current.bbox[2] - current.bbox[0], candidate.bbox[2] - candidate.bbox[0])
                    val xOverlapRatio = if (minWidth > 0) xOverlap.toFloat() / minWidth.toFloat() else 0f
                    val yOverlap = max(0, min(current.bbox[3], candidate.bbox[3]) - max(current.bbox[1], candidate.bbox[1]))
                    val verticalGap = max(0, max(current.bbox[1], candidate.bbox[1]) - min(current.bbox[3], candidate.bbox[3]))
                    // Free-text paragraphs (label == 2) separated by a blank line (10..20px) must stay
                    // distinct paragraphs rather than chain-merging into one oversized half-page box.
                    val maxSeamGap = if (current.label == 2) 3 else 20
                    val isSeamCollinear = xOverlapRatio >= 0.60f && (yOverlap > 0 || verticalGap <= maxSeamGap)

                    if (iou >= iouThreshold || containment >= 0.70f || isSeamCollinear) {
                        consumed[j] = true
                        mergedAny = true
                        // Merge into union bounding box
                        val unionBox = intArrayOf(
                            min(current.bbox[0], candidate.bbox[0]),
                            min(current.bbox[1], candidate.bbox[1]),
                            max(current.bbox[2], candidate.bbox[2]),
                            max(current.bbox[3], candidate.bbox[3]),
                        )
                        current = current.copy(
                            bbox = unionBox,
                            score = max(current.score, candidate.score),
                        )
                    }
                }
                merged.add(current)
            }
            working = merged
        }

        return working
    }

    /**
     * Runs line detection across sliding windows for tall webtoon strips so text lines
     * are not crushed to sub-pixel height by resizing the entire strip into a single 960px frame.
     */
    fun detectTextLinesSliding(
        bitmap: Bitmap,
        detectFn: (Bitmap) -> List<eu.kanade.translation.engines.vision.ocr.TextLine>,
    ): List<eu.kanade.translation.engines.vision.ocr.TextLine> {
        if (!isTallImage(bitmap.width, bitmap.height)) {
            return detectFn(bitmap)
        }
        val windows = calculateWindows(bitmap.width, bitmap.height)
        val collected = ArrayList<eu.kanade.translation.engines.vision.ocr.TextLine>()
        for (window in windows) {
            val isFullImage = window.top == 0 && window.height == bitmap.height
            val crop = if (isFullImage) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, 0, window.top, bitmap.width, window.height)
            }
            try {
                val lines = detectFn(crop)
                for (line in lines) {
                    val b = line.bbox
                    if (b.size < 4) continue
                    val projected = intArrayOf(
                        b[0],
                        b[1] + window.top,
                        b[2],
                        min(bitmap.height, b[3] + window.top),
                    )
                    if (projected[2] > projected[0] && projected[3] > projected[1]) {
                        collected.add(eu.kanade.translation.engines.vision.ocr.TextLine(projected, line.meanScore))
                    }
                }
            } finally {
                if (crop !== bitmap) crop.recycle()
            }
        }
        if (collected.size <= 1) return collected
        val sorted = collected.sortedByDescending { it.meanScore }
        val kept = ArrayList<eu.kanade.translation.engines.vision.ocr.TextLine>(sorted.size)
        for (candidate in sorted) {
            val duplicate = kept.any { existing ->
                val iou = BoxGeometry.iou(existing.bbox, candidate.bbox)
                val inter = BoxGeometry.intersectionArea(existing.bbox, candidate.bbox)
                val minArea = min(BoxGeometry.bboxArea(existing.bbox), BoxGeometry.bboxArea(candidate.bbox))
                val containment = if (minArea > 0) inter.toFloat() / minArea.toFloat() else 0f
                iou >= 0.50f || containment >= 0.75f
            }
            if (!duplicate) kept.add(candidate)
        }
        return kept
    }

    /**
     * Executes detection across sliding windows if tall, otherwise delegates directly to [detectFn].
     */
    fun detectSliding(
        bitmap: Bitmap,
        detectFn: (Bitmap) -> List<Detection>,
    ): List<Detection> {
        if (!isTallImage(bitmap.width, bitmap.height)) {
            return detectSingleWindow(bitmap, detectFn)
        }

        val windows = calculateWindows(bitmap.width, bitmap.height)
        val allDetections = ArrayList<Detection>()

        for (window in windows) {
            val isFullImage = window.top == 0 && window.height == bitmap.height
            val crop = if (isFullImage) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, 0, window.top, bitmap.width, window.height)
            }

            try {
                val windowDetections = detectFn(crop)
                for (detection in windowDetections) {
                    allDetections.add(projectDetection(detection, window.top))
                }
            } finally {
                if (crop !== bitmap) {
                    crop.recycle()
                }
            }
        }

        return mergeDetections(allDetections)
    }

    /** Keeps the single-window detector's output order and grouping intact. */
    internal fun <Input> detectSingleWindow(
        input: Input,
        detect: (Input) -> List<Detection>,
    ): List<Detection> {
        return detect(input)
    }

    /**
     * Returns only the sliding windows whose vertical span intersects at least one
     * bounding box in [regionBoxes]. Empty artwork tiles on tall webtoon strips
     * are skipped completely.
     */
    fun selectWindowsForRegions(
        width: Int,
        height: Int,
        regionBoxes: List<IntArray>,
    ): List<WindowSlice> {
        if (width <= 0 || height <= 0 || regionBoxes.isEmpty()) return emptyList()
        val windows = calculateWindows(width, height)
        if (!isTallImage(width, height)) return windows
        return windows.filter { slice ->
            regionBoxes.any { box ->
                box.size >= 4 && slice.top < box[3] && slice.bottom > box[1]
            }
        }
    }

    /**
     * Executes bubble segmentation across sliding windows for tall images.
     * When [regionBoxes] is provided, only windows overlapping a detected speech
     * bubble or bubble-text box are segmented, skipping empty artwork tiles.
     * Reconstructs global [BubbleMaskRle] instances from local window segmentations.
     */
    fun segmentSliding(
        bitmap: Bitmap,
        regionBoxes: List<IntArray>? = null,
        segmentFn: (Bitmap) -> List<BubbleMaskRle>,
    ): List<BubbleMaskRle> {
        if (!isTallImage(bitmap.width, bitmap.height)) {
            if (regionBoxes != null && regionBoxes.isEmpty()) return emptyList()
            return segmentFn(bitmap)
        }

        val windows = if (regionBoxes != null) {
            selectWindowsForRegions(bitmap.width, bitmap.height, regionBoxes)
        } else {
            calculateWindows(bitmap.width, bitmap.height)
        }
        if (windows.isEmpty()) return emptyList()
        val allMasks = ArrayList<BubbleMaskRle>()

        for (window in windows) {
            val isFullImage = window.top == 0 && window.height == bitmap.height
            val crop = if (isFullImage) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, 0, window.top, bitmap.width, window.height)
            }

            try {
                val windowMasks = segmentFn(crop)
                for (mask in windowMasks) {
                    allMasks.add(projectRle(mask, window.top, bitmap.width, bitmap.height))
                }
            } finally {
                if (crop !== bitmap) {
                    crop.recycle()
                }
            }
        }

        return mergeOverlappingMasks(allMasks, bitmap.width, bitmap.height)
    }

    /**
     * Deduplicates and unions overlapping [BubbleMaskRle] instances emitted across
     * sliding-window seams using only local bounding-box buffers (never full-page arrays).
     */
    internal fun mergeOverlappingMasks(
        masks: List<BubbleMaskRle>,
        pageWidth: Int,
        pageHeight: Int,
    ): List<BubbleMaskRle> {
        if (masks.size <= 1) return masks
        val consumed = BooleanArray(masks.size)
        val merged = ArrayList<BubbleMaskRle>(masks.size)

        for (i in masks.indices) {
            if (consumed[i]) continue
            consumed[i] = true
            val group = mutableListOf(masks[i])
            var ux1 = masks[i].bounds[0]
            var uy1 = masks[i].bounds[1]
            var ux2 = masks[i].bounds[2]
            var uy2 = masks[i].bounds[3]

            var expanded = true
            while (expanded) {
                expanded = false
                for (j in i + 1 until masks.size) {
                    if (consumed[j]) continue
                    val candidate = masks[j]
                    val cb = candidate.bounds
                    val ix1 = max(ux1, cb[0])
                    val iy1 = max(uy1, cb[1])
                    val ix2 = min(ux2, cb[2])
                    val iy2 = min(uy2, cb[3])
                    if (ix2 <= ix1 || iy2 <= iy1) continue

                    val interWithGroup = group.any { existing ->
                        val eb = existing.bounds
                        val ox1 = max(eb[0], cb[0])
                        val oy1 = max(eb[1], cb[1])
                        val ox2 = min(eb[2], cb[2])
                        val oy2 = min(eb[3], cb[3])
                        if (ox2 <= ox1 || oy2 <= oy1) return@any false
                        val aPix = existing.overlapPixels(ox1, oy1, ox2, oy2)
                        val bPix = candidate.overlapPixels(ox1, oy1, ox2, oy2)
                        if (aPix == 0 || bPix == 0) return@any false
                        val aArea = max(1, existing.overlapPixels(eb[0], eb[1], eb[2], eb[3]))
                        val bArea = max(1, candidate.overlapPixels(cb[0], cb[1], cb[2], cb[3]))
                        min(aPix, bPix).toFloat() / min(aArea, bArea).toFloat() >= 0.25f
                    }
                    if (interWithGroup) {
                        consumed[j] = true
                        group.add(candidate)
                        ux1 = min(ux1, cb[0])
                        uy1 = min(uy1, cb[1])
                        ux2 = max(ux2, cb[2])
                        uy2 = max(uy2, cb[3])
                        expanded = true
                    }
                }
            }

            if (group.size == 1) {
                merged.add(group[0])
                continue
            }

            val localW = (ux2 - ux1).coerceAtLeast(1)
            val localH = (uy2 - uy1).coerceAtLeast(1)
            val localMask = ByteArray(localW * localH)
            var bestScore = 0f
            for (mask in group) {
                bestScore = max(bestScore, mask.score)
                for (r in mask.runs.indices step 2) {
                    val runStart = mask.runs[r]
                    val runEnd = runStart + mask.runs[r + 1]
                    var cursor = runStart
                    while (cursor < runEnd) {
                        val row = cursor / pageWidth
                        val rowEnd = (row + 1) * pageWidth
                        val segEnd = min(runEnd, rowEnd)
                        if (row in uy1 until uy2) {
                            val colStart = max(ux1, cursor - row * pageWidth)
                            val colEnd = min(ux2, segEnd - row * pageWidth)
                            if (colEnd > colStart) {
                                val dstRow = (row - uy1) * localW
                                java.util.Arrays.fill(localMask, dstRow + (colStart - ux1), dstRow + (colEnd - ux1), 1.toByte())
                            }
                        }
                        cursor = segEnd
                    }
                }
            }

            val runs = ArrayList<Int>()
            for (ly in 0 until localH) {
                val pageRowOffset = (uy1 + ly) * pageWidth + ux1
                val srcRowOffset = ly * localW
                var lx = 0
                while (lx < localW) {
                    if (localMask[srcRowOffset + lx] != 0.toByte()) {
                        val start = pageRowOffset + lx
                        var len = 0
                        while (lx < localW && localMask[srcRowOffset + lx] != 0.toByte()) {
                            len++
                            lx++
                        }
                        runs.add(start)
                        runs.add(len)
                    } else {
                        lx++
                    }
                }
            }
            if (runs.isNotEmpty()) {
                merged.add(
                    BubbleMaskRle(
                        width = pageWidth,
                        height = pageHeight,
                        bounds = listOf(ux1, uy1, ux2, uy2),
                        runs = runs,
                        score = bestScore,
                    ),
                )
            }
        }

        return merged
    }

    /**
     * Projects a window-local [BubbleMaskRle] into page coordinates. Runs are
     * page-flat (start,length) pairs over width*height, so a vertical window
     * offset shifts each run start by windowTop * pageWidth and moves the
     * bounds' y by the same offset; lengths and x stay untouched.
     */
    fun projectRle(
        mask: BubbleMaskRle,
        windowTop: Int,
        pageWidth: Int,
        pageHeight: Int,
    ): BubbleMaskRle {
        if (windowTop == 0 && mask.height == pageHeight) {
            return mask
        }
        val offset = windowTop * pageWidth
        return mask.copy(
            width = pageWidth,
            height = pageHeight,
            bounds = listOf(
                mask.bounds[0],
                mask.bounds[1] + windowTop,
                mask.bounds[2],
                min(pageHeight, mask.bounds[3] + windowTop),
            ),
            runs = mask.runs.mapIndexed { index, value -> if (index % 2 == 0) value + offset else value },
        )
    }
}
