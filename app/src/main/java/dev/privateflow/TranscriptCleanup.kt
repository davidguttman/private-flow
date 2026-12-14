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
    private val hesitation = Regex("(?i)(?<![\\w'-])$HESITATION(?![\\w'-])")
    // Aside phrases: only when bounded by a comma/sentence edge on BOTH sides.
    private val aside = Regex("(?i)(^|[.!?]\\s+|,\\s*)(you know|i mean|like)\\s*(,|(?=[.!?])|$)")

    private val common = setOf(
        "yeah", "yes", "yep", "no", "nope", "okay", "ok", "so", "and", "but", "or", "the", "a", "an",
        "it", "it's", "its", "that", "that's", "this", "then", "well", "just", "like", "because", "also",
        "actually", "anyway", "which", "what", "when", "where", "there", "they", "we", "you", "he", "she",
        "my", "our", "your", "if", "to", "of", "in", "on", "for", "with", "now", "maybe", "right", "sure",
        "oh", "is", "was", "are", "were", "do", "does", "did", "not", "can", "will", "would", "should",
    )
    private val word = Regex("[A-Za-z][A-Za-z']*")

    fun clean(text: String, removeFillers: Boolean): String {
        var s = text
        if (removeFillers) {
            s = hesitation.replace(s, "\u0000")
            repeat(2) { s = aside.replace(s) { m -> m.groupValues[1] + "\u0000" + m.groupValues[3] } }
            s = collapse(s)
        }
        return fixMidSentenceCaps(s)
    }

    /** Remove the \u0000 markers and the punctuation/spacing they leave behind. */
    private fun collapse(input: String): String {
        var s = input
        s = s.replace(Regex(",?\\s*\u0000(\\s*\u0000)*\\s*(\\.\\.\\.|…)?\\s*,?"), "\u0001")  // marker with its commas
        // Marker before sentence punctuation: drop it, keep the punctuation ("fine, um." -> "fine.").
        s = s.replace(Regex("\\s*\u0001\\s*(?=[.!?])"), "")
        // Marker at a sentence start: drop it and capitalize what follows.
        // (the marker may have absorbed the space after the period)
        s = s.replace(Regex("(^|[.!?])\\s*\u0001\\s*(\\p{Ll})")) { (if (it.groupValues[1].isEmpty()) "" else it.groupValues[1] + " ") + it.groupValues[2].uppercase() }
        s = s.replace(Regex("(^|[.!?])\\s*\u0001\\s*")) { if (it.groupValues[1].isEmpty()) "" else it.groupValues[1] + " " }
        s = s.replace(Regex("\\s*\u0001\\s*"), " ")
        s = s.replace(Regex("[ \\t]{2,}"), " ").replace(Regex(" +([,.!?;:])"), "$1")
        s = s.replace(Regex("(^|[.!?]\\s+)[,;]\\s*"), "$1")                              // orphaned leading comma
        s = s.replace(Regex("^\\s*[.!?]+\\s*"), "")                                       // nothing but punctuation left at start
        return s.trim(' ', '\t')
    }

    private fun fixMidSentenceCaps(input: String): String = word.replace(input) { m ->
        val w = m.value
        if (w.length < 2 || !w[0].isUpperCase() || w.drop(1).any { it.isUpperCase() } || w.lowercase() !in common) return@replace w
        var i = m.range.first - 1
        while (i >= 0 && input[i] == ' ') i--
        if (i < 0) return@replace w
        val prev = input[i]
        if (prev.isLetterOrDigit() || prev == ',') w.replaceFirstChar { it.lowercaseChar() } else w
    }
}
