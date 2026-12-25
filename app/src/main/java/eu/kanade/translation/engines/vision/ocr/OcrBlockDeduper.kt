package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.model.TranslationBlock

object OcrBlockDeduper {

    /**
     * Drop overlapping [TranslationBlock]s that describe the same text region,
     * keeping the higher-score block.
     *
     * This closes gaps left by the recognition engines' own dedupe stages:
     * identical-text checks miss overlaps with different OCR text, bubble-scoped
     * checks miss blocks without a shared parent, and full-page ML Kit has no
     * dedupe stage. Without this pass, overlapping blocks reach the renderer and
     * their translated text is drawn on top of itself.
     *
     * "Same region" is decided by [BoxGeometry.isGeometricDuplicate] and the
     * shared [BoxGeometry.TEXT_DEDUP_THRESHOLDS]. It is label-, parent-, and
     * text-agnostic. The high overlap thresholds leave distinct bubbles that
     * merely touch intact.
     *
     * Blocks are dropped rather than merged because merging changes the
     * translation unit and reading order. Equal scores keep the earlier block.
     * This function does not mutate [blocks] and returns a new list.
     */
    fun dedupeGeometricOverlaps(blocks: List<TranslationBlock>): List<TranslationBlock> {
        if (blocks.size < 2) return blocks.toList()
        val validIndexed = blocks.mapIndexedNotNull { idx, b ->
            val box = b.toIntBox()
            if (box != null && box.isValid()) idx to box else null
        }
        val multiChildBlockSet = if (validIndexed.size >= 3) {
            val containerLocalIndices = BoxGeometry.findMultiChildContainerIndices(validIndexed.map { it.second })
            containerLocalIndices.mapTo(HashSet()) { blocks[validIndexed[it].first] }
        } else {
            emptySet()
        }
        val eligible = if (multiChildBlockSet.isEmpty()) blocks else blocks.filterNot { it in multiChildBlockSet }
        if (eligible.size < 2) return eligible.toList()

        // Highest score first wins overlaps; stable sort keeps reading order on ties.
        val ordered = eligible.sortedByDescending { it.score }
        val kept = ArrayList<TranslationBlock>(eligible.size)
        for (candidate in ordered) {
            val candidateBox = candidate.toIntBox()
            if (candidateBox == null || !candidateBox.isValid()) {
                // Degenerate box — keep rather than drop on a check we can't evaluate.
                kept.add(candidate)
                continue
            }
            val isDuplicateOfKept = kept.any { keptBlock ->
                val keptBox = keptBlock.toIntBox()
                keptBox != null &&
                    keptBox.isValid() &&
                    (
                        BoxGeometry.isGeometricDuplicate(candidateBox, keptBox, BoxGeometry.TEXT_DEDUP_THRESHOLDS) ||
                            isSameBubbleOverlap(candidate, candidateBox, keptBlock, keptBox) ||
                            isStrongTextBoxOverlap(candidateBox, keptBox)
                        )
            }
            if (!isDuplicateOfKept) kept.add(candidate)
        }
        // Re-filter by the original order so survivors keep detector reading order.
        return eligible.filter { it in kept }
    }

    /**
     * Cross-label overlap guard: catches cases where one detection is bubble text
     * (`label == 1`) and a second overlapping detection is free-text (`label == 2`,
     * no parentBox) covering the same words (`IoU >= 0.45` or `containment >= 0.72`).
     */
    private fun isStrongTextBoxOverlap(aBox: IntArray, bBox: IntArray): Boolean {
        if (BoxGeometry.iou(aBox, bBox) >= 0.45f) return true
        val minArea = minOf(BoxGeometry.bboxArea(aBox), BoxGeometry.bboxArea(bBox))
        return minArea > 0 && BoxGeometry.intersectionArea(aBox, bBox).toFloat() / minArea.toFloat() >= 0.72f
    }

    /**
     * When two detections share the exact same speech bubble parent (`parentIoU >= 0.80`),
     * use a tighter overlap threshold (`IoU >= 0.35` or `containment >= 0.65`) so two
     * partial reads of the same bubble never get rendered on top of each other.
     */
    private fun isSameBubbleOverlap(
        a: TranslationBlock,
        aBox: IntArray,
        b: TranslationBlock,
        bBox: IntArray,
    ): Boolean {
        val aParent = a.toParentIntBox() ?: return false
        val bParent = b.toParentIntBox() ?: return false
        if (BoxGeometry.iou(aParent, bParent) < 0.80f) return false
        if (BoxGeometry.iou(aBox, bBox) >= 0.35f) return true
        val minArea = minOf(BoxGeometry.bboxArea(aBox), BoxGeometry.bboxArea(bBox))
        return minArea > 0 && BoxGeometry.intersectionArea(aBox, bBox).toFloat() / minArea.toFloat() >= 0.65f
    }

    private fun TranslationBlock.toParentIntBox(): IntArray? =
        if (parentWidth <= 0f || parentHeight <= 0f) {
            null
        } else {
            intArrayOf(
                parentX.toInt(),
                parentY.toInt(),
                (parentX + parentWidth).toInt(),
                (parentY + parentHeight).toInt(),
            ).takeIf { it.isValid() }
        }

    private fun TranslationBlock.toIntBox(): IntArray? =
        if (width <= 0f || height <= 0f) {
            null
        } else {
            intArrayOf(x.toInt(), y.toInt(), (x + width).toInt(), (y + height).toInt())
        }

    private fun IntArray.isValid(): Boolean =
        size >= 4 && this[2] > this[0] && this[3] > this[1]
}
