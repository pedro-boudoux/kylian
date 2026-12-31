package com.kylian.dictation.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Transcribes a dictation while the user is still speaking.
 *
 * Follows the backend's live transcription, tuned for a phone: every possible end of speech, or every
 * 0.9 seconds without one, starts a Parakeet pass covering new speech plus a small overlap. Passes
 * are spliced where neighboring words agree in text and timestamp, and optional passes recover
 * skipped opening phrases or uncertain single words.
 *
 * The pass at a possible end of speech looks back only briefly, as the user may be waiting for it. If
 * they are not, it is repeated with more context. When recording ends, any superseded in-flight pass
 * is cancelled immediately so the native engine aborts and serves the final pass right away.
 */
object LiveTranscriber {
    const val SAMPLE_RATE = 16_000
    internal const val SLICE = SAMPLE_RATE / 50 // 20 ms
    private const val PAUSE_SLICES = 8

    /**
     * A pass starts this soon after a word, in case the user is done. If they go on before it is a
     * real pause, the pass is dropped.
     */
    private const val EARLY_SLICES = 2

    /** Once the user is done and it has been quiet for this long, nothing more is coming. */
    private const val SETTLED_SLICES = 5
    private const val MARGIN_SLICES = 7
    private const val SURE = 0.8f
    private const val MAX_LONE_SLICES = 60
    private const val TIGHT_MARGIN_SLICES = 1
    private const val LEVEL_HISTORY_SLICES = 30 * 50
    private const val MIN_CONTRAST_DB = 12.0f

    /** Speech without a pause is transcribed this often, so little is left to do at the end. */
    private const val MAX_WAIT_SLICES = 45

    /** The very first pass comes sooner, because the first words show that Kylian hears the user. */
    private const val FIRST_WAIT_SLICES = 25

    /** So much speech can already have a word in it. */
    private const val GLIMPSE_SLICES = 10

    /**
     * No pass has more new speech than 20 seconds. The time for a pass grows faster than its length: 10
     * seconds take 2 on a Pixel 7 Pro, but 165 seconds take 92.
     */
    private const val MAX_PASS_SLICES = 20 * 50

    /** Without a clear difference between speech and background, everything counts as speech, in parts of this length. */
    private const val NOISY_SLICES = 10 * 50

    /**
     * How far a pass reaches back into earlier text at first, and with each retry. Reaching back further
     * than this would keep the user waiting for seconds.
     */
    private class Reach(val overlapCs: IntArray, val gapSearchCs: Int)

    private val THOROUGH = Reach(intArrayOf(150, 300, 600), gapSearchCs = 100)

    /**
     * For the pass the user may be waiting for. Now and then the engine hears nothing in a short pass,
     * and starting it only slightly earlier brings the words back.
     */
    private val QUICK = Reach(intArrayOf(80, 200, 400), gapSearchCs = 40)

    /** Nobody can say so many words at the same moment. */
    private const val WORDS_AT_ONCE = 3

    private const val EDGE_CS = 120
    private const val TIME_TOLERANCE_CS = 40
    private const val LONG_WORD = 4
    private const val NEARBY_CS = 50
    private const val REPEAT_CS = 200
    private const val LONG_SILENCE_CS = 300
    private const val MAX_RETRIES = 2
    private const val MAX_REPEAT_CS = 2_000

    private const val OPENING_SLICES = 20
    private const val OPENING_DB = 10.0f

    internal sealed interface Purpose {
        data class NewSpeech(val tight: IntRange?) : Purpose
        data object Opening : Purpose
        data object SecondOpinion : Purpose

        /** Repeats a quick pass with more context, unless the user is done or goes on first. */
        data class Review(val before: List<Token>) : Purpose
    }

    internal data class Pass(
        /** Half-open sample range `[start, endExclusive)` passed to the engine. */
        val start: Int,
        val endExclusive: Int,
        /** Sample index up to which all prior speech is accounted for once accepted. */
        val heard: Int,
        val purpose: Purpose,
        /** Started right after a word, before it was clear that the user paused. */
        val early: Boolean = false,
        /** Where the same pass would start with more context. */
        val reviewFrom: Int = start,
    ) {
        val sampleCount: Int get() = (endExclusive - start).coerceAtLeast(0)

        /** Seconds of audio plus fixed per-pass overhead to judge whether waiting beats restarting. */
        fun work(): Double = sampleCount.toDouble() / SAMPLE_RATE + 0.5
    }

