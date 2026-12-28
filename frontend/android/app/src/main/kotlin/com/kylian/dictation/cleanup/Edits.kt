package com.kylian.dictation.cleanup

/**
 * A language model proposes a cleaned up version of what was said, and this decides about every change in
 * it. A change goes through when there is a visible reason for it: a filler, a repeat, a sentence that was
 * given up, a spoken correction, or a word that sounds the same. Wherever there is none, the user's own
 * words stay. So the model can never answer a question, translate, add something or leave something out.
 */
object Edits {
    /** What is left of [proposed]. [names] are words from the user's dictionary, which are spelled right. */
    fun review(said: String, proposed: String, names: List<String> = emptyList()): String {
        val old = Token.split(said)
        val new = Token.split(proposed)
        val pairs = align(old, new)
        if (pairs.size * 2 < minOf(old.size, new.size) || pairs.isEmpty()) return said
        val known = names.flatMap(Token::split).map(Token::key).toSet()

        val result = mutableListOf<Token>()
        val match = pairs.toMap()
        var at = 0
        var refused = false

        /** Next to words that stay after all, the punctuation has to stay the same too. */
        fun addUnchanged(end: Int, beforeRefused: Boolean) {
            for (index in at until end) {
                val asSpoken = (refused && index == at) || (beforeRefused && index == end - 1)
                result += if (asSpoken) old[index] else old[index].punctuatedLike(new[match.getValue(index)], known)
            }
        }
        for (change in changes(pairs, old, new, known)) {
            val accepted = change.isExplained(old, new, known)
            addUnchanged(change.old.first, beforeRefused = !accepted)
            result += if (accepted) new.slice(change.new) else old.slice(change.old)
            refused = !accepted
            at = change.oldEnd
        }
        addUnchanged(old.size, beforeRefused = false)
        if (result.isEmpty()) return said
        if (old.first().isCapitalized || new.first().isCapitalized) result[0] = result[0].capitalized()
        return Token.join(result)
    }

    /**
     * Whether anything in [text] sounds like a correction or a sentence that was given up. Without that, a
     * model can only change some punctuation, or a word that was misheard.
     */
    fun areLikely(text: String): Boolean {
        val tokens = Token.split(text)
        return Corrections.mayBeIn(text) || (1 until tokens.size).any { index ->
            // "On the, on my desk" breaks off. "What is this for?" does not, because nothing starts again.
            val before = tokens[index - 1]
            before.key in UNFINISHED && !(before.key in EMPHATIC && before.key == tokens[index].key) && (
                before.hasComma ||
                    (before.endsSentence && tokens.subList(maxOf(0, index - LONGEST_RESTART), index).any { it.key == tokens[index].key })
                )
        }
    }

    /** The model likes to write 3 as "three", and to spell names its own way. */
    private fun Token.punctuatedLike(other: Token, names: Set<String>) =
        if (key == other.key && key !in names) other else withBefore(other.before).withAfter(other.after)

    private fun Token.isSameAs(other: Token) = key == other.key || (Numbers.VALUES[key] ?: key) == (Numbers.VALUES[other.key] ?: other.key)

    /** The words [old] became the words [new]. Either can be empty. */
    private class Change(val old: IntRange, val new: IntRange) {
        val oldEnd get() = old.last + 1
        operator fun plus(next: Change) = Change(old.first..next.old.last, new.first..next.new.last)
    }

    private fun changes(pairs: List<Pair<Int, Int>>, old: List<Token>, new: List<Token>, names: Set<String>): List<Change> {
        val changes = mutableListOf<Change>()
        var oldAt = 0
        var newAt = 0
        for ((oldNext, newNext) in pairs + (old.size to new.size)) {
            if (oldNext > oldAt || newNext > newAt) changes += Change(oldAt until oldNext, newAt until newNext)
            oldAt = oldNext + 1
            newAt = newNext + 1
        }
        // A correction can change words in several places, which only make sense together: always what comes
        // after it, and what comes before it when it makes no sense alone.
        var index = 0
        while (index < changes.lastIndex) {
            val (one, next) = changes.subList(index, index + 2)
            val belongs = Cues.last(old.slice(one.old)) != null ||
                (Cues.last(old.slice(next.old)) != null && !next.isExplained(old, new, names))
            if (belongs && next.old.first - one.oldEnd <= NEARBY_WORDS) {
                changes[index] = one + next
                changes.removeAt(index + 1)
            } else {
                index++
            }
        }
        return changes
    }

    private fun Change.isExplained(all: List<Token>, proposed: List<Token>, names: Set<String>): Boolean {
        val gone = all.slice(old)
        val came = proposed.slice(new)
        if (gone.isEmpty()) return false
        if (came.isEmpty()) {
            val real = withoutFillers(gone, all.startsSentence(old.first))
            if (real.isEmpty() || isRepeat(real, all) || isGivenUp(real, all)) return true
        } else if (soundsTheSame(gone, came, all, names)) {
            return true
        }
        return isCorrection(gone, came, all)
    }

