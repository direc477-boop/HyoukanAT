package eu.kanade.translation.engines.translator.providers

import eu.kanade.translation.model.TextRecognizerLanguage

/**
 * Lightweight, zero-dependency script-mismatch detector for translation requests.
 *
 * Keeps the user's configured [TextRecognizerLanguage.code] authoritative for all
 * matching or ambiguous text, and overrides the source language ONLY when the
 * recognized characters unambiguously belong to a different writing system
 * (e.g., Japanese Kana/Kanji inside a manga folder configured as English).
 */
internal object ScriptLanguageDetector {

    private const val MIN_CJK_OVERRIDE_CHARS = 2
    private const val MIN_ZH_TO_JA_PAGE_KANA = 6
    private const val MIN_ZH_TO_JA_PAGE_KANA_RATIO = 0.15f
    private const val MIN_ZH_TO_JA_BLOCK_KANA_RATIO = 0.20f
    private const val MIN_LATIN_OVERRIDE_CHARS = 4

    fun resolveSourceLanguage(
        configured: TextRecognizerLanguage,
        texts: List<String>,
    ): String {
        if (texts.isEmpty()) return configured.code

        var kana = 0
        var hangul = 0
        var han = 0
        var latin = 0

        for (text in texts) {
            for (ch in text) {
                when {
                    isKana(ch) -> kana++
                    isHangul(ch) -> hangul++
                    isHan(ch) -> han++
                    isLatinLetter(ch) -> latin++
                }
            }
        }

        val cjkTotal = kana + hangul + han
        return when (configured) {
            TextRecognizerLanguage.JAPANESE -> when {
                cjkTotal == 0 && latin >= MIN_LATIN_OVERRIDE_CHARS -> TextRecognizerLanguage.ENGLISH.code
                hangul >= MIN_CJK_OVERRIDE_CHARS && kana == 0 && hangul > (han + latin) * 2 ->
                    TextRecognizerLanguage.KOREAN.code
                else -> configured.code
            }
            TextRecognizerLanguage.KOREAN -> when {
                cjkTotal == 0 && latin >= MIN_LATIN_OVERRIDE_CHARS -> TextRecognizerLanguage.ENGLISH.code
                kana >= MIN_CJK_OVERRIDE_CHARS && hangul == 0 && (kana + han) > latin * 2 ->
                    TextRecognizerLanguage.JAPANESE.code
                else -> configured.code
            }
            TextRecognizerLanguage.CHINESE -> when {
                cjkTotal == 0 && latin >= MIN_LATIN_OVERRIDE_CHARS -> TextRecognizerLanguage.ENGLISH.code
                isPageJapaneseOverChinese(kana, han, latin) -> TextRecognizerLanguage.JAPANESE.code
                hangul >= MIN_CJK_OVERRIDE_CHARS && hangul > (han + latin) * 2 -> TextRecognizerLanguage.KOREAN.code
                else -> configured.code
            }
            // All Latin / non-CJK recognizer languages (English, Spanish, Portuguese, French, etc.)
            else -> when {
                kana >= MIN_CJK_OVERRIDE_CHARS && (kana + han) > latin * 2 -> TextRecognizerLanguage.JAPANESE.code
                hangul >= MIN_CJK_OVERRIDE_CHARS && hangul > latin * 2 -> TextRecognizerLanguage.KOREAN.code
                han >= MIN_CJK_OVERRIDE_CHARS && kana == 0 && hangul == 0 && han > latin * 2 ->
                    TextRecognizerLanguage.CHINESE.code
                else -> configured.code
            }
        }
    }