    private class Running(
        val pass: Pass,
        val startedNanos: Long,
        val deferred: Deferred<List<Token>>,
    )

    /**
     * [userDone] completes when the user says they are done, with the number of samples recorded by then.
     * [audio] can still have some of those to deliver, and goes on for a moment after them.
     * [onText] gets the text so far whenever there is more of it. Its last words can still change. It is
     * marked as paused when it has everything that was said, and the user is not talking right now.
     */
    suspend fun transcribe(
        decoder: SpeechDecoder,
        audio: ReceiveChannel<ShortArray>,
        userDone: Deferred<Int> = CompletableDeferred(),
        onText: (text: String, paused: Boolean) -> Unit = { _, _ -> },
        clockNanos: () -> Long = System::nanoTime,
    ): String = coroutineScope {
        decoder.warmUp()
        val dictation = Dictation()
        var running: Running? = null

        /**
         * A look at the very first words, only to show that Kylian hears the user. The text does not come from
         * here, and it makes way for every pass.
         */
        var glimpse: Deferred<List<Token>>? = null
        var hasShownWords = false
        var audioClosed = false
        var doneAt: Int? = null
        var pace = 0.2

        fun look(samples: ShortArray) = async {
            try {
                decoder.decode(samples).withoutInvented()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // The first pass has the same problem, and there it counts.
                emptyList()
            }
        }

        fun launchPass(pass: Pass): Running {
            val slice = dictation.copySamples(pass.start, pass.endExclusive)
            val deferred = async {
                try {
                    decoder.decode(slice).withoutInvented()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    when (pass.purpose) {
                        is Purpose.NewSpeech -> throw error
                        else -> emptyList()
                    }
                }
            }
            return Running(pass, clockNanos(), deferred)
        }

        fun show(text: String, paused: Boolean) {
            if (text.isNotEmpty()) hasShownWords = true
            onText(text, paused)
        }

        /** [active] misses the latest speech, and one new pass over everything unheard would end sooner. */
        fun isSlowerThanRestart(active: Running): Boolean {
            if (!dictation.speechAfter(active.pass.heard)) return false
            val elapsed = (clockNanos() - active.startedNanos).coerceAtLeast(0L) / 1_000_000_000.0
            val remaining = active.pass.work() * pace - elapsed
            val saved = (active.pass.heard - dictation.heard).toDouble() / SAMPLE_RATE * pace
            return remaining > saved
        }

        try {
            while (!audioClosed) {
                val active = running
                select<Unit> {
                    audio.onReceiveCatching { result ->
                        val chunk = result.getOrNull()
                        if (chunk == null) audioClosed = true else dictation.push(chunk)
                    }
                    active?.deferred?.onAwait { tokens ->
                        running = null
                        val elapsed = ((clockNanos() - active.startedNanos).coerceAtLeast(1L)) / 1_000_000_000.0
                        pace = elapsed / active.pass.work()
                        dictation.accept(active.pass, tokens)
                        show(dictation.text(), dictation.hasPaused())
                    }
                    glimpse?.onAwait { tokens ->
                        glimpse = null
                        show(tokens.joinToString("", transform = Token::text).trim(), false)
                    }
                    if (doneAt == null) userDone.onAwait { doneAt = it }
                }
                // The recorder keeps a short tail in case Done cut off a word. After silence it need not.
                if (doneAt?.let(dictation::hasSettledAfter) == true) audioClosed = true
                if (audioClosed) break

                running?.let {
                    val superseded = when (it.pass.purpose) {
                        is Purpose.NewSpeech -> dictation.wentOnAfter(it.pass) || (dictation.mayBeDone() && isSlowerThanRestart(it))
                        is Purpose.Review -> dictation.hasNewSpeechPass()
                        else -> false
                    }
                    if (superseded) {
                        it.deferred.cancel()
                        running = null
                    }
                }
                if (running == null) running = dictation.nextPass()?.let {
                    glimpse?.cancel()
                    glimpse = null
                    launchPass(it)
                }
                if (running == null && glimpse == null && !hasShownWords) glimpse = dictation.firstWords()?.let(::look)
                val covered = running?.pass?.heard ?: dictation.heard
                if (dictation.unheardSpeech(covered) != null) decoder.warmUp()
            }

            glimpse?.cancel()
            // Nothing more is coming. Cancel an in-flight pass if restarting with all remaining audio is faster.
            running?.let {
                val unwanted = when (it.pass.purpose) {
                    is Purpose.NewSpeech -> isSlowerThanRestart(it)
                    Purpose.Opening -> false
                    Purpose.SecondOpinion, is Purpose.Review -> true
                }
                if (unwanted) {
                    it.deferred.cancel()
                    running = null
                }
            }

            while (true) {
                val active = running?.also { running = null }
                    ?: dictation.lastPass()?.let(::launchPass)
                    ?: break
                val tokens = active.deferred.await()
                dictation.accept(active.pass, tokens)
                onText(dictation.text(), false)
            }

            val finalText = dictation.text()
            if (finalText.isEmpty()) throw NoSpeechException()
            finalText
        } finally {
            running?.deferred?.cancel()
        }
    }

