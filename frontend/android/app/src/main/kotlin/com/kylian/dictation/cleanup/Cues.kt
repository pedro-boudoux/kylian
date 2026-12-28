package com.kylian.dictation.cleanup

/** How people say that they are about to correct themselves. */
internal object Cues {
    /** The last cue in [words]. */
    fun last(words: List<Token>): IntRange? {
        for (last in words.indices.reversed()) {
            for (first in maxOf(0, last - LONGEST + 1)..last) {
                val range = first..last
                if (words.phrase(range).let { it in CUES || it in CANCELLING }) return range
            }
        }
        return null
    }

    /** The longest cue that starts at [index]. */
    fun at(words: List<Token>, index: Int): IntRange? = (LONGEST downTo 1).map { index until index + it }
        .firstOrNull { it.last < words.size && words.phrase(it).let { phrase -> phrase in CUES || phrase in CANCELLING } }

    /** Whether the cue takes back a whole sentence, not only a few words. */
    fun isCancelling(words: List<Token>, cue: IntRange) = words.phrase(cue) in CANCELLING

    private fun phrases(text: String) = text.split(", ").toSet()

    private const val LONGEST = 3
    private val CUES = phrases(
        "no, no wait, wait no, oh wait, wait, no sorry, sorry, sorry no, i mean, i meant, no i mean, sorry i meant, actually, " +
            "no actually, actually no, or actually, or rather, rather, well, correction, make that, no make that, " +
            "actually make that, nein, ach nein, ich meine, quatsch, non, enfin non, enfin, je veux dire, pardon, perdón, " +
            "digo, mejor dicho, quiero decir, não, quer dizer, ou melhor, desculpa, anzi, cioè, scusa, volevo dire",
    )
    private val CANCELLING = phrases(
        "scratch that, no scratch that, strike that, forget that, cancel that, never mind, no never mind, nevermind",
    )
}
