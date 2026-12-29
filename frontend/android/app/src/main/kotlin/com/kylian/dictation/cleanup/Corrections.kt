package com.kylian.dictation.cleanup

/**
 * Applies spoken corrections that leave no doubt about what they replace: "at 2, no, 3", or "by the fifth,
 * sorry, by the sixth". That is instant, and works without a language model. Everything else is left alone.
 */
object Corrections {
    fun apply(text: String): String {
        val tokens = Token.split(text).toMutableList()
        var index = 1
        var found = false
        while (index < tokens.size) {
            val cue = Cues.at(tokens, index)?.takeIf { isSetOff(tokens, it) }
            val corrected = cue?.let { replaceSameKind(tokens, it) ?: replaceFromSameWord(tokens, it) ?: replaceOneWord(tokens, it) }
            if (corrected == null) {
                index++
                continue
            }
            found = true
            tokens.subList(corrected.from, corrected.until).clear()
            tokens.addAll(corrected.from, corrected.words)
            index = corrected.from + 1
        }
        return if (found) Token.join(tokens) else text
    }

    /**
     * Whether a correction could follow, but not one that is certain. Then a language model may know. Without
     * that, [text] only has a "no" or an "actually" like any other text.
     */
    fun mayBeIn(text: String): Boolean {
        val tokens = Token.split(text)
        return (1 until tokens.size).any { index ->
            val cue = Cues.at(tokens, index)
            cue != null && isSetOff(tokens, cue) && isPlausible(tokens, cue)
        }
    }

    /** [words] come in the place of the tokens [from] up to [until]. */
    private class Corrected(val from: Int, val until: Int, val words: List<Token>)

    /** "No" is only a cue between commas, "I mean" and "2 actually 3" also without. */
    private fun isSetOff(tokens: List<Token>, cue: IntRange): Boolean {
        if (cue.last == tokens.lastIndex) return false
        val kind = kindOf(tokens, afterHedge(tokens, cue))
        if (kind != null && kind == kindOf(tokens, cue.first - 1)) return true
        val isPhrase = cue.first != cue.last
        val sameKind = kind != null && (maxOf(0, cue.first - NEARBY) until cue.first).any { kindOf(tokens, it) == kind }
        return tokens[cue.first - 1].after.isNotEmpty() && (isPhrase || sameKind || tokens[cue.last].hasComma)
    }

    private fun isPlausible(tokens: List<Token>, cue: IntRange): Boolean {
        if (Cues.isCancelling(tokens, cue) || !tokens[cue.first - 1].endsSentence) return true
        // A new sentence: "Sorry, at 1." and "No, the blue one." replace something, "Actually, let's wait a bit" does not.
        val instead = clauseAfter(tokens, cue)
        val earlier = (sentenceBefore(tokens, cue) until cue.first)
        return instead.count() <= SHORT || earlier.any { tokens[it].key == tokens[instead.first].key } ||
            instead.take(SHORT).any { new -> kindOf(tokens, new) != null && earlier.any { kindOf(tokens, it) == kindOf(tokens, new) } }
    }

    /** "At 2, no, 3", "Mark, I mean Mike" and "three people. Actually, make that four." */
    private fun replaceSameKind(tokens: List<Token>, cue: IntRange): Corrected? {
        val new = afterHedge(tokens, cue)
        val kind = kindOf(tokens, new) ?: return null
        val earliest = maxOf(sentenceBefore(tokens, cue), cue.first - NEARBY)
        val oldLast = (cue.first - 1 downTo earliest).firstOrNull { kindOf(tokens, it) == kind } ?: return null
        var old = oldLast
        while (old > earliest && kindOf(tokens, old - 1) == kind && tokens[old - 1].after.isEmpty()) old--
        var newLast = new
        while (tokens[newLast].after.isEmpty() && kindOf(tokens, newLast + 1) == kind) newLast++

        val between = tokens.subList(oldLast + 1, cue.first)
        val following = if (tokens[newLast].after.isEmpty()) tokens.drop(newLast + 1) else emptyList()
        val next = following.firstOrNull()?.key
        // "Mark, no, Mike from work", but "I talked to Mark, no, Mike called me"
        if (next in VERBS || (kind == Kind.NAME && next != null && next !in PREPOSITIONS && next !in JOINERS)) return null
        // "Monday, well, Tuesday too" and "It's 4. No, 5 people came."
        val addsMore = clauseAfter(tokens, cue).last - newLast >= 2 && tokens[cue.first - 1].endsSentence && next !in PREPOSITIONS
        if (isNegated(tokens, old, cue) || next in ALSO || addsMore) return null
        val sameUnit = between.map(Token::key) == following.take(between.size).map(Token::key)
        return when {
            sameUnit -> Corrected(old, new, emptyList())
            // The unit is not said again: "twenty minutes, no, thirty."
            following.isEmpty() && kind != Kind.NAME && between.size <= LONGEST_UNIT -> {
                val words = tokens.subList(new, newLast + 1).toMutableList()
                val end = words.last().after
                words[words.lastIndex] = words.last().withAfter("")
                Corrected(old, newLast + 1, words + between.dropLast(1) + between.last().withAfter(end))
            }
            else -> null
        }?.startingLike(tokens, new)
    }

