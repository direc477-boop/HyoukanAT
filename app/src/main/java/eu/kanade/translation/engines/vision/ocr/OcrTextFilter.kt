package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.model.TextRecognizerLanguage

object OcrTextFilter {
    private val HORIZONTAL_WHITESPACE_REGEX = Regex("[ \\t]{2,}")
    private val LATIN_PUNCTUATION_PAIR_REGEX = Regex("(?<=\\p{L})([,;:])(?=\\p{L})")
    private val LATIN_EXCLAMATION_QUESTION_REGEX = Regex("([!?])(?=\\p{L})")
    private val STRAY_OCR_ARTIFACT_BEFORE_LETTER_REGEX = Regex("(?<=^|\\s)[|\\\\]+(?=\\p{L})")
    private val STRAY_OCR_PIPE_AFTER_LETTER_REGEX = Regex("(?<=\\p{L})\\|+(?=$|\\s)")
    private val ALL_CAPS_YOUE_TYPO_REGEX = Regex("\\bYOU'E\\b")
    private val MLKIT_MIXED_CASE_YOU_REGEX = Regex("\\bYOu(?=('(?:RE|LL|VE|D))?\\b)")
    private val HONORIFIC_COMMA_TYPO_REGEX = Regex("(?i)\\b(MR|MRS|MS|DR|ST),\\s+(?=\\p{Lu})")
    private val URL_COMMA_TLD_REGEX = Regex("(?i)\\b([a-z0-9-]+),\\s*(com|net|org|io|gg|cc)\\b")
    private val DOUBLE_DOT_ELLIPSIS_REGEX = Regex("(?<!\\.)\\.\\.(?!\\.)")

    fun normalizeRecognizedText(text: String, language: TextRecognizerLanguage): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val cjk = language == TextRecognizerLanguage.JAPANESE ||
            language == TextRecognizerLanguage.CHINESE ||
            language == TextRecognizerLanguage.KOREAN
        if (cjk) return trimmed
        return trimmed
            .replace(STRAY_OCR_ARTIFACT_BEFORE_LETTER_REGEX, "")
            .replace(STRAY_OCR_PIPE_AFTER_LETTER_REGEX, "")
            .replace(MLKIT_MIXED_CASE_YOU_REGEX, "YOU")
            .replace(ALL_CAPS_YOUE_TYPO_REGEX, "YOU'RE")
            .replace(URL_COMMA_TLD_REGEX, "$1.$2")
            .replace(HONORIFIC_COMMA_TYPO_REGEX, "$1. ")
            .replace(DOUBLE_DOT_ELLIPSIS_REGEX, "...")
            .replace(HORIZONTAL_WHITESPACE_REGEX, " ")
            .replace(LATIN_PUNCTUATION_PAIR_REGEX, "$1 ")
            .replace(LATIN_EXCLAMATION_QUESTION_REGEX, "$1 ")
            .trim()
    }

    fun isUsable(text: String): Boolean = text.any { it.isLetter() }

    fun isUsable(text: String, language: TextRecognizerLanguage): Boolean {
        if (text.isEmpty()) return false
        val cjk = language == TextRecognizerLanguage.JAPANESE ||
            language == TextRecognizerLanguage.CHINESE ||
            language == TextRecognizerLanguage.KOREAN
        if (cjk) {
            return text.any { it.isCjk() } || text.count { it.isLetter() } >= 2
        }
        return text.any { it.isLetter() }
    }

    fun pickUsable(a: String, b: String): String {
        val ua = isUsable(a)
        val ub = isUsable(b)
        return when {
            ua && ub -> if (a.length >= b.length) a else b
            ua -> a
            ub -> b
            else -> ""
        }
    }

    // Hiragana (U+3040–U+309F), Katakana (U+30A0–U+30FF),
    // CJK Unified Ideographs (U+4E00–U+9FFF), CJK Extension A (U+3400–U+4DBF),
    // Hangul Syllables (U+AC00–U+D7AF), Hangul Jamo (U+1100–U+11FF),
    // Hangul Compatibility Jamo (U+3130–U+318F), Hangul Jamo Ext-A/B,
    // CJK Compatibility (U+F900–U+FAFF)
    private fun Char.isCjk(): Boolean =
        this in '\u3040'..'\u309F' ||
            this in '\u30A0'..'\u30FF' ||
            this in '\u4E00'..'\u9FFF' ||
            this in '\u3400'..'\u4DBF' ||
            this in '\uAC00'..'\uD7AF' ||
            this in '\u1100'..'\u11FF' ||
            this in '\u3130'..'\u318F' ||
            this in '\uA960'..'\uA97F' ||
            this in '\uD7B0'..'\uD7FF' ||
            this in '\uF900'..'\uFAFF'
}