    internal class Dictation {
        private var samples = ShortArray(SAMPLE_RATE * 4)
        private var sampleCount = 0
        private var levels = FloatArray(256)
        private var levelCount = 0
        private var threshold: Float? = null
        private val tokens = mutableListOf<Token>()
        var heard: Int = 0
            private set
        private var extra: Pass? = null
        private var retries: Int = 0
        private var heardAllAgain = false

        /** Passes heard nothing in a new phrase, so the next one covers only that, without the overlap. */
        private var withoutOverlap = false

        fun copySamples(start: Int, endExclusive: Int): ShortArray {
            val s = start.coerceIn(0, sampleCount)
            val e = endExclusive.coerceIn(s, sampleCount)
            return samples.copyOfRange(s, e)
        }

        fun push(chunk: ShortArray) {
            if (chunk.isEmpty()) return
            val needed = sampleCount + chunk.size
            if (needed > samples.size) {
                samples = samples.copyOf(max(samples.size * 2, needed))
            }
            chunk.copyInto(samples, sampleCount)
            sampleCount = needed

            while ((levelCount + 1) * SLICE <= sampleCount) {
                val sliceStart = levelCount * SLICE
                appendLevel(sliceLevel(samples, sliceStart, SLICE))
            }

            threshold = currentThreshold() ?: threshold
            if (extra?.purpose == Purpose.SecondOpinion && unheardSpeech(heard) != null) {
                extra = null
            }
        }

        private fun appendLevel(value: Float) {
            if (levelCount == levels.size) {
                levels = levels.copyOf(levels.size * 2)
            }
            levels[levelCount++] = value
        }

        private fun currentThreshold(): Float? {
            if (levelCount == 0) return null
            val start = max(0, levelCount - LEVEL_HISTORY_SLICES)
            val recent = levels.copyOfRange(start, levelCount)
            recent.sort()
            val background = recent[recent.size / 10]
            val speech = recent[recent.size * 98 / 100]
            return if (speech - background >= MIN_CONTRAST_DB) {
                max(background + 5.0f, speech - 50.0f)
            } else {
                null
            }
        }

        private fun speechFrom(sample: Int, thresh: Float, loudNeeded: Int = 4): Pair<Int, Int>? {
            val window = 8
            val firstSlice = if (sample <= 0) 0 else (sample + SLICE - 1) / SLICE
            if (firstSlice >= levelCount) return null
            var foundFirst = -1
            var foundLast = -1
            var loud = 0
            val count = levelCount - firstSlice
            for (index in 0 until count) {
                val lvl = levels[firstSlice + index]
                if (lvl > thresh) loud++
                if (index >= window && levels[firstSlice + index - window] > thresh) loud--
                if (loud >= loudNeeded && lvl > thresh) {
                    if (foundFirst < 0) {
                        val winStart = max(0, index + 1 - window)
                        var s = index
                        for (i in winStart..index) {
                            if (levels[firstSlice + i] > thresh) {
                                s = i
                                break
                            }
                        }
                        foundFirst = firstSlice + s
                    }
                    foundLast = firstSlice + index
                }
            }
            return if (foundFirst >= 0) foundFirst to foundLast else null
        }

        fun speechAfter(sample: Int): Boolean {
            val t = threshold
            return if (t != null) speechFrom(sample, t) != null else sampleCount > sample
        }