    /** "By the fifth, no, by the sixth": it starts again with the same word. */
    private fun replaceFromSameWord(tokens: List<Token>, cue: IntRange): Corrected? {
        val new = cue.last + 1
        val earliest = maxOf(sentenceBefore(tokens, cue), cue.first - LONGEST)
        val old = (cue.first - 1 downTo earliest).firstOrNull { tokens[it].key == tokens[new].key } ?: return null
        val length = cue.first - old
        val clause = clauseAfter(tokens, cue)
        val isSmall = tokens[new].key in SMALL_WORDS || tokens[new].key in PREPOSITIONS
        // "I like the red one, no, the blue one is better" starts a new sentence. "On page two, no, on page three" does not.
        fun startsNew(index: Int) = tokens.getOrNull(index)?.key in VERBS && tokens[new].key !in PREPOSITIONS
        // "I was late, sorry, I was driving" is about two things.
        val sameStart = tokens.getOrNull(new + 1)?.key == tokens.getOrNull(old + 1)?.key && tokens[cue.first].word != "sorry"
        if (length < 2 || clause.count() < 2 || isNegated(tokens, old, cue) || !(isSmall || sameStart)) return null
        val matching = new + length - 1
        if ((0 until length).all { tokens.getOrNull(new + it)?.key == tokens[old + it].key }) return null
        val sameEnd = matching in clause && !(tokens[matching].after.isEmpty() && startsNew(matching + 1)) &&
            (tokens[matching].key == tokens[cue.first - 1].key || kindOf(tokens, matching).let { it != null && it == kindOf(tokens, cue.first - 1) })
        val sameLength = clause.count() <= length + 1 && !(isSmall && clause.any(::startsNew))
        return if (sameEnd || sameLength) Corrected(old, new, emptyList()).startingLike(tokens, new) else null
    }

    /** "Tea, no, coffee": one word for the one before. After "sorry" or "well" it is more often something else. */
    private fun replaceOneWord(tokens: List<Token>, cue: IntRange): Corrected? {
        val new = cue.last + 1
        val old = cue.first - 1
        val isCertain = tokens.phrase(cue) in REPLACING && tokens[old].hasComma && tokens[cue.last].hasComma &&
            tokens.getOrNull(new)?.after.orEmpty().isNotEmpty() && !tokens.startsSentence(old)
        val isWord = tokens.getOrNull(new)?.key.let { it != null && it !in NOT_INSTEAD && it !in VERBS && it !in NEGATIONS }
        return if (isCertain && isWord && !isNegated(tokens, old, cue)) Corrected(old, new, emptyList()) else null
    }

    /** "More like thirty" and "make it thirty" are about thirty. */
    private fun afterHedge(tokens: List<Token>, cue: IntRange): Int {
        val start = cue.last + 1
        val hedge = (2 downTo 1).firstOrNull { start + it < tokens.size && tokens.phrase(start until start + it) in HEDGES }
        return start + (hedge ?: 0)
    }

    /** What replaces the first word of a sentence gets its capital. */
    private fun Corrected.startingLike(tokens: List<Token>, new: Int): Corrected {
        if (!tokens.startsSentence(from) || !tokens[from].isCapitalized) return this
        return if (words.isEmpty()) {
            Corrected(from, until + 1, listOf(tokens[new].capitalized()))
        } else {
            Corrected(from, until, listOf(words.first().capitalized()) + words.drop(1))
        }
    }

