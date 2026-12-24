package eu.kanade.translation.engines.inpainting

import eu.kanade.translation.engines.vision.ocr.BoxGeometry
import eu.kanade.translation.model.InpaintMaskBox
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.StageStatus
import eu.kanade.translation.model.TranslationBlock
import kotlin.math.max

/**
 * builds the regions the inpainter must erase for one page.
 *
 * Two entry points, one source of truth:
 *  - [computeMask] is called ONCE at OCR time (before translation/watermark
 *    filtering) to capture a durable mask, persisted on
 *    [PageTranslation.inpaintMaskBoxes].
 *  - [build] is called at inpaint time. It returns the persisted mask when
 *    present (the resume path, where transient `allTextDetections` is lost) and
 *    otherwise recomputes from live `blocks` + `allTextDetections`.
 *
 * Why a durable mask matters: detector-only regions (filtered out of OCR) and
 * watermark regions (removed from `blocks` after translate) both vanish from
 * `blocks` before inpaint on the resume path, so deriving the mask from
 * `blocks` alone then would leave source text/watermarks visible. Capturing the
 * full erase set at OCR time and persisting it closes that hole.
 */
object PageInpaintingPlanner {

    data class InpaintingInput(
        val boxes: List<IntArray>,
        val labels: List<Int>,
        val extraDetectorCount: Int,
        val source: MaskSource,
    ) {
        val isEmpty: Boolean
            get() = boxes.isEmpty()
    }

    /** Where [InpaintingInput.boxes] came from — surfaced for diagnostics. */
    enum class MaskSource {
        /** Mask was loaded from the persisted [PageTranslation.inpaintMaskBoxes]. */
        PERSISTED,

        /** Mask was recomputed from live blocks + allTextDetections (fresh path). */
        RECOMPUTED,
    }

    /**
     * Builds the inpaint input at inpaint time. Prefers the persisted mask
     * ([PageTranslation.inpaintMaskBoxes]); only recomputes when no persisted
     * mask exists (the fresh single-page path, where `allTextDetections` is
     * still populated in memory).
     */
    fun build(pageTranslation: PageTranslation): InpaintingInput {
        val persisted = pageTranslation.inpaintMaskBoxes
        val raw = if (persisted.isNotEmpty()) {
            val boxes = persisted.map { it.toIntArray() }
            val extraDetectorCount = persisted.count { it.label == DETECTOR_TEXT_LABEL }
            InpaintingInput(
                boxes = boxes,
                labels = persisted.map { it.label },
                extraDetectorCount = extraDetectorCount,
                source = MaskSource.PERSISTED,
            )
        } else {
            recomputeFromLiveDetections(pageTranslation)
        }
        return filterUntranslatedBlocks(raw, pageTranslation)
    }

