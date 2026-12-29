package com.kylian.dictation.cleanup

/**
 * Splits a transcript into passages that can be cleaned up one by one, while the user is still talking.
 * A sentence that starts like a correction stays with the one before it: "Let's meet at two. No, three."
 */
object Passages {
    fun split(text: String): List<String> {
        val tokens = Token.split(text)
        val passages = mutableListOf<String>()
        var start = 0
        for (index in 1 until tokens.size) {
            if (!tokens.startsSentence(index) || isAbbreviation(tokens[index - 1])) continue
            val length = tokens.subList(start, index).sumOf { it.text.length + 1 }
            if (length < SHORTEST || startsCorrection(tokens, index)) continue
            passages += Token.join(tokens.subList(start, index))
            start = index
        }
        if (start < tokens.size) passages += Token.join(tokens.subList(start, tokens.size))
        return passages
    }

    private fun startsCorrection(tokens: List<Token>, index: Int) = tokens[index].word in STARTS

    private fun isAbbreviation(token: Token) = token.after == "." && ('.' in token.word || token.word in ABBREVIATIONS)

    /** Parakeet hears "The hotel is, the hotel is full" as two sentences, and the first of them is short. */
    private const val SHORTEST = 25

    private val STARTS = (
        "no actually sorry wait oh scratch strike forget cancel never nevermind or make well correction " +
            "nein ach quatsch non enfin pardon perdón digo mejor não ou desculpa anzi cioè scusa"
        ).split(' ').toSet()
    private val ABBREVIATIONS = "dr mr mrs ms prof st vs etc".split(' ').toSet()
}
