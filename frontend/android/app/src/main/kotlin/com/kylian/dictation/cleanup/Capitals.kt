package com.kylian.dictation.cleanup

/**
 * What a text field says about capitals. [before] is the text in front of the cursor, or null when the field
 * does not tell. Not every field [wantsCapitals]: a search box or a user name often does not.
 */
class Surroundings(val before: CharSequence?, val wantsCapitals: Boolean = true)

/**
 * Takes away the capitals that a normal keyboard would not have typed. Parakeet writes every dictation as if
 * it were a text of its own, but often it goes on in the middle of a sentence.
 */
object Capitals {
    /** [everywhere] is for a field that wants no capitals: then no sentence starts with one. */
    fun fit(text: String, surroundings: Surroundings, everywhere: Boolean, names: List<String> = emptyList()): String {
        val tokens = Token.split(text)
        val noneInField = everywhere && !surroundings.wantsCapitals
        val goesOn = !startsSentence(surroundings.before)
        if (!noneInField && !goesOn) return text
        return Token.join(
            tokens.mapIndexed { index, token ->
                val isStart = if (noneInField) tokens.startsSentence(index) else index == 0
                if (isStart && !token.keepsCapital(names)) token.lowercase() else token
            },
        )
    }

    /** The same rules as Android's `TextUtils.getCapsMode`, which keyboards use or copy. */
    fun startsSentence(before: CharSequence?): Boolean {
        val text = before?.dropLastWhile { it in OPENING || it.category == CharCategory.START_PUNCTUATION }
            ?.dropLastWhile { it != '\n' && it.isWhitespace() }
        if (text.isNullOrEmpty() || text.last() == '\n') return true
        val sentence = text.dropLastWhile { it in QUOTES || it.category == CharCategory.END_PUNCTUATION }
        return when (sentence.lastOrNull()) {
            '!', '?' -> true
            // Neither "p.m." nor "..." ends a sentence.
            '.' -> sentence.dropLast(1).takeLastWhile { it.isLetter() || it == '.' }.none { it == '.' }
            else -> false
        }
    }

    private fun Token.keepsCapital(names: List<String>) =
        word.substringBefore('\'').let { it == "i" || it in ALWAYS } || isSpelledWithCapitals(names)

    private const val QUOTES = "\"'"
    private const val OPENING = "$QUOTES¿¡"

    /** Without "may" and "march", which are more often other words. */
    private val ALWAYS = (
        "monday tuesday wednesday thursday friday saturday sunday january february april june july august september " +
            "october november december mr mrs ms dr"
        ).split(' ').toSet()
}

/** "NASA", "iPhone", and the [names] in the user's dictionary, also as in "Kylian's". */
internal fun Token.isSpelledWithCapitals(names: List<String>): Boolean {
    val stem = word.substringBefore('\'')
    return text.filter(Char::isLetter).drop(1).any(Char::isUpperCase) ||
        names.any { name -> Token.split(name).any { it.word == stem && it.word != it.text } }
}