    /**
     * Safety net: when translation has already run, never erase a block whose
     * translation ended up blank (leaving an empty hole over original art/text).
     * Watermarks removed from [PageTranslation.blocks] are untouched.
     */
    private fun filterUntranslatedBlocks(
        input: InpaintingInput,
        pageTranslation: PageTranslation,
    ): InpaintingInput {
        if (input.isEmpty) return input
        val translationCompleted = pageTranslation.translationStatus == StageStatus.READY ||
            pageTranslation.blocks.any { it.translation.isNotBlank() }
        if (!translationCompleted) return input

        val untranslated = pageTranslation.blocks.filter { it.translation.isBlank() }
        if (untranslated.isEmpty()) return input

        val translatedBlocks = pageTranslation.blocks.filter { it.translation.isNotBlank() }
        val translatedTextBoxes = translatedBlocks.mapNotNull { blockTextBox(it) }
        val translatedParentBoxes = translatedBlocks
            .filter { it.parentWidth > 0f && it.parentHeight > 0f }
            .map { parentBox(it) }
            .filterValid()

        val skipTextBoxes = untranslated.mapNotNull { blockTextBox(it) }
        val skipBubbleBoxes = untranslated
            .filter { it.parentWidth > 0f && it.parentHeight > 0f }
            .map { parentBox(it) }
            .filterValid()
            .filter { bubble ->
                translatedParentBoxes.none { BoxGeometry.iou(bubble, it) >= 0.60f } &&
                    translatedTextBoxes.none { BoxGeometry.iou(bubble, it) >= 0.25f }
            }

        val keptBoxes = ArrayList<IntArray>(input.boxes.size)
        val keptLabels = ArrayList<Int>(input.labels.size)
        var keptExtra = 0
        for (i in input.boxes.indices) {
            val box = input.boxes[i]
            val label = input.labels[i]
            val matchesSkippedBubble = label == BUBBLE_LABEL &&
                skipBubbleBoxes.any { BoxGeometry.iou(box, it) >= 0.85f }
            val matchesSkippedText = label != BUBBLE_LABEL &&
                skipTextBoxes.any { BoxGeometry.iou(box, it) >= 0.60f } &&
                translatedTextBoxes.none { BoxGeometry.iou(box, it) >= 0.40f }
            if (matchesSkippedBubble || matchesSkippedText) continue
            keptBoxes.add(box)
            keptLabels.add(label)
            if (label == DETECTOR_TEXT_LABEL) keptExtra++
        }
        return InpaintingInput(
            boxes = keptBoxes,
            labels = keptLabels,
            extraDetectorCount = keptExtra,
            source = input.source,
        )
    }

    private fun parentBox(block: TranslationBlock): IntArray = intArrayOf(
        block.parentX.toInt(),
        block.parentY.toInt(),
        (block.parentX + block.parentWidth).toInt(),
        (block.parentY + block.parentHeight).toInt(),
    )

    /**
     * Captures the durable erase mask from the recognition result. Call once, at
     * the end of [PageRecognitionEngine.analyze], and persist onto
     * [PageTranslation.inpaintMaskBoxes]. Computing here (not at inpaint time)
     * is what makes the mask survive translation-stage block removal and process death.
     *
     * Render-aware erase: the mask is built only from blocks whose OCR text was
     * READ (non-blank). An unread region (low-conf-blanked or organically-empty
     * OCR) contributes NEITHER its text box nor its bubble box, so its ORIGINAL
     * pixels stay visible instead of being erased to an empty void. Watermark
     * blocks still carry text here (removed later) and detector-only boxes are
     * disjoint from any OCR block, so both are erased as before. Does NOT
     * consult `block.translation` (translation hasn't run at OCR time), so it is
     * immune to the watermark-block-removal ordering.
     */
    fun computeMask(pageTranslation: PageTranslation): List<InpaintMaskBox> {
        val blocks = pageTranslation.blocks
        val readable = blocks.filter { it.text.isNotBlank() }

        val bubbleBoxes = readable
            .filter { it.parentWidth > 0f && it.parentHeight > 0f }
            .map { block ->
                intArrayOf(
                    block.parentX.toInt(),
                    block.parentY.toInt(),
                    (block.parentX + block.parentWidth).toInt(),
                    (block.parentY + block.parentHeight).toInt(),
                )
            }
            .filterValid()
            .distinctBy { it.toList() }

        val textBoxLabels = readable
            .mapNotNull { block -> blockTextBox(block)?.let { it to block.label } }
        val textBoxes = textBoxLabels.map { it.first }

        // Overlap reference = ALL OCR block boxes (readable AND blank): a detector
        // box overlapping a blank-text block must NOT be re-added, or it would
        // re-erase exactly the region deliberately preserved above.
        val allOcrBoxes = blocks.mapNotNull { blockTextBox(it) }
        val extraDetectorBoxes = pageTranslation.allTextDetections
            .map { it.bbox }
            .filterValid()
            .filter { detBox ->
                val expanded = intArrayOf(
                    max(0, detBox[0] - DETECTOR_OVERLAP_PAD),
                    max(0, detBox[1] - DETECTOR_OVERLAP_PAD),
                    detBox[2] + DETECTOR_OVERLAP_PAD,
                    detBox[3] + DETECTOR_OVERLAP_PAD,
                )
                allOcrBoxes.none { ocrBox ->
                    BoxGeometry.iou(expanded, ocrBox) > DETECTOR_OCR_IOU_THRESHOLD
                }
            }
            .distinctBy { it.toList() }

        val mask = mutableListOf<InpaintMaskBox>()
        bubbleBoxes.forEach { box ->
            mask.add(InpaintMaskBox(box[0], box[1], box[2], box[3], BUBBLE_LABEL))
        }
        textBoxLabels.forEach { (box, label) ->
            mask.add(InpaintMaskBox(box[0], box[1], box[2], box[3], label))
        }
        extraDetectorBoxes.forEach { box ->
            mask.add(InpaintMaskBox(box[0], box[1], box[2], box[3], DETECTOR_TEXT_LABEL))
        }
        return mask
    }

