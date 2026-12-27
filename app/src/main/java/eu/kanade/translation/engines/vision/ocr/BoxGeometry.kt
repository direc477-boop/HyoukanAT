package eu.kanade.translation.engines.vision.ocr

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure axis-aligned-bounding-box geometry used by the detection + OCR stages to
 * dedupe overlapping text detections.
 *
 * Previously the same primitives (`iou`, `intersectionArea`, `bboxArea`) and a
 * near-identical geometric-duplicate predicate existed in BOTH
 * [eu.kanade.translation.engines.vision.detection.OnnxPageTextDetector] and
 * [eu.kanade.translation.engines.vision.ocr.RoiPageRecognitionEngine], with only the
 * threshold constants differing. A fix to one copy never reached the other.
 * Centralizing the math gives a single tested source of truth; the per-stage
 * threshold sets stay on their owners as [DedupThresholds].
 *
 * Boxes are `intArrayOf(x1, y1, x2, y2)` (top-left / bottom-right), matching the
 * on-device detector's output shape.
 */
object BoxGeometry {

    /** Area of a box, clamped at 0 for degenerate/inverted boxes. */
    fun bboxArea(box: IntArray): Int =
        max(0, box[2] - box[0]) * max(0, box[3] - box[1])

    /** Overlapping area of two boxes, 0 when they don't intersect. */
    fun intersectionArea(a: IntArray, b: IntArray): Int {
        val ix1 = max(a[0], b[0])
        val iy1 = max(a[1], b[1])
        val ix2 = min(a[2], b[2])
        val iy2 = min(a[3], b[3])
        if (ix2 <= ix1 || iy2 <= iy1) return 0
        return (ix2 - ix1) * (iy2 - iy1)
    }

    /** Intersection-over-union of two boxes in [0, 1]. */
    fun iou(a: IntArray, b: IntArray): Float {
        val inter = intersectionArea(a, b)
        if (inter <= 0) return 0.0f
        val aArea = bboxArea(a)
        val bArea = bboxArea(b)
        val union = aArea + bArea - inter
        return if (union > 0) inter.toFloat() / union.toFloat() else 0.0f
    }

    /**
     * Geometric duplicate predicate shared by both dedup stages. Returns true
     * when [a] and [b] are "the same" text region under any of three signals:
     *  1. high IoU,
     *  2. high containment of the smaller box inside the larger, or
     *  3. close centers AND near-equal size (catches near-identical boxes that
     *     barely overlap, e.g. the same bubble detected at two slightly offset
     *     crops).
     *
     * The decision is driven entirely by [thresholds], so each caller keeps its
     * own tuned constants while sharing the algorithm.
     */
    fun isGeometricDuplicate(a: IntArray, b: IntArray, thresholds: DedupThresholds): Boolean {
        if (iou(a, b) > thresholds.iou) return true
        val minArea = min(bboxArea(a), bboxArea(b))
        if (minArea > 0 && intersectionArea(a, b).toFloat() / minArea.toFloat() > thresholds.containment) {
            return true
        }

        val aw = max(1, a[2] - a[0])
        val ah = max(1, a[3] - a[1])
        val bw = max(1, b[2] - b[0])
        val bh = max(1, b[3] - b[1])
        val centerDx = abs((a[0] + a[2]) - (b[0] + b[2])) / 2f
        val centerDy = abs((a[1] + a[3]) - (b[1] + b[3])) / 2f
        return centerDx <= thresholds.center * min(aw, bw) &&
            centerDy <= thresholds.center * min(ah, bh) &&
            abs(aw - bw).toFloat() <= thresholds.size * max(aw, bw) &&
            abs(ah - bh).toFloat() <= thresholds.size * max(ah, bh)
    }

    /**
     * Tunable thresholds for [isGeometricDuplicate]. Each dedup stage
     * instantiates its own tuned set.
     */
    data class DedupThresholds(
        val iou: Float,
        val containment: Float,
        val center: Float,
        val size: Float,
    )

    /**
     * single source of truth for text-box dedup thresholds, shared
     * by every stage that collapses overlapping text regions (notably
     * OcrBlockDeduper.dedupeGeometricOverlaps). Hoisting it here means a
     * threshold fix reaches all callers.
     *
     * Values: iou 0.62, containment 0.86, center 0.12, size 0.20.
     */
    val TEXT_DEDUP_THRESHOLDS: DedupThresholds = DedupThresholds(
        iou = 0.62f,
        containment = 0.86f,
        center = 0.12f,
        size = 0.20f,
    )