        /** What a pass should cover next: the first and last slice of the speech that no pass has heard. */
        private fun unheardPart(): Pair<Int, Int>? {
            if (threshold != null) return unheardSpeech(heard)
            val first = heard / SLICE
            return if (levelCount - first >= NOISY_SLICES) first to levelCount - 1 else null
        }

        fun unheardSpeech(sample: Int): Pair<Int, Int>? {
            val t = threshold ?: return null
            return speechFrom(sample, t)
        }

        fun nextPass(): Pass? {
            val review = extra?.takeIf { it.purpose is Purpose.Review }
            return if (review != null) newSpeechPass() ?: review else extra ?: newSpeechPass()
        }

        fun hasNewSpeechPass() = newSpeechPass() != null

        /** All there is of the first words, once that can be more than a noise. */
        fun firstWords(): ShortArray? {
            val (first, _) = unheardSpeech(heard) ?: return null
            if (heard > 0 || levelCount - first < GLIMPSE_SLICES) return null
            return copySamples(max(0, first - MARGIN_SLICES) * SLICE, sampleCount)
        }

        /**
         * It has just gone quiet after a few words that no finished pass covers. With more words waiting,
         * a running pass must finish: someone who speaks with many short gaps would get no text at all.
         */
        fun mayBeDone(): Boolean {
            val (first, last) = unheardSpeech(heard) ?: return false
            return levelCount - 1 - last >= EARLY_SLICES && levelCount - first < 2 * MAX_WAIT_SLICES
        }

        private fun newSpeechPass(): Pass? {
            val (first, last) = unheardPart() ?: return null
            val paused = (levelCount - 1 - last) >= EARLY_SLICES
            val overdue = (levelCount - first) >= if (heard == 0) FIRST_WAIT_SLICES else MAX_WAIT_SLICES
            return when {
                paused -> buildPass(first, last, early = true, QUICK)
                overdue -> buildPass(first, last, early = false, THOROUGH)
                else -> null
            }
        }

        /** The end of speech that [pass] was started for turned out to be a gap within it. */
        fun wentOnAfter(pass: Pass): Boolean {
            if (!pass.early) return false
            val (first, _) = unheardSpeech(pass.heard) ?: return false
            return first - pass.heard / SLICE < PAUSE_SLICES
        }

        /** The text has all speech so far, and no more has come in while the last of it was transcribed. */
        fun hasPaused() = tokens.isNotEmpty() && threshold != null && unheardSpeech(heard) == null

        /** Everything recorded until [sample] is here, and it ends in silence. */
        fun hasSettledAfter(sample: Int): Boolean {
            val t = threshold ?: return false
            return sampleCount >= sample && levelCount >= SETTLED_SLICES &&
                (levelCount - SETTLED_SLICES until levelCount).all { levels[it] <= t }
        }

        fun lastPass(): Pass? {
            extra?.takeIf { it.purpose == Purpose.Opening }?.let { return it }
            if (tokens.isEmpty() && heard > 0 && !heardAllAgain && levelCount <= MAX_PASS_SLICES) {
                // There was sound, but the engine found no words in it. Another cut often brings them back,
                // and otherwise the whole recording would be lost.
                heardAllAgain = true
                return Pass(0, sampleCount, sampleCount, Purpose.NewSpeech(null))
            }
            // Nothing can be added later, so this also takes a word that is too short to act on before.
            val speech = threshold?.let { speechFrom(heard, it, loudNeeded = 3) }
            if (heard > 0 && speech == null && threshold != null) return null
            if (speech != null) return buildPass(speech.first, speech.second, early = false, QUICK)
            return when {
                sampleCount <= heard -> null
                levelCount - heard / SLICE > MAX_PASS_SLICES -> buildPass(heard / SLICE, levelCount - 1, early = false, QUICK)
                heard == 0 -> Pass(0, sampleCount, sampleCount, Purpose.NewSpeech(null))
                else -> Pass(overlapStart(heard, QUICK), sampleCount, sampleCount, Purpose.NewSpeech(null))
            }
        }

