package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.model.Detection
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TranslationBlock
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import kotlin.math.max
import kotlin.math.min

internal data class RecognizedBlock(
    val detection: Detection,
    val block: TranslationBlock,
)

/**
 * carrier for analyze()'s native critical-section output. The
 * detect + OCR loop runs under [nativeGuard] and returns this so the
 * post-lock dedupe/assembly (removePostOcrDuplicateBlocks, blocks.addAll)
 * runs outside the native lock — it is pure Kotlin and need not block close().
 */
internal data class RecognizedAnalyzeResult(
    val pageTranslation: PageTranslation,
    val recognizedBlocks: MutableList<RecognizedBlock>,
)

/**
 * Deduplicates recognized blocks and resolves parent-bubble geometry from
 * detection and bounding-box data. It is also shared by
 * `OnnxPageTextDetector`.
 */
internal object OcrBlockDeduplication {

    private const val MIN_PARENT_TEXT_OVERLAP_FRACTION = 0.20f

    internal fun suppressCrossLabelDuplicates(
        textDetections: List<Detection>,
        bubbles: List<Detection>,
    ): List<Detection> {
        if (textDetections.size < 2) return textDetections
        val parentMap = mutableMapOf<Int, Detection?>()
        for (det in textDetections) {
            val cx = (det.bbox[0] + det.bbox[2]) / 2.0
            val cy = (det.bbox[1] + det.bbox[3]) / 2.0
            val parent = bubbles
                .filter { b -> cx >= b.bbox[0] && cx <= b.bbox[2] && cy >= b.bbox[1] && cy <= b.bbox[3] }
                .minByOrNull { (it.bbox[2] - it.bbox[0]) * (it.bbox[3] - it.bbox[1]) }
            parentMap[System.identityHashCode(det)] = parent
        }
        val keep = textDetections.toMutableList()
        val toRemove = mutableSetOf<Detection>()
        for (i in keep.indices) {
            if (keep[i] in toRemove) continue
            val parentI = parentMap[System.identityHashCode(keep[i])]
            if (parentI == null) continue
            for (j in i + 1 until keep.size) {
                if (keep[j] in toRemove) continue
                val parentJ = parentMap[System.identityHashCode(keep[j])]
                if (parentJ !== parentI) continue
                if (keep[i].label == keep[j].label) continue
                val iou = BoxGeometry.iou(keep[i].bbox, keep[j].bbox)
                if (iou > 0.3f) {
                    val victim = if (keep[i].score < keep[j].score) keep[i] else keep[j]
                    toRemove.add(victim)
                }
            }
        }
        if (toRemove.isNotEmpty()) {
            keep.removeAll(toRemove)
            logcat(LogPriority.INFO) {
                "Cross-label suppression removed ${toRemove.size} overlapping detections"
            }
        }
        return keep
    }

    internal fun dedupeTextDetections(
        textDetections: List<Detection>,
        bubbles: List<Detection>,
    ): List<Detection> {
        if (textDetections.size < 2) return textDetections

        val parentMap = textDetections.associateWith { findParentBubble(it, bubbles) }
        val removed = mutableSetOf<Detection>()
        if (textDetections.size >= 3) {
            val allBoxes = textDetections.map { it.bbox }
            val containerIndices = BoxGeometry.findMultiChildContainerIndices(allBoxes)
            for (idx in containerIndices) {
                removed.add(textDetections[idx])
            }
            val stripIndices = BoxGeometry.findSpanningStripContainerIndices(allBoxes)
            for (idx in stripIndices) {
                removed.add(textDetections[idx])
            }
        }
        for (label in setOf(1, 2)) {
            val candidates = textDetections
                .filter { it.label == label && it !in removed }
                .sortedWith(compareByDescending<Detection> { parentContainmentScore(it, parentMap[it]) }.thenByDescending { it.score })
            val kept = mutableListOf<Detection>()
            for (det in candidates) {
                if (kept.any { isTextBoxDuplicate(det.bbox, it.bbox) }) {
                    removed.add(det)
                } else {
                    kept.add(det)
                }
            }
        }

        if (removed.isEmpty()) return textDetections
        logcat(LogPriority.INFO) { "Geometric OCR dedupe removed ${removed.size} same-label text boxes before OCR" }
        return textDetections.filter { it !in removed }
    }

