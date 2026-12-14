package dev.privateflow

/**
 * Phone-local cleanup of a finished transcript, before insertion formatting.
 *
 * - Filler removal (optional): hesitation sounds (um, uh, er, hmm…) anywhere, and "you know",
 *   "I mean", "like" only when set off as an aside (by commas or at a sentence edge), so
 *   "I mean it" / "I like that" / "you know him" are untouched.
 * - Mid-sentence capitalization (always): Whisper sometimes capitalizes a common word after a
 *   segment boundary ("and Yeah, it's"). Only a fixed list of everyday words is lowercased, never
 *   names, "I", or words after sentence punctuation.
 */
internal object TranscriptCleanup {
    private const val HESITATION = "(?:u+m+|u+h+m*|e+r+m*|a+h+|h+m+|m{2,})"
    // Whole words only: bounded by whitespace/sentence punctuation (never inside URLs, paths or code),
    // and never ALL-CAPS (acronyms like "ER", "UM").
    private val hesitation = Regex("(?<=^|[\\s\"(“])(?!(?:[A-Z]{2,})(?:[\\s,.!?;:\"”)…]|$))(?i:$HESITATION)(?=[\\s,.!?;:\"”)…]|$)")
    // Aside phrases: only when bounded by a comma/sentence edge on BOTH sides.
    private val aside = Regex("(?i)(^|[.!?]\\s+|,\\s*)(you know|i mean|like)\\s*(,|(?=[.!?])|$)")

    private val common = setOf(
        "yeah", "yes", "yep", "no", "nope", "okay", "ok", "so", "and", "but", "or", "the", "a", "an",
        "it", "it's", "its", "that", "that's", "this", "then", "well", "just", "like", "because", "also",
        "actually", "anyway", "which", "what", "when", "where", "there", "they", "we", "you", "he", "she",
        "my", "our", "your", "if", "to", "of", "in", "on", "for", "with", "now", "maybe", "sure",
        "oh", "is", "was", "are", "were", "do", "does", "did", "not", "can", "will", "would", "should",
    )
    private val word = Regex("(?<![\\w/.@#:-])[A-Za-z][A-Za-z']*")

    fun clean(text: String, removeFillers: Boolean): String {
        var s = text
        if (removeFillers) {
            s = hesitation.replace(s, "\u0000")
            repeat(2) { s = aside.replace(s) { m -> m.groupValues[1] + "\u0000" + m.groupValues[3] } }
            s = collapse(s)
        }
        return fixMidSentenceCaps(s)
    }

    /** Remove the \u0000 markers and only the punctuation/spacing directly around them. Text away from
     *  a removal is never touched (no global whitespace or punctuation normalization). */
    private fun collapse(input: String): String {
        if ('\u0000' !in input) return input
        var s = input
        // A run of removals with the commas, spaces and trailing ellipsis that framed them becomes one \u0001.
        val interjection = Regex("(?i)(?:^|[\\s.!?])(yeah|yes|no|well|oh|okay|ok|hey|so|sure)$")
        s = Regex(",?[ \\t]*\u0000(?:[ \\t]*,?[ \\t]*\u0000)*[ \\t]*(?:\\.\\.\\.|…)?[ \\t]*(,?)[ \\t]*").replace(s) { m ->
            val before = s.substring(0, m.range.first)
            val followed = m.range.last + 1 < s.length && s[m.range.last + 1].isLetterOrDigit()
            if (m.value.startsWith(",") && followed && interjection.containsMatchIn(before)) ", " else "\u0001"
        }
        s = s.replace(Regex("([.!?])\u0001[.!?]+"), "$1\u0001")            // "Okay. Um. Let's" -> one period
        s = s.replace(Regex("^\u0001[.!?]+"), "\u0001")                      // "Um. Hi" -> "Hi"
        s = s.replace(Regex("\u0001$"), "")
        s = s.replace(Regex("\u0001(?=[.!?,;:])"), "")                         // "fine, um." -> "fine."
        // Removal at a sentence start: keep one space after the period and capitalize the next word.
        s = s.replace(Regex("(^|[.!?])[ \\t]*\u0001[ \\t]*(\\p{Ll})")) { m -> (if (m.groupValues[1].isEmpty()) "" else m.groupValues[1] + " ") + m.groupValues[2].uppercase() }
        s = s.replace(Regex("(^|[.!?])[ \\t]*\u0001[ \\t]*")) { m -> if (m.groupValues[1].isEmpty()) "" else m.groupValues[1] + " " }
        return s.replace("\u0001", " ")
    }

    private fun fixMidSentenceCaps(input: String): String = word.replace(input) { m ->
        val w = m.value
        if (w.length < 2 || !w[0].isUpperCase() || w.drop(1).any { it.isUpperCase() } || w.lowercase() !in common) return@replace w
        var i = m.range.first - 1
        while (i >= 0 && input[i] == ' ') i--
        if (i < 0) return@replace w
        val prev = input[i]
        // Part of a Title Case Run ("Bear The Long Road")? Leave it.
        // (A following capitalized word that is itself a common word, as in "So The plan", isn't a title.)
        val next = Regex("^\\s+([A-Za-z][A-Za-z']*)").find(input.substring(m.range.last + 1))?.groupValues?.get(1)
        if (next != null && next[0].isUpperCase() && next.lowercase() !in common && !next.matches(Regex("I(?:'\\w+)?"))) return@replace w
        if (prev.isLetterOrDigit() || prev == ',') w.replaceFirstChar { it.lowercaseChar() } else w
    }
}