    /** Also without "well," or "you know," where a comma says that the sentence does not need it. */
    private fun withoutFillers(tokens: List<Token>, startsSentence: Boolean): List<Token> {
        val kept = mutableListOf<Token>()
        var index = 0
        while (index < tokens.size) {
            val opens = startsSentence && kept.isEmpty()
            val phrase = (2 downTo 1).map { index until index + it }.firstOrNull { range ->
                range.last < tokens.size && tokens[range.last].hasComma &&
                    (tokens.phrase(range) in EMPTY_WORDS || (opens && tokens.phrase(range) in EMPTY_OPENERS))
            }
            if (phrase == null && !Fillers.isFiller(tokens[index])) kept += tokens[index]
            index = (phrase?.last ?: index) + 1
        }
        return kept
    }

    /** "I was, um, I was thinking". Twice for emphasis is not a repeat. */
    private fun Change.isRepeat(gone: List<Token>, all: List<Token>): Boolean {
        val next = withoutFillers(all.drop(oldEnd), startsSentence = false)
        val before = withoutFillers(all.take(old.first), startsSentence = true)
        val keys = gone.map(Token::key)
        if (keys.all(EMPHATIC::contains) && listOf(0, gone.size).none { next.getOrNull(it)?.key in SUBJECTS }) return false
        // "On the, on my desk"
        val changed = keys.first() == next.firstOrNull()?.key && keys.last() in UNFINISHED && keys.size <= LONGEST_RESTART
        return changed || before.takeLast(keys.size).map(Token::key) == keys || (
            next.size >= keys.size && next.take(keys.size - 1).map(Token::key) == keys.dropLast(1) &&
                next[keys.size - 1].continues(gone.last())
            )
    }

    /** "I'm" goes on after "I", and "qu’on" after "que". */
    private fun Token.continues(started: Token) =
        key.startsWith(started.key) || ('\'' in word && started.key.startsWith(Token(word.substringBefore('\'')).key))

    /** "If you could just, can you check the door?" */
    private fun Change.isGivenUp(gone: List<Token>, all: List<Token>) =
        gone.size >= 2 && all.startsSentence(old.first) && oldEnd < all.size && gone.last().key in UNFINISHED &&
            gone.last().hasComma && gone.none(Token::endsSentence) && Cues.last(gone) == null

    /**
     * "At 2, no, 3" becomes "at 3". What was said last has to be what is left, and something must have been
     * said before it: "No, I can't" is not a correction.
     */
    private fun Change.isCorrection(gone: List<Token>, came: List<Token>, all: List<Token>): Boolean {
        val cue = Cues.last(gone) ?: return false
        val before = gone.take(cue.first).filterNot(Fillers::isFiller)
        if (before.isEmpty() || before.size > LONGEST_CORRECTED) return false
        // "I'm sorry, but I don't agree"
        if (gone[cue.first].key == "sorry" && before.last().key in APOLOGETIC) return false
        val after = gone.drop(cue.last + 1).filterNot(Fillers::isFiller)
        // "Maple Street, sorry, Maple Avenue" only says "Maple" once in the end.
        val left = (came + all.take(old.first).takeLast(NEARBY_WORDS)).map(Token::key)
        val joined = came.joinToString("", transform = Token::key)
        // "Thirty three" can come back as "thirty-three".
        val sameEnd = joined.isNotEmpty() && after.joinToString("", transform = Token::key).endsWith(joined)
        if (!sameEnd) {
            if (came.any { word -> gone.none { it.key == word.key } }) return false
            if (after.any { it.key !in left && it.key !in LINKS }) return false
        }
        val fromTheStart = all.startsSentence(old.first) && (before.size > 2 || before.any(Token::endsSentence))
        if (!fromTheStart || Cues.isCancelling(gone, cue)) return true
        // "I finished it. No, I can't come." is not a correction. "The red one. No, the blue one." is.
        val instead = (after + all.drop(oldEnd).take(before.size + 1)).map(Token::key)
        return before.count { it.key in instead } * 2 >= before.size
    }

    private fun Change.soundsTheSame(gone: List<Token>, came: List<Token>, all: List<Token>, names: Set<String>): Boolean {
        val was = gone.joinToString("", transform = Token::key)
        val now = came.joinToString("", transform = Token::key)
        if (was == now) return true
        if (gone.size != came.size) return false
        return gone.indices.all { index ->
            val from = gone[index].key
            val to = came[index].key
            val isName = from in names || (gone[index].isCapitalized && !all.startsSentence(old.first + index) && from.length > 1)
            from == to || HOMOPHONES.any { from in it && to in it } || (!isName && isMisspelled(from, to))
        }
    }

