package com.kylian.dictation.session

/** Fits dictated text into what is already around the cursor. */
object TextJoiner {
    fun join(before: CharSequence?, text: String, after: CharSequence?, multiLine: Boolean): String {
        val body = if (multiLine) text else text.replace(LINE_BREAKS, " ")
        if (body.isEmpty()) return body
        val leading = before?.lastOrNull()?.let { needsSpace(it, body.first()) } ?: false
        val trailing = after?.firstOrNull()?.let { it.isWordCharacter() && !body.last().isWhitespace() } ?: false
        return (if (leading) " " else "") + body + (if (trailing) " " else "")
    }

    /**
     * Whether [joined] arrived, judging by the text before the cursor [before] and [after] the
     * insertion. Some editors never reveal their text, so silence is not treated as failure.
     */
    fun wasInserted(joined: String, before: CharSequence?, after: CharSequence?): Boolean {
        if (after == null) return before == null
        if (after.isBlank()) return true
        return after.lettersOnly().endsWith(joined.lettersOnly().takeLast(COMPARED_LETTERS))
    }

    /** The same request, whatever Parakeet makes of its punctuation this time. */
    fun sameWords(a: String, b: String) = a.lettersOnly() == b.lettersOnly()

    /** Editors restyle spaces and punctuation, but not the words. */
    private fun CharSequence.lettersOnly() = filter(Char::isLetterOrDigit).toString().lowercase()

    private fun needsSpace(previous: Char, next: Char): Boolean =
        !previous.isWhitespace() &&
            previous !in OPENERS &&
            !previous.isUnspacedScript() &&
            (next.isWordCharacter() || next in SENTENCE_OPENERS)

    private fun Char.isWordCharacter() = isLetterOrDigit() && !isUnspacedScript()

    /** Scripts written without spaces between words. */
    private fun Char.isUnspacedScript() = when (Character.UnicodeScript.of(code)) {
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.THAI,
        Character.UnicodeScript.LAO,
        Character.UnicodeScript.KHMER,
        Character.UnicodeScript.MYANMAR,
        -> true
        else -> false
    }

    private val LINE_BREAKS = Regex("\\s*\\n\\s*")
    private const val COMPARED_LETTERS = 20
    private const val SENTENCE_OPENERS = "¿¡"
    private const val OPENERS = "([{<\"'“‘/\\@#-_$SENTENCE_OPENERS"
}