        private fun buildPass(first: Int, lastSlice: Int, early: Boolean, reach: Reach): Pass {
            val isLong = lastSlice - first > MAX_PASS_SLICES
            // Cut where it is quiet, so that no word is cut in half.
            val last = if (isLong) quietestSlice(first + MAX_PASS_SLICES * 3 / 4, first + MAX_PASS_SLICES) else lastSlice
            val end = min((last + 1 + MARGIN_SLICES) * SLICE, sampleCount)
            val fresh = max(0, first - MARGIN_SLICES) * SLICE
            val lone = heard == 0 && (last - first) < MAX_LONE_SLICES
            val tight = if (lone) {
                val tightStart = max(0, first - TIGHT_MARGIN_SLICES) * SLICE
                val tightEnd = min((last + 1 + TIGHT_MARGIN_SLICES) * SLICE, sampleCount)
                tightStart until tightEnd
            } else {
                null
            }
            val start = overlapStart(fresh, reach)
            return Pass(
                start = start,
                endExclusive = end,
                heard = (last + 1) * SLICE,
                purpose = Purpose.NewSpeech(tight),
                early = early,
                reviewFrom = if (early) overlapStart(fresh, THOROUGH) else start,
            )
        }

        /** The new speech is a phrase of its own, so it can be cut out without cutting a word in half. */
        private fun startsAfterPause(): Boolean {
            val t = threshold ?: return false
            val (first, _) = speechFrom(heard, t, loudNeeded = 3) ?: return false
            return tokens.isNotEmpty() && first >= PAUSE_SLICES && (first - PAUSE_SLICES until first).all { levels[it] <= t }
        }

        private fun overlapStart(fresh: Int, reach: Reach): Int {
            val latest = tokens.lastOrNull()
            if (latest == null) {
                val since = if (heard == 0) 0 else MAX_REPEAT_CS
                return max(0, fresh - toSample(since))
            }
            if (withoutOverlap) return fresh
            val t = threshold
            val silent = !(t != null && speechFrom(toSample(latest.endCs + 50), t)?.let { (first, _) ->
                max(0, first - MARGIN_SLICES) * SLICE < fresh
            } == true)
            val since = if (silent) LONG_SILENCE_CS else MAX_REPEAT_CS
            if (fresh >= toSample(latest.endCs + since) && retries == 0) {
                return fresh
            }
            val start = beginning()
            val overlap = reach.overlapCs[retries]
            if (latest.endCs < overlap) return start
            val target = latest.endCs - overlap
            val earliest = max(0, target - reach.gapSearchCs)

            var bestGapStart = -1
            var bestGapEnd = -1
            var bestGapLen = -1
            for (index in 1 until tokens.size) {
                if (!tokens[index].isWordStart) continue
                val gapStart = tokens[index - 1].endCs
                val gapEnd = tokens[index].startCs
                if (gapEnd < earliest) {
                    // One long word can fill the whole search range. The pass then starts right before it:
                    // starting over from the beginning takes most of a minute in a long dictation.
                    bestGapStart = gapStart
                    bestGapEnd = gapEnd
                    continue
                }
                if (gapStart <= target && gapEnd >= earliest) {
                    val clippedStart = max(gapStart, earliest)
                    val len = gapEnd - clippedStart
                    if (len >= bestGapLen) {
                        bestGapLen = len
                        bestGapStart = clippedStart
                        bestGapEnd = gapEnd
                    }
                }
            }
            return if (bestGapEnd >= 0) {
                max(quietest(bestGapStart, bestGapEnd), start)
            } else {
                start
            }
        }

        private fun skippedOpening(fromSample: Int): Pass? {
            val ws = words(tokens)
            if (ws.size < 2) return null
            val firstSample = toSample(ws[0].startCs)
            val from = max(fromSample, beginning())
            val beforeStart = from / SLICE
            val firstSlice = firstSample / SLICE
            val heardSlice = heard / SLICE
            if (beforeStart >= firstSlice || firstSlice > levelCount || heardSlice > levelCount || firstSlice >= heardSlice) {
                return null
            }
            var sum = 0.0
            for (i in firstSlice until heardSlice) sum += levels[i]
            val loudness = (sum / (heardSlice - firstSlice)).toFloat()
            var loudCount = 0
            for (i in beforeStart until firstSlice) {
                if (levels[i] > loudness - OPENING_DB) loudCount++
            }
            return if (loudCount >= OPENING_SLICES) {
                Pass(from, firstSample, heard, Purpose.Opening)
            } else {
                null
            }
        }