    fun resolveForSingle(configured: TextRecognizerLanguage, text: String): String {
        if (configured == TextRecognizerLanguage.CHINESE) {
            var kana = 0
            var hangul = 0
            var han = 0
            var latin = 0
            for (ch in text) {
                when {
                    isKana(ch) -> kana++
                    isHangul(ch) -> hangul++
                    isHan(ch) -> han++
                    isLatinLetter(ch) -> latin++
                }
            }
            val cjkTotal = kana + hangul + han
            return when {
                cjkTotal == 0 && latin >= MIN_LATIN_OVERRIDE_CHARS -> TextRecognizerLanguage.ENGLISH.code
                kana >= MIN_CJK_OVERRIDE_CHARS &&
                    (kana + han) > latin * 2 &&
                    (han == 0 || kana.toFloat() / (kana + han).toFloat() >= MIN_ZH_TO_JA_BLOCK_KANA_RATIO) ->
                    TextRecognizerLanguage.JAPANESE.code
                hangul >= MIN_CJK_OVERRIDE_CHARS && hangul > (han + latin) * 2 -> TextRecognizerLanguage.KOREAN.code
                else -> configured.code
            }
        }
        return resolveSourceLanguage(configured, listOf(text))
    }

    private fun isPageJapaneseOverChinese(kana: Int, han: Int, latin: Int): Boolean {
        if (kana < MIN_ZH_TO_JA_PAGE_KANA) return false
        val jaChars = kana + han
        if (jaChars <= latin * 2) return false
        return kana.toFloat() / jaChars.toFloat() >= MIN_ZH_TO_JA_PAGE_KANA_RATIO
    }

    /**
     * Resolves the source language for an individual block on a potentially
     * mixed-language page. If the block itself unambiguously belongs to a
     * different script than [configured] (e.g., a Japanese narration block on an
     * otherwise English page), returns that detected script; otherwise falls
     * back to [pageDefault].
     */
    fun resolveForBlock(
        configured: TextRecognizerLanguage,
        text: String,
        pageDefault: String,
    ): String {
        val blockDetected = resolveForSingle(configured, text)
        return if (blockDetected != configured.code) blockDetected else pageDefault
    }

    /**
     * Detects the dominant [TextRecognizerLanguage] across [texts], or returns
     * `null` if the input is empty or too ambiguous to classify confidently.
     */
    fun detectLanguage(texts: List<String>): TextRecognizerLanguage? {
        if (texts.isEmpty()) return null
        var kana = 0
        var hangul = 0
        var han = 0
        var latin = 0
        for (text in texts) {
            for (ch in text) {
                when {
                    isKana(ch) -> kana++
                    isHangul(ch) -> hangul++
                    isHan(ch) -> han++
                    isLatinLetter(ch) -> latin++
                }
            }
        }
        val cjkTotal = kana + hangul + han
        return when {
            kana >= MIN_CJK_OVERRIDE_CHARS && (kana + han) > latin * 2 -> TextRecognizerLanguage.JAPANESE
            hangul >= MIN_CJK_OVERRIDE_CHARS && hangul > latin * 2 -> TextRecognizerLanguage.KOREAN
            han >= MIN_CJK_OVERRIDE_CHARS && kana == 0 && hangul == 0 && han > latin * 2 ->
                TextRecognizerLanguage.CHINESE
            cjkTotal == 0 && latin >= MIN_LATIN_OVERRIDE_CHARS -> TextRecognizerLanguage.ENGLISH
            else -> null
        }
    }

    private fun isKana(ch: Char): Boolean =
        ch in '\u3040'..'\u309F' || // Hiragana
            ch in '\u30A0'..'\u30FF' || // Katakana
            ch in '\uFF66'..'\uFF9F' // Halfwidth Katakana

    private fun isHangul(ch: Char): Boolean =
        ch in '\uAC00'..'\uD7AF' || // Hangul Syllables
            ch in '\u1100'..'\u11FF' || // Hangul Jamo
            ch in '\u3130'..'\u318F' // Hangul Compatibility Jamo

    private fun isHan(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FFF' || // CJK Unified Ideographs
            ch in '\u3400'..'\u4DBF' || // CJK Extension A
            ch in '\uF900'..'\uFAFF' // CJK Compatibility Ideographs

    private fun isLatinLetter(ch: Char): Boolean =
        ch in 'A'..'Z' ||
            ch in 'a'..'z' ||
            ch in '\u00C0'..'\u024F'
}
