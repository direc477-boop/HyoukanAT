package eu.kanade.translation.engines.translator.providers

/**
 * Lightweight pre- and post-translation glossary for domain-specific manga/CJK
 * terms and character names.
 *
 * Format: one `source=target` entry per line; blank lines and `#` comments are
 * ignored. CJK/Kana/Hangul keys are applied pre-translation (together with
 * built-in defaults that user entries can override); Latin keys are applied
 * post-translation as case-insensitive whole-word replacements.
 */
internal object TranslationGlossary {

    val DEFAULT_CJK_ENTRIES: Map<String, String> = linkedMapOf(
        "扶他那里" to "futanari",
        "扶她" to "futanari",
        "ふたなり" to "futanari",
    )

    fun parse(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val entries = LinkedHashMap<String, String>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val sep = trimmed.indexOf('=')
            if (sep <= 0 || sep >= trimmed.lastIndex) continue
            val key = trimmed.substring(0, sep).trim()
            val value = trimmed.substring(sep + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                entries[key] = value
            }
        }
        return entries
    }

    fun applyPreTranslation(
        text: String,
        userGlossaryRaw: String = "",
        includeDefaults: Boolean = true,
    ): String {
        if (text.isBlank()) return text
        val merged = LinkedHashMap<String, String>()
        if (includeDefaults) {
            merged.putAll(DEFAULT_CJK_ENTRIES)
        }
        for ((k, v) in parse(userGlossaryRaw)) {
            if (containsCjkOrKanaOrHangul(k)) {
                merged[k] = v
            }
        }
        if (merged.isEmpty()) return text

        var result = text
        for ((key, replacement) in merged.entries.sortedByDescending { it.key.length }) {
            if (result.contains(key)) {
                result = result.replace(key, replacement)
            }
        }
        return result
    }

    fun applyPostTranslation(
        text: String,
        userGlossaryRaw: String = "",
    ): String {
        if (text.isBlank() || userGlossaryRaw.isBlank()) return text
        val latinEntries = parse(userGlossaryRaw).filterKeys { !containsCjkOrKanaOrHangul(it) }
        if (latinEntries.isEmpty()) return text

        var result = text
        for ((key, replacement) in latinEntries.entries.sortedByDescending { it.key.length }) {
            val regex = Regex("(?i)\\b${Regex.escape(key)}\\b")
            result = regex.replace(result, Regex.escapeReplacement(replacement))
        }
        return result
    }

    private fun containsCjkOrKanaOrHangul(s: String): Boolean = s.any { ch ->
        ch in '\u3040'..'\u30FF' || // Hiragana + Katakana
            ch in '\u4E00'..'\u9FFF' || // CJK Unified Ideographs
            ch in '\u3400'..'\u4DBF' || // CJK Extension A
            ch in '\uAC00'..'\uD7AF' || // Hangul Syllables
            ch in '\uFF66'..'\uFF9F' // Halfwidth Katakana
    }
}
