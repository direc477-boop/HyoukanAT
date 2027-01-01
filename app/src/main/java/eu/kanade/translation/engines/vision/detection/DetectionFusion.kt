package eu.kanade.translation.engines.vision.detection

import eu.kanade.translation.engines.vision.ocr.TextLine
import eu.kanade.translation.model.BubbleMaskRle
import eu.kanade.translation.model.Detection
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM-testable detection fusion combining RT-DETR detections with YOLO11
 * bubble segmentation masks and PP-OCRv6 DB line detections.
 *
 * Rescues missed speech bubbles and free-text regions when RT-DETR under-detects
 * while preventing cross-panel/cross-bubble over-merging and isolated SFX spam.
 */
object DetectionFusion {

    private const val MIN_MASK_SCORE = 0.40f
    private const val MIN_MASK_NO_PADDLE_SCORE = 0.50f
    private const val MIN_PADDLE_BUBBLE_SCORE = 0.45f
    private const val MIN_PADDLE_FREE_SCORE = 0.50f
    private const val MIN_SINGLE_LINE_FREE_SCORE = 0.72f
    private const val MIN_SINGLE_LINE_FREE_AREA = 2400
    private const val MIN_SINGLE_LINE_FREE_ASPECT = 2.2f

    fun fuse(
        rtDetrDetections: List<Detection>,
        bubbleMasks: List<BubbleMaskRle>,
        paddleLines: List<TextLine>,
        imgWidth: Int,
        imgHeight: Int,
        panels: List<FloatArray> = emptyList(),
        isDarkPage: Boolean = false,
    ): List<Detection> {
        if (imgWidth <= 0 || imgHeight <= 0) return rtDetrDetections
        if (bubbleMasks.isEmpty() && paddleLines.isEmpty()) return rtDetrDetections

        val minPaddleLineScore = if (isDarkPage) 0.38f else MIN_PADDLE_BUBBLE_SCORE
        val validPaddleLines = paddleLines.filter { line ->
            val w = line.bbox[2] - line.bbox[0]
            val h = line.bbox[3] - line.bbox[1]
            line.meanScore >= minPaddleLineScore && max(w, h) >= 12 && min(w, h) >= 6
        }

        val panelBoxes = panels.mapNotNull { p ->
            if (p.size < 4) {
                null
            } else {
                clampBox(intArrayOf(p[0].toInt(), p[1].toInt(), p[2].toInt(), p[3].toInt()), imgWidth, imgHeight)
            }
        }

        val existingBubbles = rtDetrDetections.filter { it.label == 0 }.toMutableList()
        val bubbleBoxesForSplit = existingBubbles.mapNotNull { clampBox(it.bbox, imgWidth, imgHeight) }

        // Drop oversized 2D free-text mega-boxes (>400x400 or >16% of page) when Paddle lines
        // inside them form 2+ distinct paragraph clusters; step 3 then emits each paragraph cleanly.
        val pageArea = imgWidth.toLong() * imgHeight.toLong()
        val droppedMegaFreeTexts = HashSet<Detection>()
        if (validPaddleLines.size >= 2) {
            for (det in rtDetrDetections) {
                if (det.label != 2) continue
                val db = clampBox(det.bbox, imgWidth, imgHeight) ?: continue
                val dw = db[2] - db[0]
                val dh = db[3] - db[1]
                val dArea = dw.toLong() * dh.toLong()
                if ((dw > 400 && dh > 400) || dArea > pageArea * 16L / 100L) {
                    val insideLines = validPaddleLines.filter { line ->
                        val lArea = boxArea(line.bbox)
                        lArea > 0f && intersectionArea(db, line.bbox) / lArea >= 0.50f
                    }
                    if (insideLines.size >= 2) {
                        val subClusters = clusterLines(insideLines, panelBoxes, bubbleBoxesForSplit)
                        if (subClusters.size >= 2) {
                            droppedMegaFreeTexts.add(det)
                        }
                    }
                }
            }
        }

        val baseDetections = if (droppedMegaFreeTexts.isEmpty()) {
            rtDetrDetections
        } else {
            rtDetrDetections.filterNot { it in droppedMegaFreeTexts }
        }
        val existingTexts = baseDetections.filter { it.label == 1 || it.label == 2 }.toMutableList()
        val addedBubbles = mutableListOf<Detection>()
        val addedTexts = mutableListOf<Detection>()

        // 1. Rescue missed bubbles from bubbleMasks
        for (mask in bubbleMasks) {
            if (mask.score < MIN_MASK_SCORE) continue
            val mb = clampBox(mask.bounds.toIntArray(), imgWidth, imgHeight) ?: continue
            val mw = mb[2] - mb[0]
            val mh = mb[3] - mb[1]
            if (mw < 16 || mh < 16) continue

            val maskArea = mw.toFloat() * mh.toFloat()
            val alreadyCoveredByText = existingTexts.any { t ->
                val tb = t.bbox
                val inter = intersectionArea(mb, tb)
                if (inter <= 0f) return@any false
                val tArea = boxArea(tb)
                val iou = inter / max(1f, maskArea + tArea - inter)
                iou >= 0.25f || (tArea > 0f && inter / tArea >= 0.50f) || (inter / maskArea >= 0.35f)
            }
            if (alreadyCoveredByText) continue

            val overlappingLines = validPaddleLines.filter { line ->
                val lArea = boxArea(line.bbox)
                lArea > 0f && intersectionArea(mb, line.bbox) / lArea >= 0.40f
            }

            if (overlappingLines.isNotEmpty()) {
                val union = unionBox(overlappingLines.map { it.bbox }, pad = 4, clampTo = mb)
                val textDet = Detection(
                    bbox = union,
                    label = 1,
                    score = mask.score,
                    className = "text_bubble_fused",
                )
                addedTexts.add(textDet)
                existingTexts.add(textDet)
                maybeAddBubble(mb, mask.score, existingBubbles, addedBubbles)
            } else if (paddleLines.isEmpty() && mask.score >= MIN_MASK_NO_PADDLE_SCORE) {
                val insetX = (mw * 0.08f).toInt().coerceAtLeast(2)
                val insetY = (mh * 0.08f).toInt().coerceAtLeast(2)
                val x1 = (mb[0] + insetX).coerceAtMost(mb[2] - 2)
                val y1 = (mb[1] + insetY).coerceAtMost(mb[3] - 2)
                val x2 = (mb[2] - insetX).coerceAtLeast(x1 + 2)
                val y2 = (mb[3] - insetY).coerceAtLeast(y1 + 2)
                val textDet = Detection(
                    bbox = intArrayOf(x1, y1, x2, y2),
                    label = 1,
                    score = mask.score,
                    className = "text_bubble_fused",
                )
                addedTexts.add(textDet)
                existingTexts.add(textDet)
                maybeAddBubble(mb, mask.score, existingBubbles, addedBubbles)
            }
        }

        // 2. Rescue orphan RT-DETR label-0 bubbles that have no text detection inside
        for (bubble in rtDetrDetections) {
            if (bubble.label != 0) continue
            val bb = clampBox(bubble.bbox, imgWidth, imgHeight) ?: continue
            val bArea = boxArea(bb)
            if (bArea <= 0f) continue
            val covered = existingTexts.any { t ->
                val inter = intersectionArea(bb, t.bbox)
                if (inter <= 0f) return@any false
                val tArea = boxArea(t.bbox)
                val iou = inter / max(1f, bArea + tArea - inter)
                iou >= 0.20f || (tArea > 0f && inter / tArea >= 0.45f) || (inter / bArea >= 0.30f)
            }
            if (covered) continue

            val overlappingLines = validPaddleLines.filter { line ->
                val lArea = boxArea(line.bbox)
                lArea > 0f && intersectionArea(bb, line.bbox) / lArea >= 0.40f
            }
            if (overlappingLines.isNotEmpty()) {
                val union = unionBox(overlappingLines.map { it.bbox }, pad = 4, clampTo = bb)
                val textDet = Detection(
                    bbox = union,
                    label = 1,
                    score = bubble.score,
                    className = "text_bubble_fused",
                )
                addedTexts.add(textDet)
                existingTexts.add(textDet)
            }
        }

        // 3. Cluster uncovered high-confidence PaddleOCR lines into free-text detections
        val maxAllowedArea = imgWidth.toLong() * imgHeight.toLong() * 18L / 100L
        val minFreeLineScore = if (isDarkPage) 0.42f else MIN_PADDLE_FREE_SCORE
        val uncoveredLines = validPaddleLines.filter { line ->
            if (line.meanScore < minFreeLineScore) return@filter false
            val lArea = boxArea(line.bbox)
            if (lArea <= 0f || lArea > maxAllowedArea) return@filter false
            existingTexts.none { t -> intersectionArea(line.bbox, t.bbox) / lArea >= 0.45f }
        }

        if (uncoveredLines.isNotEmpty()) {
            val bubbleBoxes = existingBubbles.mapNotNull { clampBox(it.bbox, imgWidth, imgHeight) }
            val clusters = clusterLines(uncoveredLines, panelBoxes, bubbleBoxes)
            for (cluster in clusters) {
                val union = unionBox(cluster.map { it.bbox }, pad = 4, clampTo = intArrayOf(0, 0, imgWidth, imgHeight))
                val w = union[2] - union[0]
                val h = union[3] - union[1]
                if (w < 8 || h < 8) continue
                val area = w.toLong() * h.toLong()
                if (area > maxAllowedArea) continue

                val maxScore = cluster.maxOf { it.meanScore }
                if (cluster.size == 1) {
                    val raw = cluster.first().bbox
                    val rw = raw[2] - raw[0]
                    val rh = raw[3] - raw[1]
                    val rawArea = rw.toLong() * rh.toLong()
                    val aspect = max(rw, rh).toFloat() / max(1, min(rw, rh))
                    val passesStandardSingleLine = rawArea >= MIN_SINGLE_LINE_FREE_AREA &&
                        maxScore >= MIN_SINGLE_LINE_FREE_SCORE &&
                        aspect >= MIN_SINGLE_LINE_FREE_ASPECT
                    // Short horizontal story-art dialogue quotes (e.g. "Please...", "W-what?",
                    // "I... I don't know...") have high horizontal aspect ratio (>= 3.0x) and
                    // realistic glyph height (>= 11px), unlike square/tiny manga SFX noise.
                    val passesHorizontalDialogueLine = rw > rh && rh >= 11 && (
                        (aspect >= 3.2f && rawArea >= 1000L && maxScore >= 0.62f) ||
                            (isDarkPage && aspect >= 2.5f && rawArea >= 750L && maxScore >= 0.45f)
                        )
                    if (!passesStandardSingleLine && !passesHorizontalDialogueLine) {
                        continue
                    }
                }

                // Never emit a free-text cluster that overlaps an existing text detection
                val cArea = area.toFloat()
                val overlapsExisting = existingTexts.any { t ->
                    val inter = intersectionArea(union, t.bbox)
                    if (inter <= 0f) return@any false
                    val tArea = boxArea(t.bbox)
                    val iou = inter / max(1f, cArea + tArea - inter)
                    iou >= 0.20f || inter / cArea >= 0.35f
                }
                if (overlapsExisting) continue

                val freeDet = Detection(
                    bbox = union,
                    label = 2,
                    score = maxScore,
                    className = "text_free_fused",
                )
                addedTexts.add(freeDet)
                existingTexts.add(freeDet)
            }
        }

        if (addedBubbles.isEmpty() && addedTexts.isEmpty() && droppedMegaFreeTexts.isEmpty()) return rtDetrDetections
        return baseDetections + addedBubbles + addedTexts
    }

