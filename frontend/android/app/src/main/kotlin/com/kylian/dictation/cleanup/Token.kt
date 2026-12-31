package com.kylian.dictation.cleanup

import java.text.Normalizer

/** One word of a transcript, with the punctuation that is attached to it. */
internal class Token(val text: String) {
    private val first = text.indexOfFirst(Char::isLetterOrDigit)
    private val last = text.indexOfLast(Char::isLetterOrDigit)

    /** What is compared: no accents, capitals or punctuation, so "It’s" and "its" are the same. */
    val key: String = Normalizer.normalize(text, Normalizer.Form.NFD).filter(Char::isLetterOrDigit).lowercase()

    /** For looking up phrases, where "we’ll" is not "well". */
    val word: String = text.substring(first, last + 1).lowercase().replace('’', '\'')

    /** The punctuation in front of the word, such as "¿". */
    val before: String get() = text.substring(0, first)

    /** The punctuation after the word. */
    val after: String get() = text.substring(last + 1)
    val hasComma get() = after.startsWith(",")
    val endsSentence get() = after.any { it in SENTENCE_ENDS }
    val isCapitalized get() = text[first].isUpperCase()

    fun withBefore(punctuation: String) = Token(punctuation + text.substring(first))
    fun withAfter(punctuation: String) = Token(text.substring(0, last + 1) + punctuation)
    fun lowercase() = Token(text.lowercase())
    fun capitalized() = Token(text.replaceRange(first, first + 1, text[first].uppercase()))

    companion object {
        const val SENTENCE_ENDS = ".!?…"

        /** Punctuation that stands alone, such as a dash, stays with the word before it. */
        fun split(text: String): List<Token> {
            val tokens = mutableListOf<Token>()
            var pending = ""
            for (part in text.split(SPACE)) {
                when {
                    part.any(Char::isLetterOrDigit) -> {
                        tokens += Token(pending + part)
                        pending = ""
                    }
                    part.isEmpty() -> Unit
                    tokens.isEmpty() -> pending += "$part "
                    else -> tokens[tokens.lastIndex] = Token("${tokens.last().text} $part")
                }
            }
            return tokens
        }

        fun join(tokens: List<Token>) = tokens.joinToString(" ", transform = Token::text)

        private val SPACE = Regex("""\s+""")
    }
}

internal fun List<Token>.phrase(range: IntRange) = slice(range).joinToString(" ", transform = Token::word)

/** Whether [index] is the first word of a sentence. */
internal fun List<Token>.startsSentence(index: Int) = index == 0 || this[index - 1].endsSentence
