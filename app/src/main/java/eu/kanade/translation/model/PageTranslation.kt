package eu.kanade.translation.model

import android.graphics.Bitmap
import eu.kanade.translation.model.Detection
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class PageTranslation(
    override var blocks: MutableList<TranslationBlock> = mutableListOf(),
    override var imgWidth: Float = 0f,
    override var imgHeight: Float = 0f,
    override var cleanedImageName: String? = null,
    /** SHA-256 of the exact JPEG bytes named by [cleanedImageName], when verified at publication. */
    override var cleanedImageContentHash: String? = null,
    override var coloredImageName: String? = null,
    /** SHA-256 of the exact JPEG bytes named by [coloredImageName], when verified at publication. */
    override var coloredImageContentHash: String? = null,
    /**
     * The colored image was derived from the ORIGINAL page (colorize-only run),
     * not from an inpainted cleaned image. Drives the reader display gate and
     * [isColorizeOnlyComplete]; a later full translation overwrites it via
     * resetInpaint -> resetColoring.
     */
    override var coloredFromOriginal: Boolean = false,
    /** Engine+variant+tag-config stamp that produced the current colored image; stale stamps force a re-color. */
    override var coloringStamp: String? = null,
    override var coloringFingerprint: String? = null,
    override var ocrArtifactId: String? = null,
    override var recognitionEngine: String? = null,
    override var detectionCount: Int = 0,
    override var ocrBlockCount: Int = 0,
    override var decodeSampleSize: Int = 1,
    override var originalImgWidth: Float = 0f,
    override var originalImgHeight: Float = 0f,
    override var ocrStatus: String = StageStatus.PENDING,
    override var translationStatus: String = StageStatus.PENDING,
    override var inpaintStatus: String = StageStatus.PENDING,
    override var renderStatus: String = StageStatus.PENDING,
    // A coloring failure never fails the page (mirrors the inpaint fallback
    // contract): the reader keeps showing the uncolored translated page.
    override var coloringStatus: String = StageStatus.PENDING,
    override var upscalingStatus: String = StageStatus.PENDING,
    override var ocrError: String? = null,
    override var translationError: String? = null,
    override var inpaintError: String? = null,
    override var renderError: String? = null,
    override var coloringError: String? = null,
    override var updatedAt: Long = 0L,
    override var sourceFileName: String? = null,
    // Defaults preserve compatibility with translation JSON written before
    // generation/version race preconditions were introduced.
    override var runGeneration: Long = 0L,
    override var pageVersion: Long = 0L,
    // Persisted raw per-failure count for diagnostics/back-compat. Do NOT gate
    // exhaustion on this: one attempt can report more than one stage failure.
    // Display/inpaint failures do not charge the translation attempt counter.
    override var retryCount: Int = 0,
    // Incremented when the rendered file's bytes are rewritten. The file name is
    // stable, so UI dedup must not key on the name alone.
    override var inpaintRevision: Int = 0,
    /**
     * The inpainting mode name ("QUALITY" / "FAST") that produced the current
     * cleaned image, or null for pages persisted before this field existed.
     *
     * Unlike [inpaintRevision] (which tracks mask-logic schema changes, not the
     * user-selected mode), this lets a FAST->QUALITY switch invalidate stale
     * FAST cleaned output: the resume gate compares it to the current preference
     * and forces a re-inpaint on mismatch. Null (legacy) is treated as a match
     * so existing chapters are not mass re-translated on the first QUALITY open.
     */
    override var inpaintingModeUsed: String? = null,
    /** Deterministic stage provenance used by ordered batch resume planning. */
    override var sourceFingerprint: String? = null,
    override var detectionFingerprint: String? = null,
    override var ocrFingerprint: String? = null,
    override var inpaintFingerprint: String? = null,
    override var translationFingerprint: String? = null,
    override var layoutFingerprint: String? = null,
    /** Reader-ad-hoc output is displayable but lacks full-chapter context. */
    override var translationOrigin: String? = null,
    /**
     * The translated blocks are ready, but the cleaned-image publication was
     * unavailable. The reader keeps the original image and draws the overlay
     * instead of poisoning inpaint/render truth with a storage failure.
     */
    override var originalImageFallback: Boolean = false,
    /**
     * SERIALIZABLE inpaint mask captured at OCR time.
     *
     * This is the durable record of every region the inpainter must erase: the
     * bubble box + text box of every OCR'd block, the detector-only regions
     * that were NOT OCR'd (filtered by dedupe/suppression but still need
     * erasing), plus any watermark/hidden-text regions. It is computed ONCE at
     * the end of [PageRecognitionEngine.analyze] (see [PageInpaintingPlanner]),
     * so it is independent of:
     *   - translation-stage filtering (watermark blocks are removed AFTER
     *     translate; without this field the resumed inpaint would lose the
     *     boxes and leave watermark text visible), and
     *   - the transient [allTextDetections] list below, which is `@Transient`
     *     and so is lost on serialize/deserialize.
     *
     * Bumping [CURRENT_INPAINT_REVISION] invalidates pre-existing chapters whose
     * persisted mask predates this field (they re-inpaint from a fresh OCR pass).
     */
    override var inpaintMaskBoxes: List<InpaintMaskBox> = emptyList(),
) : PageTranslationView {
    @Transient
    var cleanedBitmap: Bitmap? = null

    @Transient
    var coloredBitmap: Bitmap? = null

    private var errorMessageValue: String? = null

    override var errorMessage: String?
        get() = errorMessageValue
        set(value) {
            errorMessageValue = value
            if (value != null) {
                when {
                    ocrStatus == StageStatus.FAILED -> ocrError = value
                    translationStatus == StageStatus.FAILED -> translationError = value
                    inpaintStatus == StageStatus.FAILED -> inpaintError = value
                    renderStatus == StageStatus.FAILED -> renderError = value
                    coloringStatus == StageStatus.FAILED -> coloringError = value
                    else -> ocrError = value // Default to OCR error if stage is unknown
                }
            } else {
                ocrError = null
                translationError = null
                inpaintError = null
                renderError = null
                coloringError = null
            }
        }

    /** Restores a copied value without re-running the status-based routing setter. */
    internal fun setErrorMessageRaw(value: String?) {
        errorMessageValue = value
    }

    override val activeError: String? get() = ocrError ?: translationError ?: inpaintError ?: renderError ?: coloringError ?: errorMessage

    override fun equals(other: Any?): Boolean = pageTranslationValueEquals(this, other)

    override fun hashCode(): Int = pageTranslationValueHashCode(this)

    override fun toString(): String = pageTranslationValueToString(this)

    /**
     * number of DISTINCT page translation attempts that have ended
     * in a terminal failure for this page. NOT serialized — it is an in-memory
     * counter that resets to its default (0) on store reopen / process restart,
     * so a page that failed in a prior process is not permanently treated as
     * exhausted. This is the correct granularity for retry-exhaustion: an
     * attempt is OCR → inpaint → translate → render for one page, and a single
     * transient failure (the dominant case on the 6 GB / 20-30% heap target per
     * AGENT.md, expected to recover on the next attempt per memory contracts
     * #4/#6/#10) must count as ONE attempt, not one per failed stage.
     *
     * [PageTranslation.hasExhaustedRetries] keys off this, NOT [retryCount].
     * [recordAttemptFailure] increments it exactly once per attempt (see its
     * doc for the "first terminal stage owns the count" rule). Reset to 0 by
     * [PageTranslation.prepareForcedRetry] and by the start-of-attempt gate in
     * [eu.kanade.translation.processing.TranslationProcessor], so manual re-translate can re-admit
     * a failed page.
     *
     * Why @Transient and not persisted: persisting it would recreate the
     * original "one transient failure → permanently blacklisted" bug after a
     * reopen. The transient-heap-pressure failure model requires that a fresh
     * process — with its native pools and heap reclaimed — gets a fresh attempt
     * budget. Diagnostics still see raw per-failure counts via [retryCount].
     */
    @Transient
    override var attemptCount: Int = 0

    /**
     * per-attempt idempotency flag for [recordAttemptFailure].
     * Set true the first time an attempt's terminal failure charges
     * [attemptCount]; reset by [prepareForcedRetry] / [resetAttemptCharge] at
     * the start of a fresh attempt. NOT serialized. See
     * [recordAttemptFailure] for why the guard cannot use [isStageFailed]
     * (callers set the stage FAILED before calling the helper).
     */
    @Transient
    override var attemptCharged: Boolean = false

    /**
     * all text detections from the recognition stage, carried
     * per-page so they survive from analyze() into inpaint() without relying
     * on shared mutable state on the (singleton) recognition engine. This
     * removes a race where concurrent pages overwrote each other's detections.
     *
     * NOT serialized. The durable equivalent is [inpaintMaskBoxes] above; the
     * inpaint planner reads [inpaintMaskBoxes] when present (the resume path)
     * and falls back to recomputing from [allTextDetections] only on the live
     * (non-resumed) path where this field is still populated.
     */
    @Transient
    override var allTextDetections: List<Detection> = emptyList()

    companion object {
        /**
         * Bumped 9 -> 10: the erase mask is now render-aware — a block whose OCR
         * text is blank no longer contributes its box, so unread regions keep
         * their original pixels instead of being erased to an empty void. Pre-10
         * chapters carry a mask computed by the old logic that erases blank-text
         * regions; force them through a fresh OCR + inpaint so the new mask
         * semantics take effect. Earlier: 8 -> 9 added [inpaintMaskBoxes] +
         * detector-only/watermark erase.
         */
        const val CURRENT_INPAINT_REVISION = 10
        val EMPTY = PageTranslation()
    }

    fun resetTranslation() {
        translationStatus = StageStatus.PENDING
        translationError = null
        translationFingerprint = null
        translationOrigin = null
        blocks.forEach {
            it.translation = ""
            it.userEditedAt = null
        }
    }

    fun resetInpaint() {
        inpaintStatus = StageStatus.PENDING
        inpaintError = null
        cleanedImageName = null
        cleanedImageContentHash = null
        originalImageFallback = false
        cleanedBitmap = null
        inpaintRevision = 0
        inpaintingModeUsed = null
        inpaintFingerprint = null
        // The colored image is derived from the cleaned image: a re-inpaint
        // invalidates it.
        resetColoring()
    }

    fun resetColoring() {
        coloringStatus = StageStatus.PENDING
        upscalingStatus = StageStatus.PENDING
        coloringError = null
        coloredImageName = null
        coloredImageContentHash = null
        coloredFromOriginal = false
        coloredBitmap = null
        coloringStamp = null
        coloringFingerprint = null
    }

    fun resetOcr() {
        ocrStatus = StageStatus.PENDING
        ocrError = null
        blocks.clear()
        inpaintMaskBoxes = emptyList()
        detectionCount = 0
        ocrBlockCount = 0
        ocrArtifactId = null
        sourceFingerprint = null
        detectionFingerprint = null
        ocrFingerprint = null
    }
}