    private fun maybeAddBubble(
        maskBounds: IntArray,
        score: Float,
        existingBubbles: MutableList<Detection>,
        addedBubbles: MutableList<Detection>,
    ) {
        val mArea = boxArea(maskBounds)
        val hasOverlap = existingBubbles.any { b ->
            val inter = intersectionArea(maskBounds, b.bbox)
            val bArea = boxArea(b.bbox)
            val iou = inter / max(1f, mArea + bArea - inter)
            iou >= 0.35f
        }
        if (!hasOverlap) {
            val bubble = Detection(
                bbox = maskBounds.copyOf(),
                label = 0,
                score = score,
                className = "bubble_fused",
            )
            existingBubbles.add(bubble)
            addedBubbles.add(bubble)
        }
    }

    private fun clusterLines(
        lines: List<TextLine>,
        panelBoxes: List<IntArray>,
        bubbleBoxes: List<IntArray>,
    ): List<List<TextLine>> {
        val n = lines.size
        val panelIds = IntArray(n) { idx -> containerIndex(lines[idx].bbox, panelBoxes, minContainment = 0.50f) }
        val bubbleIds = IntArray(n) { idx -> containerIndex(lines[idx].bbox, bubbleBoxes, minContainment = 0.40f) }

        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != r) {
                val next = parent[c]
                parent[c] = r
                c = next
            }
            return r
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        for (i in 0 until n) {
            val a = lines[i].bbox
            val aw = (a[2] - a[0]).toFloat()
            val ah = (a[3] - a[1]).toFloat()
            val aHoriz = aw >= ah
            val pA = panelIds[i]
            val bA = bubbleIds[i]
            for (j in i + 1 until n) {
                val pB = panelIds[j]
                if (pA != -1 && pB != -1 && pA != pB) continue
                val bB = bubbleIds[j]
                if (bA != bB && (bA != -1 || bB != -1)) continue

                val b = lines[j].bbox
                val bw = (b[2] - b[0]).toFloat()
                val bh = (b[3] - b[1]).toFloat()
                val bHoriz = bw >= bh

                val dx = max(0, max(a[0], b[0]) - min(a[2], b[2])).toFloat()
                val dy = max(0, max(a[1], b[1]) - min(a[3], b[3])).toFloat()

                val merge = if (aHoriz && bHoriz) {
                    val refH = max(ah, bh)
                    val minH = max(1f, min(ah, bh))
                    refH <= minH * 2.5f && dx <= refH * 0.65f && dy <= refH * 0.85f
                } else if (!aHoriz && !bHoriz) {
                    val refW = max(aw, bw)
                    val minW = max(1f, min(aw, bw))
                    refW <= minW * 2.5f && dy <= refW * 0.65f && dx <= refW * 0.85f
                } else {
                    val ref = min(min(aw, ah), min(bw, bh))
                    dx <= ref * 0.35f && dy <= ref * 0.35f
                }
                if (merge) {
                    val ux1 = min(a[0], b[0])
                    val uy1 = min(a[1], b[1])
                    val ux2 = max(a[2], b[2])
                    val uy2 = max(a[3], b[3])
                    val unionArea = (ux2 - ux1).toFloat() * (uy2 - uy1).toFloat()
                    val sumArea = aw * ah + bw * bh
                    if (dx <= 0f || dy <= 0f || unionArea <= sumArea * 3.2f) {
                        union(i, j)
                    }
                }
            }
        }

