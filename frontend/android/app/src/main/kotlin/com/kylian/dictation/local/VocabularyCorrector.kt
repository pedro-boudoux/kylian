package com.kylian.dictation.local

import java.text.Normalizer
import kotlin.math.abs

/**
 * Restores preferred spellings from the personal dictionary in Parakeet output.
 *
 * Ports Kylian's backend vocabulary corrector: matches against accent-stripped keys, rough phonetic
 * codes (for 5+ char terms), and one phonetic edit (for 9+ char terms with matching word count,
 * digits, and non-plural forms). Ranges always refer to the original transcript, so replacements
 * never cascade.
 */
object VocabularyCorrector {
    private data class WordSpan(val start: Int, val end: Int, val key: String)

    private enum class Quality(val rank: Int) {
        EDIT(0),
        SOUND(1),
        KEY(2),
        VERBATIM(3),
    }

    private data class Term(
        val spelling: String,
        val key: String,
        val sound: String,
        val wordCount: Int,
        val prefix: String,
        val suffix: String,
    ) {
        fun candidate(
            text: String,
            rawStart: Int,
            rawEnd: Int,
            windowKey: String,
            windowSound: String,
            windowWordCount: Int,
        ): Candidate? {
            var quality = when {
                windowKey == key -> Quality.KEY
                key.length >= 5 && windowSound == sound -> Quality.SOUND
                key.length >= 9 &&
                    windowWordCount == wordCount &&
                    oneEdit(windowSound, sound) &&
                    digits(windowKey) == digits(key) &&
                    windowSound.removeSuffix("s") != sound &&
                    sound.removeSuffix("s") != windowSound -> Quality.EDIT
                else -> return null
            }

            val hasPrefix = prefix.isEmpty() || text.regionMatches(rawStart - prefix.length, prefix, 0, prefix.length)
            val hasSuffix = suffix.isEmpty() || text.regionMatches(rawEnd, suffix, 0, suffix.length)
            if (key.length < 5 && !(hasPrefix && hasSuffix)) return null

            val start = if (hasPrefix) rawStart - prefix.length else rawStart
            val end = if (hasSuffix) rawEnd + suffix.length else rawEnd
            if (text.substring(start, end) == spelling) {
                quality = Quality.VERBATIM
            }
            return Candidate(start, end, spelling, quality, windowKey.length)
        }
    }

    private data class Candidate(
        val start: Int,
        val end: Int,
        val spelling: String,
        val quality: Quality,
        val length: Int,
    )

    fun apply(text: String, terms: List<String>): String {
        if (terms.isEmpty() || text.isEmpty()) return text

        val buckets = mutableListOf<MutableList<Term>>()
        var maxWords = 0
        for (spelling in terms) {
            val k = key(spelling)
            if (k.isEmpty()) continue
            val sound = phonetic(k)
            val parts = words(spelling)
            val first = parts.firstOrNull() ?: continue
            val last = parts.last()
            if (parts.size + 2 > maxWords) maxWords = parts.size + 2
            while (buckets.size <= sound.length) buckets.add(mutableListOf())
            buckets[sound.length].add(
                Term(
                    spelling = spelling,
                    key = k,
                    sound = sound,
                    wordCount = parts.size,
                    prefix = spelling.substring(0, first.start),
                    suffix = spelling.substring(last.end),
                ),
            )
        }
        if (maxWords == 0) return text

        val textWords = words(text)
        val candidates = mutableListOf<Candidate>()
        for (i in textWords.indices) {
            val first = textWords[i]
            if (first.key == "s" && first.start > 0 && isApostrophe(text[first.start - 1])) continue
            val window = StringBuilder()
            var end = first.start
            var contraction = false
            val limit = minOf(textWords.size, i + maxWords)
            for (j in i until limit) {
                val offset = j - i
                val word = textWords[j]
                if (offset > 0) {
                    val gap = text.substring(end, word.start)
                    val connector = gap == "-" || gap == "." || gap == "/" ||
                        ((gap == "'" || gap == "’") && word.key != "s")
                    if (!connector && !gap.all { it == ' ' || it == '\t' }) break
                    if (hasApostrophe(gap)) contraction = true
                }
                end = word.end
                window.append(word.key)
                val windowKey = window.toString()
                val sound = phonetic(windowKey)
                if (sound.length > buckets.size) break

                var best: Candidate? = null
                val bStart = (sound.length - 1).coerceAtLeast(0)
                val bEnd = (bStart + 3).coerceAtMost(buckets.size)
                for (b in bStart until bEnd) {
                    for (term in buckets[b]) {
                        if (offset >= term.wordCount + 2) continue
                        if (contraction && !hasApostrophe(term.spelling)) continue
                        val found = term.candidate(text, first.start, end, windowKey, sound, offset + 1)
                        if (found != null && (best == null || found.quality.rank > best.quality.rank)) {
                            best = found
                        }
                    }
                }
                if (best != null) candidates.add(best)
            }
        }

        // Prefer exact keys to phonetic guesses, longer matches within each tier, and exact verbatim ties.
        candidates.sortWith(
            compareByDescending<Candidate> { minOf(it.quality.rank, Quality.KEY.rank) }
                .thenByDescending { it.length }
                .thenByDescending { it.quality.rank },
        )

        val occupied = BooleanArray(text.length)
        val chosen = mutableListOf<Candidate>()
        for (c in candidates) {
            var overlap = false
            for (pos in c.start until c.end) {
                if (occupied[pos]) {
                    overlap = true
                    break
                }
            }
            if (!overlap) {
                for (pos in c.start until c.end) occupied[pos] = true
                chosen.add(c)
            }
        }
        chosen.sortBy { it.start }

        val result = StringBuilder(text.length)
        var cursor = 0
        for (c in chosen) {
            result.append(text, cursor, c.start)
            result.append(c.spelling)
            cursor = c.end
        }
        result.append(text, cursor, text.length)
        return result.toString()
    }