/**
 * a single serializable inpaint erase region.
 *
 * Mirrors exactly what the inpainter consumes: an axis-aligned pixel box
 * `[x1, y1, x2, y2]` plus the label the AOT model expects (0 = bubble
 * background, 1 = OCR'd text, 2 = detector-only text). Serialized as part of
 * [PageTranslation.inpaintMaskBoxes] so the mask survives process death /
 * store reopen / batch resume.
 *
 * Deliberately a separate type from [Detection]: a Detection carries score +
 * className which the inpainter does not need, and keeping the persisted shape
 * minimal shrinks the on-disk translation file.
 */
@Serializable
data class InpaintMaskBox(
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val label: Int,
) {
    /** Compact IntArray view for the inpainter's `boxes: List<IntArray>` API. */
    fun toIntArray(): IntArray = intArrayOf(x1, y1, x2, y2)
}

object StageStatus {
    const val PENDING = "PENDING"
    const val RUNNING = "RUNNING"
    const val READY = "READY"
    const val FAILED = "FAILED"
    const val CANCELLED = "CANCELLED"
    const val SKIPPED = "SKIPPED"
    const val TEXTLESS = "TEXTLESS"

    /**
     * the translate stage produced SOME valid translations AND
     * some missing/rejected ones, but NOT zero. Distinct from READY (all
     * blocks translated) and FAILED (none translated). A PARTIAL page is
     * still RENDERED — valid blocks are drawn, the missing regions stay
     * blank on the cleaned image — so a single bad block no longer skips the
     * whole page. Set by [TranslationBlockValidation.applyTo]; the render
     * gates in [eu.kanade.translation.processing.TranslationProcessor] admit READY and PARTIAL alike.
     */
    const val PARTIAL = "PARTIAL"