        private fun beginning(): Int {
            val first = tokens.firstOrNull() ?: return 0
            return toSample(max(0, first.startCs - LONG_SILENCE_CS)) / SLICE * SLICE
        }

        private fun quietest(gapStartCs: Int, gapEndCs: Int): Int {
            if (levelCount == 0) return 0
            val from = (toSample(gapStartCs) / SLICE).coerceIn(0, levelCount - 1)
            val to = (toSample(gapEndCs) / SLICE).coerceIn(from, levelCount - 1)
            return quietestSlice(from, to) * SLICE
        }

        private fun quietestSlice(from: Int, to: Int): Int {
            var minIndex = from
            var minLevel = levels[from]
            for (i in (from + 1)..to) {
                if (levels[i] < minLevel) {
                    minLevel = levels[i]
                    minIndex = i
                }
            }
            return minIndex
        }

        fun accept(pass: Pass, rawTokens: List<Token>) {
            val offset = pass.start * 100 / SAMPLE_RATE
            val shifted = rawTokens.map { it.copy(startCs = it.startCs + offset, endCs = it.endCs + offset) }
            val previousExtra = extra
            extra = null
            if (pass.purpose is Purpose.NewSpeech) {
                val triedAlone = withoutOverlap
                val farthest = pass.start <= beginning() || retries >= MAX_RETRIES
                withoutOverlap = shifted.isEmpty() && !triedAlone && farthest && startsAfterPause()
                if (withoutOverlap) return
                if (shifted.isEmpty() && triedAlone) { // It was only a noise.
                    heard = pass.heard
                    retries = 0
                    return
                }
            }

            val tight = when (val p = pass.purpose) {
                is Purpose.NewSpeech -> p.tight
                Purpose.Opening -> {
                    val end = wordsBefore(shifted, tokens)
                    tokens.addAll(0, shifted.subList(0, end))
                    return
                }
                Purpose.SecondOpinion -> {
                    if (previousExtra != null && certainty(shifted) > certainty(tokens)) {
                        tokens.clear()
                        tokens.addAll(shifted)
                    }
                    return
                }
                is Purpose.Review -> {
                    if (previousExtra == null) return
                    val quick = tokens.toList()
                    tokens.clear()
                    tokens.addAll(p.before)
                    // The words are on screen already, so a second look may correct them but not lose any.
                    if (!join(shifted, offset, pass) || !hasEveryWordOf(quick, tokens)) {
                        tokens.clear()
                        tokens.addAll(quick)
                    }
                    return
                }
            }

            val firstWords = tokens.isEmpty()
            val before = tokens.toList()
            if (!join(shifted, offset, pass)) {
                retries++
                return
            }
            retries = 0
            heard = pass.heard
            if (firstWords && tokens.isNotEmpty()) {
                val doubtful = tight?.takeIf { certainty(tokens) < SURE && unheardSpeech(heard) == null }
                extra = skippedOpening(pass.start)
                    ?: doubtful?.let { Pass(it.first, it.last + 1, heard, Purpose.SecondOpinion) }
            }
            if (pass.reviewFrom < pass.start) {
                extra = Pass(pass.reviewFrom, pass.endExclusive, heard, Purpose.Review(before))
            }
        }

        private fun join(later: List<Token>, offset: Int, pass: Pass): Boolean {
            val (keep, skip) = splice(later, offset, whole = pass.start <= beginning()) ?: return false
            tokens.subList(keep, tokens.size).clear()
            tokens.addAll(later.subList(skip, later.size))
            return true
        }

        private fun splice(later: List<Token>, offset: Int, whole: Boolean): Pair<Int, Int>? {
            val all = tokens.size
            val lastTry = retries >= MAX_RETRIES
            val latest = tokens.lastOrNull()?.endCs ?: return 0 to 0
            if (later.isEmpty()) {
                val enough = whole || lastTry || latest + MAX_REPEAT_CS <= offset
                return if (enough) all to 0 else null
            }
            if (latest <= offset) return all to 0

            val (keep, skip) = if (whole) {
                val heardBefore = wordsBefore(tokens, later)
                val phrase = words(tokens.subList(0, heardBefore)).size >= 3
                (if (phrase) heardBefore else 0) to 0
            } else {
                var start = 0
                while (start < tokens.size && tokens[start].endCs <= offset) start++
                val clean = lastTry || silentBefore(start)
                joint(tokens, later) ?: if (clean) start to 0 else return null
            }

            return if (!skipsWords(tokens.subList(keep, tokens.size), later.subList(skip, later.size))) {
                keep to skip
            } else {
                val keepEnd = words(tokens).lastOrNull()?.end ?: all
                val nextIdx = later.indexOfFirst { it.isWordStart && it.startCs >= latest }
                    .let { if (it < 0) later.size else it }
                keepEnd to nextIdx
            }
        }