    internal fun removePostOcrDuplicateBlocks(blocks: List<RecognizedBlock>): List<RecognizedBlock> {
        if (blocks.size < 2) return blocks
        val keep = blocks.toMutableList()
        val removed = mutableSetOf<RecognizedBlock>()
        for (i in keep.indices) {
            if (keep[i] in removed) continue
            val textI = normalizeOcrText(keep[i].block.text)
            if (textI.isBlank()) continue
            for (j in i + 1 until keep.size) {
                if (keep[j] in removed) continue
                if (textI != normalizeOcrText(keep[j].block.text)) continue
                if (!isTextBoxDuplicate(keep[i].detection.bbox, keep[j].detection.bbox)) continue
                val victim = if (keep[i].detection.score < keep[j].detection.score) keep[i] else keep[j]
                removed.add(victim)
            }
        }
        if (removed.isEmpty()) return blocks
        keep.removeAll(removed)
        logcat(LogPriority.INFO) { "Post-OCR duplicate removal dropped ${removed.size} repeated text blocks" }
        return keep
    }

    internal fun findParentBubble(det: Detection, bubbles: List<Detection>): Detection? {
        val cx = (det.bbox[0] + det.bbox[2]) / 2.0
        val cy = (det.bbox[1] + det.bbox[3]) / 2.0
        return bubbles
            .filter { b -> cx >= b.bbox[0] && cx <= b.bbox[2] && cy >= b.bbox[1] && cy <= b.bbox[3] }
            .minByOrNull { (it.bbox[2] - it.bbox[0]) * (it.bbox[3] - it.bbox[1]) }
    }

    internal fun parentContainmentScore(det: Detection, parent: Detection?): Float {
        val parentBox = parent?.bbox ?: return 0f
        val area = BoxGeometry.bboxArea(det.bbox)
        if (area <= 0) return 0f
        return BoxGeometry.intersectionArea(det.bbox, parentBox).toFloat() / area.toFloat()
    }

    internal fun normalizeOcrText(text: String): String = text
        .lowercase()
        .filterNot { it.isWhitespace() || it.isISOControl() }

    internal fun isTextBoxDuplicate(a: IntArray, b: IntArray): Boolean =
        BoxGeometry.isGeometricDuplicate(a, b, BoxGeometry.TEXT_DEDUP_THRESHOLDS)

