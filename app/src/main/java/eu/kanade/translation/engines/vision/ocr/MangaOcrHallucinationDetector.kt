package eu.kanade.translation.engines.vision.ocr

import kotlin.math.max
import kotlin.math.min

/**
 * Guards [MangaOcrEngine] against autoregressive repetition loops and routes
 * extreme aspect-ratio free-text regions (tall narration strips, wide SNS/UI
 * cards) to PaddleOCR v6 where 224x224 squashing would distort glyphs.
 */
internal object MangaOcrHallucinationDetector {

    private val excessivePunctuationRunRe = Regex("[.\u3002\u30FB\u2026\u30FC\u2015\\-]{10,}")
    private val singleCharRunRe = Regex("(.)\\1{7,}")
    private val whitespaceRe = Regex("\\s+")

    fun isLikelyHallucination(text: String): Boolean {
        val stripped = whitespaceRe.replace(text, "")
        if (stripped.length < 8) return false
        if (singleCharRunRe.containsMatchIn(stripped)) return true
        if (excessivePunctuationRunRe.containsMatchIn(stripped)) return true

        val maxMotifLen = min(12, stripped.length / 3)
        for (k in 2..maxMotifLen) {
            val minRepeats = if (k == 2) 4 else 3
            if (hasConsecutiveRepeats(stripped, k, minRepeats)) return true
        }
        return false
    }

    /**
     * Routes tall/wide free-text (`label == 2`) blocks to PaddleOCR v6 so
     * MangaOCR never squashes long vertical narration strips (`161x898`) or wide
     * horizontal SNS/UI cards (`701x113`) into 224x224. Speech bubbles (`label == 1`)
     * remain on MangaOCR.
     */
    fun shouldPreferPaddleForRegion(boxWidth: Float, boxHeight: Float, label: Int): Boolean {
        if (label != 2) return false
        val maxDim = max(boxWidth, boxHeight)
        val minDim = max(1f, min(boxWidth, boxHeight))
        return maxDim >= 360f && (maxDim / minDim) >= 2.2f
    }

    private fun hasConsecutiveRepeats(s: String, motifLen: Int, minRepeats: Int): Boolean {
        val neededLen = motifLen * minRepeats
        if (s.length < neededLen) return false
        val limit = s.length - neededLen
        for (start in 0..limit) {
            var allMatch = true
            for (rep in 1 until minRepeats) {
                val offset = start + rep * motifLen
                for (j in 0 until motifLen) {
                    if (s[start + j] != s[offset + j]) {
                        allMatch = false
                        break
                    }
                }
                if (!allMatch) break
            }
            if (allMatch) return true
        }
        return false
    }
}
