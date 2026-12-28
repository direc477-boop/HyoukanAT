package eu.kanade.translation.engines.vision.ocr

/**
 * High-precision filter for scanlator credit lines, website watermarks, and
 * creator/patronage URLs printed outside speech bubbles (label == 2 free text).
 *
 * Speech bubbles (label == 1) are NEVER filtered so dialogue mentioning a site
 * or handle is always preserved. Filtering runs before mask planning so skipped
 * watermarks neither waste a 512x512 neural inpainting patch nor get translated
 * and re-drawn over page margins.
 */
object ScanlatorWatermarkFilter {

    private const val FREE_TEXT_LABEL = 2
    private const val MAX_WATERMARK_LENGTH = 260

    private val EXPLICIT_URL_SCHEME_REGEX = Regex(
        "(?i)\\b(?:https?://|www\\.)\\S+",
    )

    private val KNOWN_SITE_OR_DOMAIN_REGEX = Regex(
        "(?i)(?:\\b(?:patreon|subscribestar|fanbox|gumroad|ko-fi|discord\\.gg|twitter|x|wordpress|blogspot|doujins|nhentai|e-hentai|hentai2read|mangadex|webtoons|pixiv|fantia|onlyfans|fansly|linktr)\\s*[.,]\\s*(?:com|net|org|io|gg|cc|ee|jp|me)\\b|\\b[a-z0-9-]{3,}\\.(?:com|net|org|io|gg|cc|xyz)(?:/\\S*)?\\b)",
    )

    private val SCANLATOR_CREDIT_PREFIX_REGEX = Regex(
        "(?im)^(?:(?:this\\s+(?:one|chapter|page)\\s+was\\s+)?(?:translated|typeset|cleaned|redrawn|redraw|scanlated|edited|proofread|tl|ts|cl|rd|pr)(?:\\s+(?:by|and)\\b|\\s*&)\\s*:?\\s*\\S.*)",
    )

    private val REDISTRIBUTION_NOTICE_REGEX = Regex(
        "(?i)\\b(?:distributed\\s+freely|free\\s+to\\s+(?:distribute|repost)|repost\\s+it\\s*,\\s*vandalize\\s+it|do\\s+not\\s+(?:reupload|re-upload|repost)|support\\s+(?:us|me|the\\s+(?:artist|author|creator))\\s+on\\s+(?:patreon|subscribestar|fanbox|ko-fi)|join\\s+our\\s+discord|read\\s+(?:more|latest\\s+chapters)\\s+at)\\b",
    )

    private val CJK_EDITORIAL_CREDIT_REGEX = Regex(
        "(?i)(?:^comic[\\s\\u3000]*トピア$|(?:汉化组|漢化組|字幕组|字幕組|扫图|掃圖|嵌字|校对|校對|修图|修圖|图源|圖源|翻譯組|翻译组|個人漢化|个人汉化|禁转|禁轉|仅供试看|僅供試看|禁止商用|禁止转载|禁止轉載))",
    )

    private val DIALOGUE_SENTENCE_PUNCTUATION_REGEX = Regex("[?!]")

    /**
     * Returns true ONLY for non-bubble free-text blocks (label == 2) that match
     * an unambiguous URL, known patronage/scanlator domain, redistribution footer,
     * or short credit line.
     */
    fun isScanlatorWatermark(text: String, label: Int): Boolean {
        if (label != FREE_TEXT_LABEL) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_WATERMARK_LENGTH) return false

        if (EXPLICIT_URL_SCHEME_REGEX.containsMatchIn(trimmed)) return true
        if (SCANLATOR_CREDIT_PREFIX_REGEX.containsMatchIn(trimmed) && !DIALOGUE_SENTENCE_PUNCTUATION_REGEX.containsMatchIn(trimmed)) {
            return true
        }
        if (REDISTRIBUTION_NOTICE_REGEX.containsMatchIn(trimmed) && !DIALOGUE_SENTENCE_PUNCTUATION_REGEX.containsMatchIn(trimmed)) {
            return true
        }
        if (trimmed.length <= 48 && CJK_EDITORIAL_CREDIT_REGEX.containsMatchIn(trimmed) && !DIALOGUE_SENTENCE_PUNCTUATION_REGEX.containsMatchIn(trimmed)) {
            return true
        }
        if (KNOWN_SITE_OR_DOMAIN_REGEX.containsMatchIn(trimmed) && !DIALOGUE_SENTENCE_PUNCTUATION_REGEX.containsMatchIn(trimmed)) {
            // Avoid matching full narrative paragraphs that happen to contain a dot;
            // watermarks are short compact tags/URLs (<= 8 whitespace-separated words).
            val wordCount = trimmed.split(Regex("\\s+")).count { it.isNotEmpty() }
            if (wordCount <= 8) return true
        }
        return false
    }
}
