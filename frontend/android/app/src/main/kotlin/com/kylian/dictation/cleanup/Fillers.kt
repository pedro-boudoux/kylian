package com.kylian.dictation.cleanup

/**
 * Removes "um" and words that were started twice. It only touches what is certain in every language that
 * Parakeet knows, because it also runs when no language model is there to look at the rest.
 */
object Fillers {
    fun remove(text: String): String {
        val tokens = withoutRestarts(withoutFillers(Token.split(text)))
        // "Hmm." can be all there is to say.
        return if (tokens.isEmpty()) text.trim() else Token.join(tokens)
    }

    internal fun isFiller(token: Token) = token.word in SOMETIMES_A_WORD || SOUND.matches(token.word)

    private fun withoutFillers(tokens: List<Token>): List<Token> {
        val kept = mutableListOf<Token>()
        var capitalize = false
        var hesitated = false
        for ((index, token) in tokens.withIndex()) {
            // "Um" is a word in German and Portuguese, but not between commas.
            val isFiller = SOUND.matches(token.word) || (
                token.word in SOMETIMES_A_WORD && (token.hasComma || (token.word == "um" && token.endsSentence)) &&
                    (tokens.startsSentence(index) || tokens[index - 1].hasComma)
                ) || (token.word == "ah" && token.hasComma && index > 0 && tokens[index - 1].hasComma)
            if (!isFiller) {
                // "The, uh, the build": nobody says a word twice like that on purpose.
                if (hesitated && kept.lastOrNull()?.key == token.key) {
                    capitalize = capitalize || kept.last().isCapitalized
                    kept.removeAt(kept.lastIndex)
                }
                kept += if (capitalize) token.capitalized() else token
                capitalize = false
                hesitated = false
                continue
            }
            hesitated = true
            if (tokens.startsSentence(index)) capitalize = capitalize || token.isCapitalized
            val before = kept.lastOrNull() ?: continue
            // "It was, um, good" had no comma of its own, and "I'm not sure, um." still has to end. But "at 2, um,
            // no, at 3" needs the comma to be a correction.
            val isCorrection = index < tokens.lastIndex && Cues.at(tokens, index + 1) != null
            if ((before.hasComma && !isCorrection) || (token.endsSentence && !before.endsSentence)) {
                kept[kept.lastIndex] = before.withAfter(if (token.endsSentence) token.after else "")
            }
        }
        return kept
    }

    private fun withoutRestarts(tokens: List<Token>): List<Token> {
        val kept = tokens.toMutableList()
        var index = 0
        while (index < kept.size) {
            val length = (LONGEST_RESTART downTo 1).firstOrNull { kept.restartsAfter(index, it) }
            if (length == null) {
                index++
                continue
            }
            val start = kept[index]
            repeat(length) { kept.removeAt(index) }
            kept[index] = kept[index].withBefore(start.before).let { if (start.isCapitalized) it.capitalized() else it }
        }
        return kept
    }

    /**
     * Whether the [length] words at [index] are said again and then go on: "I was, I was thinking". Without
     * going on, as in "I know, I know.", it is meant that way.
     */
    private fun List<Token>.restartsAfter(index: Int, length: Int): Boolean {
        val again = index + length
        if (again + length >= size) return false
        val first = subList(index, again)
        val second = subList(again, again + length)
        if (length == 1 && first.single().key.let { it !in RESTARTED && !(it in RESTARTED_WITH_COMMA && first.single().hasComma) }) return false
        // "That's not what I meant, I meant the other one."
        if (index > 0 && !startsSentence(index) && this[index - 1].key in QUESTION_WORDS) return false
        return first.dropLast(1).all { it.after.isEmpty() } && second.all { it.after.isEmpty() } &&
            // Parakeet can also take it for a sentence: "The hotel is? The hotel is full."
            first.last().let { it.after.isEmpty() || it.after == "," || (length > 1 && it.endsSentence && it.key in Edits.UNFINISHED) } &&
            first.zip(second).all { (a, b) -> a.key == b.key }
    }

    private val SOUND = Regex("uh+m*|um{2,}|erm+|hm+|[aä]hm+|äh+|öh+m*|euh+|ehm+")
    private val SOMETIMES_A_WORD = setOf("um", "er", "eh", "hum")
    private const val LONGEST_RESTART = 4

    private val QUESTION_WORDS = "what where when who why how which".split(' ').toSet()

    /** Saying anything else twice can be on purpose: "very very", "no, no", "nous nous voyons". */
    private val RESTARTED = (
        "a an the i we you he she they it im youre were theyre hes shes its my your our his their this to of in on at for " +
            "from with by and but or if when because can could would should will"
        ).split(' ').toSet()

    /** "I know that that is hard", but not "I know that, that is hard". */
    private val RESTARTED_WITH_COMMA = "that are was were ill ive id have has do not".split(' ').toSet()
}