    internal fun trimParentBbox(
        parent: IntArray,
        textBbox: IntArray,
        siblingBubbles: List<IntArray>,
    ): IntArray {
        var px1 = parent[0]
        var py1 = parent[1]
        var px2 = parent[2]
        var py2 = parent[3]
        val tx1 = textBbox[0]
        val ty1 = textBbox[1]
        val tx2 = textBbox[2]
        val ty2 = textBbox[3]

        for (sib in siblingBubbles) {
            val sx1 = sib[0]
            val sy1 = sib[1]
            val sx2 = sib[2]
            val sy2 = sib[3]
            if (sib.contentEquals(parent)) continue

            val sibArea = max(0, sx2 - sx1) * max(0, sy2 - sy1)
            if (sibArea == 0) continue
            val inter = BoxGeometry.intersectionArea(intArrayOf(px1, py1, px2, py2), sib)
            if (inter < 0.45f * sibArea) continue

            val scx = (sx1 + sx2) / 2.0
            val scy = (sy1 + sy2) / 2.0
            val tcx = (tx1 + tx2) / 2.0
            val tcy = (ty1 + ty2) / 2.0

            val overlapX = min(px2, sx2) - max(px1, sx1)
            val overlapY = min(py2, sy2) - max(py1, sy1)
            if (overlapX <= 0 || overlapY <= 0) continue

            if (overlapX < overlapY) {
                if (scx < tcx) {
                    val newX1 = sx2 + 2
                    val pad = max(4, (0.05 * (px2 - newX1)).toInt())
                    if (newX1 + pad <= tx1) px1 = newX1
                } else if (scx > tcx) {
                    val newX2 = sx1 - 2
                    val pad = max(4, (0.05 * (newX2 - px1)).toInt())
                    if (newX2 - pad >= tx2) px2 = newX2
                }
            } else {
                if (scy < tcy) {
                    val newY1 = sy2 + 2
                    val pad = max(4, (0.05 * (py2 - newY1)).toInt())
                    if (newY1 + pad <= ty1) py1 = newY1
                } else if (scy > tcy) {
                    val newY2 = sy1 - 2
                    val pad = max(4, (0.05 * (newY2 - py1)).toInt())
                    if (newY2 - pad >= ty2) py2 = newY2
                }
            }
        }

        if (px1 >= px2 || py1 >= py2) return parent
        if (px1 > tx1 + 1 || py1 > ty1 + 1 || px2 < tx2 - 1 || py2 < ty2 - 1) return parent

        return intArrayOf(px1, py1, px2, py2)
    }

    internal fun selectParentBubble(
        detection: Detection,
        textBbox: IntArray,
        bubbles: List<Detection>,
        centerX: Double,
        centerY: Double,
    ): Detection? {
        if (detection.label != 1 && detection.label != 2) return null
        val textArea = max(1, textBbox[2] - textBbox[0]) * max(1, textBbox[3] - textBbox[1])

        // For label=2 (text_free / SFX / edge whispers), only bind to a parent
        // bubble when the text sits deeply inside it AND is not a tiny rim label
        // grazing a giant dialogue balloon (prevents edge SFX like "Whisper" from
        // hijacking the balloon's layout box and rendering giant text over dialogue).
        if (detection.label == 2) {
            return bubbles
                .mapNotNull { bubble ->
                    val bubbleArea = max(1, bubble.bbox[2] - bubble.bbox[0]) * max(1, bubble.bbox[3] - bubble.bbox[1])
                    val overlap = BoxGeometry.intersectionArea(textBbox, bubble.bbox)
                    val interiorEnough = overlap >= textArea * FREE_TEXT_PARENT_MIN_OVERLAP
                    val proportionalEnough = textArea >= bubbleArea * FREE_TEXT_PARENT_MIN_AREA_RATIO
                    if (interiorEnough && proportionalEnough) bubble to overlap else null
                }
                .maxWithOrNull(compareBy<Pair<Detection, Int>> { it.second }.thenBy { it.first.score })
                ?.first
        }

        val containing = bubbles
            .filter { b ->
                centerX >= b.bbox[0] &&
                    centerX <= b.bbox[2] &&
                    centerY >= b.bbox[1] &&
                    centerY <= b.bbox[3]
            }
            .minByOrNull {
                (it.bbox[2] - it.bbox[0]) * (it.bbox[3] - it.bbox[1])
            }
        if (containing != null) return containing

        return bubbles
            .mapNotNull { bubble ->
                val overlap = BoxGeometry.intersectionArea(textBbox, bubble.bbox)
                if (overlap >= textArea * MIN_PARENT_TEXT_OVERLAP_FRACTION) bubble to overlap else null
            }
            .maxWithOrNull(compareBy<Pair<Detection, Int>> { it.second }.thenBy { it.first.score })
            ?.first
    }

    private const val FREE_TEXT_PARENT_MIN_OVERLAP = 0.85f
    private const val FREE_TEXT_PARENT_MIN_AREA_RATIO = 0.12f
}