    /**
     * Returns indices in [boxes] that act as over-merged multi-child container
     * boxes: boxes significantly larger than (`>= 1.8x` area) and enclosing
     * (`>= 72%` of child area) at least 2 mutually distinct smaller boxes
     * (`IoU < 0.25` and mutual containment `< 0.50`).
     *
     * Dropping such mega-boxes before greedy containment dedupe prevents a single
     * half-page detector box (e.g. wrapping 7 stacked story-art paragraphs) from
     * deleting all of its individual child paragraph detections.
     */
    fun findMultiChildContainerIndices(boxes: List<IntArray>): Set<Int> {
        if (boxes.size < 3) return emptySet()
        val areas = IntArray(boxes.size) { bboxArea(boxes[it]) }
        val containers = HashSet<Int>()
        for (i in boxes.indices) {
            val parentArea = areas[i]
            if (parentArea <= 0) continue
            val parentBox = boxes[i]
            val distinctChildren = ArrayList<IntArray>(4)
            for (j in boxes.indices) {
                if (i == j) continue
                val childArea = areas[j]
                if (childArea <= 0) continue
                if (parentArea.toFloat() < childArea.toFloat() * 1.8f) continue
                val childBox = boxes[j]
                val containment = intersectionArea(parentBox, childBox).toFloat() / childArea.toFloat()
                if (containment < 0.72f) continue

                val overlapsExistingChild = distinctChildren.any { existing ->
                    if (iou(existing, childBox) >= 0.25f) {
                        true
                    } else {
                        val minChildArea = min(bboxArea(existing), childArea)
                        minChildArea > 0 && intersectionArea(existing, childBox).toFloat() / minChildArea.toFloat() >= 0.50f
                    }
                }
                if (!overlapsExistingChild) {
                    distinctChildren.add(childBox)
                    if (distinctChildren.size >= 2) {
                        containers.add(i)
                        break
                    }
                }
            }
        }
        return containers
    }

    /**
     * Returns indices in [boxes] that are spurious extreme-aspect-ratio spanning
     * strips (e.g. a narrow `80x1276` vertical detector box cutting across 2–3
     * separate speech bubbles in adjacent panels). Unlike [findMultiChildContainerIndices],
     * a narrow strip does not enclose 72% of a wider bubble's area, so we detect it by:
     *  - extreme aspect ratio (`>= 5.0`) and long side `>= 350 px`,
     *  - overlapping at least 2 mutually distinct non-strip boxes (`inter / minArea >= 0.25`),
     *  - spanning at least `1.8x` along its long axis compared to each overlapped box.
     */
    fun findSpanningStripContainerIndices(boxes: List<IntArray>): Set<Int> {
        if (boxes.size < 3) return emptySet()
        val widths = IntArray(boxes.size) { max(0, boxes[it][2] - boxes[it][0]) }
        val heights = IntArray(boxes.size) { max(0, boxes[it][3] - boxes[it][1]) }
        val areas = IntArray(boxes.size) { widths[it] * heights[it] }
        val strips = HashSet<Int>()

        for (i in boxes.indices) {
            val w = widths[i]
            val h = heights[i]
            if (w <= 0 || h <= 0) continue
            val longSide = max(w, h)
            val shortSide = min(w, h)
            if (longSide < 350 || longSide.toFloat() / shortSide.toFloat() < 5.0f) continue
            val isTallStrip = h >= w
            val stripBox = boxes[i]
            val stripArea = areas[i]

            val distinctOverlapped = ArrayList<IntArray>(4)
            for (j in boxes.indices) {
                if (i == j) continue
                val childArea = areas[j]
                if (childArea <= 0) continue
                val childLongAlongStrip = if (isTallStrip) heights[j] else widths[j]
                if (longSide.toFloat() < childLongAlongStrip.toFloat() * 1.8f) continue
                val childBox = boxes[j]
                val inter = intersectionArea(stripBox, childBox)
                if (inter <= 0) continue
                val minArea = min(stripArea, childArea)
                if (inter.toFloat() / minArea.toFloat() < 0.25f) continue

                val overlapsExisting = distinctOverlapped.any { existing ->
                    if (iou(existing, childBox) >= 0.25f) {
                        true
                    } else {
                        val minChildArea = min(bboxArea(existing), childArea)
                        minChildArea > 0 && intersectionArea(existing, childBox).toFloat() / minChildArea.toFloat() >= 0.50f
                    }
                }
                if (!overlapsExisting) {
                    distinctOverlapped.add(childBox)
                    if (distinctOverlapped.size >= 2) {
                        strips.add(i)
                        break
                    }
                }
            }
        }
        return strips
    }
}