    /**
     * maximum number of DISTINCT page-translation attempts
     * auto-translate will make for a page before treating it as exhausted
     * ([PageTranslation.hasExhaustedRetries]). Counts attempts, not per-stage
     * failures: a single reader-path attempt that cascades OCR→inpaint→render
     * and fails at inpaint counts as ONE attempt (see
     * [PageTranslation.attemptCount]). Bounds the retry loop so a genuinely
     * broken page (corrupt image, persistent OOM) can't spin forever holding
     * the singleton translator permit, while still recovering the dominant case
     * — a transient heap-pressure failure that recovers on the next attempt
     * after native pools are reclaimed (memory contracts #4/#6/#10).
     *
     * The manual per-page translate button is NOT bound by this: it routes
     * through the reader request with `force = true`,
     * which calls [PageTranslation.prepareForcedRetry] to reset the attempt
     * counter and re-admit the page. So a user can always force another attempt
     * on a page auto-translate has given up on.
     *
     * NOTE: this is NOT serialized through [PageTranslation.attemptCount]
     * (which is `@Transient`), so exhaustion does NOT survive a process
     * restart. That is intentional — see the attemptCount field doc.
     */
    const val MAX_STAGE_RETRIES = 2
}

@Serializable
data class TranslationBlock(
    override var blockId: String? = null,
    override var text: String,
    override var translation: String = "",
    override var width: Float,
    override var height: Float,
    override var x: Float,
    override var y: Float,
    override var symHeight: Float,
    override var symWidth: Float,
    override val angle: Float,
    override val label: Int = 1,
    override val score: Float = 1f,
    override val parentX: Float = 0f,
    override val parentY: Float = 0f,
    override val parentWidth: Float = 0f,
    override val parentHeight: Float = 0f,
    // textColor is re-derived after inpainting; strokeColor/strokeWidth are
    // retained only for serialization backward-compat and are NOT read at render.
    override var textColor: Long = 0xFF000000,
    override var strokeColor: Long = 0xFFFFFFFF,
    override var strokeWidth: Float = 0f,
    override val direction: String = "LTR",
    /**
     * reading-order index of the panel (comic frame) this block
     * was assigned to, or null when the block is spanning / free-floating /
     * orphan / invalid (see PanelAssignment.Category). Only OWNED blocks get a
     * real index. The prompt layer renders page-level context for null, so a
     * confidently-wrong panel index is never produced. Nullable with default
     * null so serialized blocks from older chapters (pre-panel-detector)
     * deserialize cleanly as page-level.
     */
    override val panelIndex: Int? = null,
    /**
     * human-readable panel-assignment category
     * (PanelAssignment.Category.asString(): "owned" / "spanning" /
     * "free_floating" / "orphan" / "invalid" / "none"). Default "none" matches
     * the pre-panel-detector behaviour where the prompt layer treats every
     * block as page-level.
     */
    override val panelAssignment: String = "none",
    /**
     * containment fraction (0..1) of this block's box within its
     * best-matching panel — how much of the block lives inside that panel.
     * Surfaced so the translator can down-weight context for ambiguous
     * (low-containment) assignments. Default 0f for serialized blocks without
     * panel context.
     */
    override val panelContainment: Float = 0f,
    /**
     * stable index of the parent speech bubble this block belongs
     * to, assigned by a parent-bubble grouping pass after panel assignment.
     * Blocks sharing the same (parentX, parentY, parentWidth, parentHeight)
     * get the same index, letting the translator group lines within a bubble
     * for speaker/voice continuity. Null until assigned (default null for
     * serialized blocks from older chapters).
     */
    override val bubbleIndex: Int? = null,
    /**
     * precise YOLO11 segmentation mask for this block.
     * Encoded as RLE for compact persistence. Used by the inpainter
     * (Interior Median Solid Fill) and the layout planner (Symmetrical Growth).
     */
    override val segmentationMask: BubbleMaskRle? = null,
    override var userEditedAt: Long? = null,
) : TranslationBlockView {
    override fun equals(other: Any?): Boolean = translationBlockValueEquals(this, other)

    override fun hashCode(): Int = translationBlockValueHashCode(this)

    override fun toString(): String = translationBlockValueToString(this)
}
