package eu.kanade.translation.engines.translator.providers

import java.util.Locale

/**
 * Prepares OCR text for standard neural machine translators (Google Translate,
 * ML Kit Translate) without altering CJK inputs or short SFX:
 *
 *  1. Joins soft line-wrapped Latin prose inside a single speech bubble so
 *     multi-line OCR output (especially from ML Kit OCR) is translated as a
 *     complete sentence rather than fragmented 2-word lines.
 *  2. Converts ALL-CAPS comic lettering (>= 6 Latin letters, >= 90% uppercase)
 *     into clean sentence case while preserving English pronoun "I" (and
 *     contractions), honorific + proper-name pairs, and common short acronyms.
 *     Standard NMT models trained on mixed-case corpora mis-tokenize ALL-CAPS
 *     English, causing garbled words and spurious sentence splits.
 */
internal object NmtTextPreprocessor {

    private const val MIN_ALL_CAPS_LETTERS = 6
    private const val ALL_CAPS_RATIO_THRESHOLD = 0.90

    private val CJK_LANG_CODES = setOf("ja", "ko", "zh", "zh-cn", "zh-tw")

    // Only de-hyphenate when a lowercase letter follows across the line break
    // (soft word wrap like "some-\nthing"); keeps stutter hyphens like "W-\nwoah".
    private val SOFT_HYPHEN_BREAK_REGEX = Regex("(?<=\\p{L})-\\s*\\n\\s*(?=\\p{Ll})")
    private val SINGLE_NEWLINE_REGEX = Regex("(?<!\\n)\\n(?!\\n)")
    private val MULTI_SPACE_REGEX = Regex("[ \\t]{2,}")

    private val ENGLISH_I_REGEX = Regex("\\bi(?=(?:'(?:m|ll|ve|d))?\\b)")
    private val HONORIFIC_AND_NAME_REGEX = Regex(
        "(?i)\\b(mr|mrs|ms|dr|miss)(\\.?)\\s+([a-z]{2,})\\b",
    )
    private val HONORIFIC_STOPWORDS = setOf(
        "you", "me", "him", "her", "them", "us", "it", "my", "your", "his",
        "our", "their", "the", "this", "that", "out", "on", "in", "up", "to", "a", "an",
    )
    private val PRESERVED_ACRONYMS = setOf(
        "ok", "tv", "id", "hp", "mp", "ai", "dna", "fbi", "cia", "ceo", "url", "npc", "vip", "mu", "hpps",
    )
    private val WORD_TOKEN_REGEX = Regex("\\b[a-z]{2,4}\\b")
    private val JA_ELLIPSIS_RUN_REGEX = Regex("\u2026{2,}")
    private val JA_HALF_BANG_RUN_REGEX = Regex("!{3,}")
    private val JA_FULL_BANG_RUN_REGEX = Regex("\uff01{3,}")
    private val JA_FUSED_SCREAM_SPLIT_REGEX = Regex("([!\uff01?\uff1f]{2,})(?=[\u3040-\u30FF\u4E00-\u9FFF])")

    fun prepareForNmt(rawText: String, sourceLangCode: String): String {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return ""
        val langLower = sourceLangCode.lowercase(Locale.ROOT)
        if (langLower == "ja") return normalizeJapaneseForNmt(trimmed)
        if (langLower in CJK_LANG_CODES) return trimmed

        // 1. Join wrapped bubble lines while preserving double-newline paragraph breaks.
        var text = trimmed
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        text = SOFT_HYPHEN_BREAK_REGEX.replace(text, "")
        text = SINGLE_NEWLINE_REGEX.replace(text, " ")
        text = MULTI_SPACE_REGEX.replace(text, " ").trim()

        // 2. Convert ALL-CAPS comic lettering to clean sentence case.
        if (isPredominantlyAllCaps(text)) {
            text = toComicSentenceCase(text, isEnglish = langLower.startsWith("en"))
        }
        return text
    }

    internal fun isPredominantlyAllCaps(text: String): Boolean {
        var letters = 0
        var uppers = 0
        for (ch in text) {
            if (isLatinLetter(ch)) {
                letters++
                if (ch.isUpperCase()) uppers++
            }
        }
        if (letters < MIN_ALL_CAPS_LETTERS) return false
        return uppers.toDouble() / letters.toDouble() >= ALL_CAPS_RATIO_THRESHOLD
    }

    private fun toComicSentenceCase(text: String, isEnglish: Boolean): String {
        val lower = text.lowercase(Locale.ROOT)
        val chars = lower.toCharArray()
        var capitalizeNext = true
        for (i in chars.indices) {
            val ch = chars[i]
            if (capitalizeNext && ch.isLetter()) {
                chars[i] = ch.titlecaseChar()
                capitalizeNext = false
            } else if (ch == '.' || ch == '!' || ch == '?' || ch == '\u2026' || ch == '\n') {
                capitalizeNext = true
            }
        }
        var result = String(chars)
        if (isEnglish) {
            result = ENGLISH_I_REGEX.replace(result, "I")
            result = HONORIFIC_AND_NAME_REGEX.replace(result) { match ->
                val rawTitle = match.groupValues[1].lowercase(Locale.ROOT)
                val dot = match.groupValues[2]
                val rawName = match.groupValues[3].lowercase(Locale.ROOT)
                if (rawTitle == "miss" && rawName in HONORIFIC_STOPWORDS) {
                    match.value
                } else {
                    val title = rawTitle.replaceFirstChar { it.titlecase(Locale.ROOT) }
                    val name = rawName.replaceFirstChar { it.titlecase(Locale.ROOT) }
                    "$title$dot $name"
                }
            }
            result = WORD_TOKEN_REGEX.replace(result) { match ->
                val word = match.value
                if (word in PRESERVED_ACRONYMS) word.uppercase(Locale.ROOT) else word
            }
        }
        return result
    }

    internal fun normalizeJapaneseForNmt(text: String): String {
        var result = JA_ELLIPSIS_RUN_REGEX.replace(text, "\u2026")
        result = JA_HALF_BANG_RUN_REGEX.replace(result, "!!")
        result = JA_FULL_BANG_RUN_REGEX.replace(result, "\uff01\uff01")
        result = JA_FUSED_SCREAM_SPLIT_REGEX.replace(result, "$1\n")
        return result.trim()
    }

    private fun isLatinLetter(ch: Char): Boolean =
        ch in 'A'..'Z' ||
            ch in 'a'..'z' ||
            ch in '\u00C0'..'\u024F'
}