    /**
     * Live (non-resume) path: derive the mask from the in-memory
     * [PageTranslation.blocks] + [PageTranslation.allTextDetections]. This is
     * byte-equivalent to [computeMask]; it exists only because [build] must
     * return [InpaintingInput] (IntArrays for the inpainter API) rather than
     * the serializable [InpaintMaskBox] list, and the fresh path skips the
     * intermediate persisted form.
     */
    private fun recomputeFromLiveDetections(pageTranslation: PageTranslation): InpaintingInput {
        val blocks = pageTranslation.blocks
        // Render-aware: mirror computeMask exactly (byte-equivalent semantics).
        val readable = blocks.filter { it.text.isNotBlank() }

        val bubbleBoxes = readable
            .filter { it.parentWidth > 0f && it.parentHeight > 0f }
            .map { block ->
                intArrayOf(
                    block.parentX.toInt(),
                    block.parentY.toInt(),
                    (block.parentX + block.parentWidth).toInt(),
                    (block.parentY + block.parentHeight).toInt(),
                )
            }
            .filterValid()
            .distinctBy { it.toList() }

        val textBoxLabels = readable
            .mapNotNull { block -> blockTextBox(block)?.let { it to block.label } }
        val textBoxes = textBoxLabels.map { it.first }

        val allOcrBoxes = blocks.mapNotNull { blockTextBox(it) }
        val extraDetectorBoxes = pageTranslation.allTextDetections
            .map { it.bbox }
            .filterValid()
            .filter { detBox ->
                val expanded = intArrayOf(
                    max(0, detBox[0] - DETECTOR_OVERLAP_PAD),
                    max(0, detBox[1] - DETECTOR_OVERLAP_PAD),
                    detBox[2] + DETECTOR_OVERLAP_PAD,
                    detBox[3] + DETECTOR_OVERLAP_PAD,
                )
                allOcrBoxes.none { ocrBox ->
                    BoxGeometry.iou(expanded, ocrBox) > DETECTOR_OCR_IOU_THRESHOLD
                }
            }
            .distinctBy { it.toList() }

        val boxes = bubbleBoxes + textBoxes + extraDetectorBoxes
        val labels = List(bubbleBoxes.size) { BUBBLE_LABEL } +
            textBoxLabels.map { it.second } +
            List(extraDetectorBoxes.size) { DETECTOR_TEXT_LABEL }

        return InpaintingInput(
            boxes = boxes,
            labels = labels,
            extraDetectorCount = extraDetectorBoxes.size,
            source = MaskSource.RECOMPUTED,
        )
    }

    private fun blockTextBox(block: TranslationBlock): IntArray? {
        val box = intArrayOf(
            block.x.toInt(),
            block.y.toInt(),
            (block.x + block.width).toInt(),
            (block.y + block.height).toInt(),
        )
        return if (box.isValid()) box else null
    }

    private fun List<IntArray>.filterValid(): List<IntArray> =
        filter { it.isValid() }

    private fun IntArray.isValid(): Boolean =
        size >= 4 && this[2] > this[0] && this[3] > this[1]

    private const val BUBBLE_LABEL = 0
    private const val DETECTOR_TEXT_LABEL = 2
    private const val DETECTOR_OVERLAP_PAD = 3
    private const val DETECTOR_OCR_IOU_THRESHOLD = 0.4f
}