    private fun isCombiningMark(ch: Char): Boolean {
        val type = Character.getType(ch)
        return type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt()
    }

    private fun key(text: String): String {
        val nfd = Normalizer.normalize(text, Normalizer.Form.NFD)
        return buildString(nfd.length) {
            for (ch in nfd) {
                if (!isCombiningMark(ch) && ch.isLetterOrDigit()) {
                    append(ch.lowercaseChar())
                }
            }
        }
    }

    private fun words(text: String): List<WordSpan> {
        val out = mutableListOf<WordSpan>()
        var start = -1
        for (i in 0..text.length) {
            val ch = if (i < text.length) text[i] else ' '
            if (ch.isLetterOrDigit()) {
                if (start < 0) start = i
            } else if (!isCombiningMark(ch)) {
                if (start >= 0) {
                    out.add(WordSpan(start, i, key(text.substring(start, i))))
                    start = -1
                }
            }
        }
        return out
    }

    private fun phonetic(k: String): String {
        val out = StringBuilder(k.length)
        var i = 0
        while (i < k.length) {
            val c = k[i]
            val next = if (i + 1 < k.length) k[i + 1] else null
            val sound = when {
                c == 'p' && next == 'h' -> {
                    i++
                    'f'
                }
                (c == 'c' || c == 'q') && (next == 'a' || next == 'o' || next == 'u') -> 'k'
                (c == 'c' && (next == 'e' || next == 'i')) || c == 'z' -> 's'
                c == 'x' && out.isEmpty() -> 's'
                c == 'y' -> 'i'
                c == 'v' -> 'b'
                else -> c
            }
            if (!sound.isLetter() || out.isEmpty() || out[out.length - 1] != sound) {
                out.append(sound)
            }
            i++
        }
        return out.toString()
    }

    private fun digits(k: String): String = buildString {
        for (ch in k) if (ch.isDigit()) append(ch)
    }

    private fun oneEdit(a: String, b: String): Boolean {
        if (abs(a.length - b.length) > 1) return false
        val short = if (a.length <= b.length) a else b
        val long = if (a.length <= b.length) b else a
        var diff = -1
        for (i in short.indices) {
            if (short[i] != long[i]) {
                diff = i
                break
            }
        }
        if (diff < 0) return true
        val skip = if (short.length == long.length) 1 else 0
        return short.substring(diff + skip) == long.substring(diff + 1)
    }

    private fun isApostrophe(ch: Char) = ch == '\'' || ch == '’'
    private fun hasApostrophe(text: String) = text.any(::isApostrophe)
}
