package com.kylian.dictation.cleanup

/**
 * How a dictation is written down. Like Wispr Flow's styles, a tone changes capitals and punctuation, and
 * never the words. What it knows about commas is mostly English, so other languages keep more of theirs.
 *
 * Like the auto-capitalization of a keyboard, capitals are a choice of their own, except in [FORMAL].
 * [capitalizes] is what a tone starts with.
 */
enum class Tone(val wire: String, val capitalizes: Boolean) {
    /** Capitals and full punctuation. */
    FORMAL("formal", capitalizes = true),

    /** Fewer commas and no period at the end. */
    CASUAL("casual", capitalizes = true),

    /** Almost no commas, and no period at the end. */
    VERY_CASUAL("very_casual", capitalizes = false),
    ;

    /**
     * Without [capitals], the text looks as if nobody had touched the shift key. [names] are from the user's
     * dictionary, and keep theirs. When [text] is only the beginning, the result is the beginning of what
     * the whole text will look like.
     */
    fun apply(
        text: String,
        names: List<String> = emptyList(),
        capitals: Boolean = capitalizes,
        isWhole: Boolean = true,
    ): String {
        if (this == FORMAL) return text
        val tokens = Token.split(text)
        if (tokens.isEmpty()) return text
        val written = tokens.indices.map { index ->
            val token = tokens[index]
            val plain = if (token.after == "," && !tokens.needsComma(index)) token.withAfter("") else token
            if (capitals) plain else plain.lowercase(names)
        }.toMutableList()
        val sentences = tokens.count(Token::endsSentence)
        if (isWhole && (this == VERY_CASUAL || sentences <= LONGEST_WITHOUT_PERIOD)) {
            // Not the one in "p.m.", which belongs to the word.
            if (written.last().after == "." && '.' !in written.last().word) written[written.lastIndex] = written.last().withAfter("")
        }
        return Token.join(written)
    }

    private fun List<Token>.needsComma(index: Int): Boolean {
        val next = getOrNull(index + 1) ?: return true
        // "At 5, 6 or 7", and lists
        if (this[index].word.last().isDigit() && next.word.first().isDigit() || isInList(index)) return true
        if (this@Tone == VERY_CASUAL) return false
        val opens = startsSentence(index) && this[index].word in OPENERS
        val closes = next.word in CLOSERS && next.endsSentence
        return !(opens || closes || next.word in JOINERS)
    }

    /** "Eggs, milk, and bread": two commas with only a few words between them, or one and then "and". */
    private fun List<Token>.isInList(index: Int): Boolean {
        val before = (index - 1 downTo maxOf(0, index - LONGEST_ITEM)).firstOrNull { this[it].after.isNotEmpty() }
        val after = (index + 1..minOf(lastIndex, index + LONGEST_ITEM)).firstOrNull { this[it].after.isNotEmpty() || it == lastIndex }
        val followsItem = before != null && this[before].after == "," && this[before + 1].word !in CLAUSE_STARTS
        val leadsToItem = after != null && this[after].after == "," && this[index + 1].word !in CLAUSE_STARTS
        // "Eggs, milk and bread"
        val leadsToLast = this[index + 1].word !in CLAUSE_STARTS && subList(index + 1, minOf(size, index + 2 + LONGEST_ITEM))
            .takeWhile { it.after.isEmpty() }.drop(1).any { it.word == "and" || it.word == "or" }
        return (followsItem || leadsToItem || leadsToLast) && !(startsSentence(index) && this[index].word in OPENERS)
    }

    /** "I'm" and "PM" are not spelled with capitals, only written that way. */
    private fun Token.lowercase(names: List<String>) =
        if (isSpelledWithCapitals(names) && word !in PLAIN) this else lowercase()

    private companion object {
        /** The same number as in Wispr Flow. */
        const val LONGEST_WITHOUT_PERIOD = 10
        const val LONGEST_ITEM = 3

        fun words(text: String) = text.split(' ').toSet()

        val OPENERS = words(
            "hey hi hello yeah yep yes yup ok okay oh ah so well and but also anyway sure cool right honestly actually thanks no nope",
        )
        val CLOSERS = words("too though then please right thanks ok okay lol haha")
        val JOINERS = words("but and so because or")
        val CLAUSE_STARTS = words(
            "i i'm i'll i've i'd you you're he he's she she's it it's we we're we'll they they're that that's there " +
                "but so because if when",
        )
        val PLAIN = words("ok pm am tv")
    }
}