    private fun isMisspelled(from: String, to: String): Boolean {
        val isWord = (from + to).none(Char::isDigit) && from in Corrections.NEGATIONS == to in Corrections.NEGATIONS
        // "Answering" is not a misheard "answer".
        val isInflected = from.startsWith(to) || to.startsWith(from)
        return isWord && !isInflected && from.length >= SPELLED_ALIKE &&
            distance(from, to) * SPELLED_ALIKE <= maxOf(from.length, to.length)
    }

    private fun distance(a: String, b: String): Int {
        var row = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val next = IntArray(b.length + 1)
            next[0] = i + 1
            for (j in b.indices) {
                next[j + 1] = minOf(row[j] + if (a[i] == b[j]) 0 else 1, row[j + 1] + 1, next[j] + 1)
            }
            row = next
        }
        return row[b.length]
    }

    /** Pairs of the same words in the same order: as many as possible, with as few changes in between as possible. */
    private fun align(old: List<Token>, new: List<Token>): List<Pair<Int, Int>> {
        // The best score from here on, right after a pair and right after a change.
        val paired = Array(old.size + 1) { IntArray(new.size + 1) }
        val changed = Array(old.size + 1) { IntArray(new.size + 1) }
        for (i in old.indices.reversed()) {
            for (j in new.indices.reversed()) {
                val skip = maxOf(changed[i + 1][j], changed[i][j + 1])
                val pair = if (old[i].isSameAs(new[j])) paired[i + 1][j + 1] + PAIR_SCORE else -1
                changed[i][j] = maxOf(skip, pair)
                paired[i][j] = maxOf(skip - 1, pair)
            }
        }
        val pairs = mutableListOf<Pair<Int, Int>>()
        var i = 0
        var j = 0
        while (i < old.size && j < new.size) {
            val score = if (pairs.lastOrNull() == (i - 1 to j - 1)) paired[i][j] else changed[i][j]
            when {
                old[i].isSameAs(new[j]) && score == paired[i + 1][j + 1] + PAIR_SCORE -> pairs += i++ to j++
                changed[i + 1][j] >= changed[i][j + 1] -> i++
                else -> j++
            }
        }
        return pairs
    }

    private fun words(text: String) = text.split(' ').toSet()
    private fun phrases(text: String) = text.split(", ").toSet()

    private const val PAIR_SCORE = 4
    private const val NEARBY_WORDS = 3
    private const val LONGEST_RESTART = 4
    private const val LONGEST_CORRECTED = 20
    private const val SPELLED_ALIKE = 4

    // These are [Token.key]s.

    /** What connects a correction to its sentence, and can go when the sentence is put back together. */
    private val LINKS = words(
        "a an the i we you he she they it its im is are was be that this to of in on at for from with by and or but " +
            "make made mean meant said say more like just better works instead should rather one actually no wait sorry",
    )
    private val EMPTY_WORDS = phrases("you know, like, basically")
    private val EMPTY_OPENERS = phrases("well, so, i mean, oh")
    private val EMPHATIC = words("very really so no yes yeah bye ha much way far many long never more again")
    private val SUBJECTS = words("i im ive ill you youre he hes she shes it its we were well they theyre the a my your that this there")
    private val APOLOGETIC = words("im am so very really were was be feel")

    /** Nobody ends a sentence like this. */
    internal val UNFINISHED = words(
        "a an the to of in on at for from with by and or but if that this my your our his her their is are was were be " +
            "can could would should will do does did have has just maybe want need like about because when what i we you " +
            "probably going really",
    )

    /** Words that Parakeet cannot tell apart. Their spelling alone is too different to see it. */
    private val HOMOPHONES = listOf(
        "their there theyre", "to too two", "your youre", "its", "no know", "new knew", "by buy bye", "right write", "here hear",
        "whole hole", "would wood", "one won", "ate eight", "break brake", "piece peace", "week weak", "wear where", "see sea",
        "our hour", "weather whether", "accept except", "accepted excepted", "affect effect", "cash cache", "cashed cached",
        "lose loose", "then than", "threw through", "wait weight", "way weigh", "for four", "been bean", "sent cent scent",
        "some sum", "son sun", "red read", "led lead", "past passed", "patients patience", "principal principle", "site sight cite",
        "steal steel", "stairs stares", "waist waste", "which witch", "whos whose", "allowed aloud", "bare bear", "board bored",
        "cell sell", "fair fare", "mail male", "main mane", "pair pear", "plain plane", "rain reign", "road rode", "role roll",
        "sale sail", "seam seem", "sew so sow", "stationary stationery", "tail tale", "throne thrown", "are our", "of have",
    ).map(::words)
}