        private fun silentBefore(tokenIndex: Int): Boolean {
            if (tokenIndex <= 0 || tokenIndex >= tokens.size) return false
            return tokens[tokenIndex].startCs >= tokens[tokenIndex - 1].endCs + LONG_SILENCE_CS
        }

        fun text(): String = buildString {
            for (token in tokens) append(token.text)
        }.trim()
    }

    /**
     * At the end of a pass, the engine now and then loses its way and writes a sentence that nobody said, such
     * as "and the other thing". All of its words are at the same moment, which is how it can be told apart.
     */
    private fun List<Token>.withoutInvented(): List<Token> {
        val moment = filter { it.isWordStart && it.text.any(Char::isLetterOrDigit) }.groupingBy(Token::startCs).eachCount()
            .filterValues { it >= WORDS_AT_ONCE }.keys.minOrNull() ?: return this
        return takeWhile { it.startCs < moment }.dropLastWhile { it.text.trim() == "," }
    }

    private data class Word(
        val letters: String,
        val startCs: Int,
        val start: Int,
        val end: Int,
    )

    private fun certainty(tokens: List<Token>): Float {
        var product = 1.0
        var count = 0
        for (token in tokens) {
            if (token.text.any(Char::isLetterOrDigit)) {
                product *= token.probability.toDouble().coerceAtLeast(0.0)
                count++
            }
        }
        return if (count == 0) 0.0f else product.pow(1.0 / count).toFloat()
    }

    private fun words(tokens: List<Token>): List<Word> {
        val out = mutableListOf<Word>()
        var currentLetters: StringBuilder? = null
        var currentStartCs = 0
        var currentStart = 0
        var currentEnd = 0

        fun flush() {
            val sb = currentLetters ?: return
            if (sb.isNotEmpty()) {
                out.add(Word(sb.toString(), currentStartCs, currentStart, currentEnd))
            }
            currentLetters = null
        }

        for (index in tokens.indices) {
            val token = tokens[index]
            if (token.isWordStart || currentLetters == null) {
                flush()
                currentLetters = StringBuilder()
                currentStartCs = token.startCs
                currentStart = index
                currentEnd = index
            }
            val letters = buildString {
                for (ch in token.text) {
                    if (ch.isLetterOrDigit()) append(ch.lowercaseChar())
                }
            }
            if (letters.isNotEmpty()) {
                currentLetters!!.append(letters)
                currentEnd = index + 1
            }
        }
        flush()
        return out
    }

    internal fun wordsBefore(tokens: List<Token>, later: List<Token>): Int {
        val sameWordCs = 50
        val anyWordCs = 36
        val earlier = words(tokens)
        val next = words(later).firstOrNull() ?: return tokens.size
        val initial = later.firstNotNullOfOrNull { tok -> tok.text.firstOrNull(Char::isLetterOrDigit) }
            ?: return tokens.size

        val same = earlier
            .filter { it.letters == next.letters && abs(it.startCs - next.startCs) <= sameWordCs }
            .minByOrNull { abs(it.startCs - next.startCs) }

        val limit = if (same != null) 1 else anyWordCs
        val reached = earlier.firstOrNull { max(0, next.startCs - it.startCs) < limit }
        val keep = listOfNotNull(same?.start, reached?.start).minOrNull() ?: tokens.size

        val last = earlier.lastOrNull { it.end <= keep }
        if (last != null && initial.isLowerCase()) {
            val trailingPunct = tokens.subList(last.end, keep)
            if (trailingPunct.all { tok -> tok.text.all { it in ".!?…" } }) {
                return last.end
            }
        }
        return keep
    }