    /** "I don't need two, no, I need three" says the same thing twice. A question can have an answer. */
    private fun isNegated(tokens: List<Token>, from: Int, cue: IntRange) =
        tokens.subList(maxOf(0, from - 3), cue.first).any { it.key in NEGATIONS } || tokens[cue.first - 1].after.any { it in "?!" }

    /** Where the sentence before the [cue] starts. */
    private fun sentenceBefore(tokens: List<Token>, cue: IntRange): Int {
        var start = cue.first - 1
        while (start > 0 && !tokens.startsSentence(start)) start--
        return start
    }

    /** From the end of the [cue] to the next punctuation. */
    private fun clauseAfter(tokens: List<Token>, cue: IntRange): IntRange {
        var last = cue.last + 1
        while (last < tokens.lastIndex && tokens[last].after.isEmpty()) last++
        return cue.last + 1..last
    }

    private enum class Kind { NUMBER, ORDINAL, DAY, MONTH, NAME }

    private fun kindOf(tokens: List<Token>, index: Int): Kind? {
        val token = tokens.getOrNull(index) ?: return null
        return when {
            token.key in DAYS -> Kind.DAY
            token.key in MONTHS && token.isCapitalized -> Kind.MONTH
            token.key in ORDINALS || ORDINAL.matches(token.key) -> Kind.ORDINAL
            token.key.any(Char::isDigit) || token.key in Numbers.WORDS -> Kind.NUMBER
            token.isCapitalized && token.key.length > 1 && !tokens.startsSentence(index) && !token.word.startsWith("i'") -> Kind.NAME
            else -> null
        }
    }

    private fun words(text: String) = text.split(' ').toSet()

    private const val NEARBY = 4
    private const val LONGEST = 6
    private const val SHORT = 4
    private const val LONGEST_UNIT = 3
    private val HEDGES = setOf("more like", "make it", "make that", "like", "about", "around", "maybe", "it's")
    private val REPLACING = setOf("no", "no wait", "wait no", "i mean", "no i mean", "or rather", "rather", "nein", "non", "não", "anzi")
    private val ORDINAL = Regex("""\d+(st|nd|rd|th)""")

    // These are [Token.key]s.
    private val DAYS = words(
        "monday tuesday wednesday thursday friday saturday sunday today tomorrow tonight montag dienstag mittwoch donnerstag " +
            "freitag samstag sonntag lunes martes miercoles jueves viernes sabado domingo lundi mardi mercredi jeudi vendredi " +
            "samedi dimanche",
    )
    private val MONTHS = words("january february march april may june july august september october november december")
    private val ORDINALS = words(
        "first second third fourth fifth sixth seventh eighth ninth tenth eleventh twelfth thirteenth fourteenth fifteenth " +
            "sixteenth seventeenth eighteenth nineteenth twentieth thirtieth",
    )
    private val ALSO = words("too also either")
    private val JOINERS = words("and or but because if when so then instead please tonight today tomorrow now")
    private val NOT_INSTEAD = words(
        "thanks really seriously sorry wait right ok okay please yes yeah actually honestly exactly absolutely nice good i you he " +
            "she it we they me him her us them this that so well maybe",
    )
    private val PREPOSITIONS = words("to in on at for from with by of before after until")
    private val SMALL_WORDS = words(
        "a an the my your his her our their next last this that " +
            "am um im der die das dem den a las los la el en para le les au aux dans la na no nas alle al",
    )
    private val VERBS = words(
        "is are was were be been has have had do does did will would can could should may might must works worked sounds looks " +
            "seems needs wants goes comes says said",
    )
    internal val NEGATIONS = words(
        "no not never none nothing nobody nowhere neither nor without cant dont doesnt didnt wont isnt arent wasnt werent " +
            "couldnt wouldnt shouldnt havent hasnt",
    )
}

internal object Numbers {
    /** From "zero" to "ninetynine", as digits. */
    val VALUES = buildMap {
        val small = (
            "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen " +
                "seventeen eighteen nineteen"
            ).split(' ')
        small.forEachIndexed { number, word -> put(word, "$number") }
        "twenty thirty forty fifty sixty seventy eighty ninety".split(' ').forEachIndexed { index, word ->
            put(word, "${index + 2}0")
            for (digit in 1..9) put(word + small[digit], "${index + 2}$digit")
        }
    }

    /** "One" is mostly not a number: "the blue one". */
    val WORDS = VALUES.keys - "one" + setOf("hundred", "thousand", "million", "billion")
}