        val groups = LinkedHashMap<Int, MutableList<TextLine>>()
        for (i in 0 until n) {
            groups.getOrPut(find(i)) { mutableListOf() }.add(lines[i])
        }
        return groups.values.toList()
    }

    private fun containerIndex(box: IntArray, containers: List<IntArray>, minContainment: Float): Int {
        if (containers.isEmpty()) return -1
        val area = boxArea(box)
        if (area <= 0f) return -1
        var bestIdx = -1
        var bestRatio = minContainment
        for (i in containers.indices) {
            val ratio = intersectionArea(box, containers[i]) / area
            if (ratio >= bestRatio) {
                bestRatio = ratio
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun clampBox(box: IntArray, imgW: Int, imgH: Int): IntArray? {
        if (box.size < 4) return null
        val x1 = box[0].coerceIn(0, imgW)
        val y1 = box[1].coerceIn(0, imgH)
        val x2 = box[2].coerceIn(0, imgW)
        val y2 = box[3].coerceIn(0, imgH)
        if (x2 <= x1 || y2 <= y1) return null
        return intArrayOf(x1, y1, x2, y2)
    }

    private fun unionBox(boxes: List<IntArray>, pad: Int, clampTo: IntArray): IntArray {
        var x1 = Int.MAX_VALUE
        var y1 = Int.MAX_VALUE
        var x2 = Int.MIN_VALUE
        var y2 = Int.MIN_VALUE
        for (b in boxes) {
            if (b[0] < x1) x1 = b[0]
            if (b[1] < y1) y1 = b[1]
            if (b[2] > x2) x2 = b[2]
            if (b[3] > y2) y2 = b[3]
        }
        return intArrayOf(
            (x1 - pad).coerceIn(clampTo[0], clampTo[2]),
            (y1 - pad).coerceIn(clampTo[1], clampTo[3]),
            (x2 + pad).coerceIn(clampTo[0], clampTo[2]),
            (y2 + pad).coerceIn(clampTo[1], clampTo[3]),
        )
    }

    private fun boxArea(b: IntArray): Float =
        max(0, b[2] - b[0]).toFloat() * max(0, b[3] - b[1]).toFloat()

    private fun intersectionArea(a: IntArray, b: IntArray): Float {
        val ix1 = max(a[0], b[0])
        val iy1 = max(a[1], b[1])
        val ix2 = min(a[2], b[2])
        val iy2 = min(a[3], b[3])
        if (ix2 <= ix1 || iy2 <= iy1) return 0f
        return (ix2 - ix1).toFloat() * (iy2 - iy1).toFloat()
    }
}