    internal fun joint(earlierTokens: List<Token>, laterTokens: List<Token>): Pair<Int, Int>? {
        val latestEnd = earlierTokens.lastOrNull()?.endCs ?: return null
        val target = max(0, latestEnd - EDGE_CS)
        val earlier = words(earlierTokens)
        val later = words(laterTokens)
        if (earlier.size < 2 || later.size < 2) return null

        fun same(a: Word, b: Word) = a.letters == b.letters && abs(a.startCs - b.startCs) <= TIME_TOLERANCE_CS

        class Match(val i: Int, val j: Int, val drift: Int)
        val matches = (0 until earlier.size - 1).flatMap { i ->
            (0 until later.size - 1).filter { j -> same(earlier[i], later[j]) && same(earlier[i + 1], later[j + 1]) }.map { j ->
                Match(i, j, abs(earlier[i].startCs - later[j].startCs) + abs(earlier[i + 1].startCs - later[j + 1].startCs))
            }
        }
        // Words said several times in a row match in several ways, and only the closest in time is right.
        val best = matches
            .filter { m -> matches.none { (it.i == m.i || it.j == m.j) && it.drift < m.drift } }
            .minWithOrNull(compareBy({ abs(earlier[it.i + 1].startCs - target) }, { it.drift }))
        if (best != null) return earlier[best.i + 1].end to later[best.j + 1].end

        // One long word heard at the same time is nearly as good, and much faster than listening again.
        // A word that was said twice could match either time, and joining at the wrong one would drop it.
        fun List<Word>.only(word: Word) = count { it.letters == word.letters && abs(it.startCs - word.startCs) <= REPEAT_CS } == 1
        return earlier.flatMap { a -> later.filter { b -> longWordMatches(a, b) }.map { b -> a to b } }
            .filter { (a, b) -> earlier.only(a) && later.only(b) }
            .minByOrNull { (a, _) -> abs(a.startCs - target) }
            ?.let { (a, b) -> a.end to b.end }
    }

    private fun longWordMatches(a: Word, b: Word) =
        a.letters.length >= LONG_WORD && a.letters == b.letters && abs(a.startCs - b.startCs) <= TIME_TOLERANCE_CS / 2

    /**
     * Whether [actual] still has everything in [expected]. Between words that both have, others may differ
     * as long as there are no fewer of them, or the same letters are only split differently.
     */
    internal fun hasEveryWordOf(expected: List<Token>, actual: List<Token>): Boolean {
        var old = words(expected).map(Word::letters)
        var new = words(actual).map(Word::letters)
        val same = old.zip(new).takeWhile { (a, b) -> a == b }.size
        old = old.drop(same)
        new = new.drop(same)

        // The longest common subsequence of what is left, which is only the last few words.
        val common = Array(old.size + 1) { IntArray(new.size + 1) }
        for (i in old.indices.reversed()) for (j in new.indices.reversed()) {
            common[i][j] = if (old[i] == new[j]) common[i + 1][j + 1] + 1 else max(common[i + 1][j], common[i][j + 1])
        }
        var i = 0
        var j = 0
        while (true) {
            val fromOld = i
            val fromNew = j
            while (i < old.size && j < new.size && old[i] != new[j]) {
                if (common[i + 1][j] >= common[i][j + 1]) i++ else j++
            }
            val end = i == old.size || j == new.size
            val lost = old.subList(fromOld, if (end) old.size else i)
            val gained = new.subList(fromNew, if (end) new.size else j)
            if (gained.size < lost.size && gained.joinToString("") != lost.joinToString("")) return false
            if (end) return true
            i++
            j++
        }
    }

    private fun skipsWords(earlierTokens: List<Token>, laterTokens: List<Token>): Boolean {
        val several = 4
        val later = words(laterTokens)
        var missing = 0
        for (word in words(earlierTokens)) {
            val hasNear = later.any { abs(it.startCs - word.startCs) <= NEARBY_CS }
            missing = if (hasNear) 0 else missing + 1
            if (missing >= several) return true
        }
        return false
    }

    private fun toSample(cs: Int): Int = cs * SAMPLE_RATE / 100

    private fun sliceLevel(samples: ShortArray, offset: Int, count: Int): Float {
        var energy = 0.0
        for (i in offset until offset + count) {
            val s = samples[i].toDouble()
            energy += s * s
        }
        val mean = energy / count / (32_768.0 * 32_768.0)
        return (10.0 * log10(max(mean, 1e-10))).toFloat()
    }
}
