package com.kylian.dictation.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTranscriberTest {
    private fun ms(millis: Int) = millis * LiveTranscriber.SAMPLE_RATE / 1_000

    private fun tone(millis: Int, amplitude: Short): ShortArray = ShortArray(ms(millis)) { amplitude }

    private fun silence(millis: Int): ShortArray = ShortArray(ms(millis)) { 10 }

    private fun concat(vararg parts: ShortArray): ShortArray {
        val total = parts.sumOf { it.size }
        val out = ShortArray(total)
        var pos = 0
        for (p in parts) {
            p.copyInto(out, pos)
            pos += p.size
        }
        return out
    }

    /** Deterministic fake engine: each loud burst decodes to "word<amplitude>". */
    private class ToneDecoder : SpeechDecoder {
        val passLengths = mutableListOf<Int>()
        var warmUps = 0

        override fun warmUp() {
            warmUps++
        }

        override suspend fun decode(samples: ShortArray): List<Token> {
            passLengths += samples.size
            val words = mutableListOf<Triple<Int, Int, Short>>()
            for (i in samples.indices) {
                val s = samples[i]
                if (kotlin.math.abs(s.toInt()) >= 1_000) {
                    val prev = words.lastOrNull()
                    if (prev != null && i - prev.second < ms(60)) {
                        words[words.lastIndex] = Triple(prev.first, i, maxOf(prev.third, s))
                    } else {
                        words += Triple(i, i, s)
                    }
                }
            }
            val tokens = mutableListOf<Token>()
            for ((idx, w) in words.withIndex()) {
                val startCs = w.first * 100 / LiveTranscriber.SAMPLE_RATE
                val endCs = w.second * 100 / LiveTranscriber.SAMPLE_RATE
                tokens += Token(" w${w.third}", startCs, endCs, 0.95f)
                val next = words.getOrNull(idx + 1)
                if (next == null || next.first - w.second >= ms(1500)) {
                    tokens += Token(".", endCs, endCs, 0.99f)
                }
            }
            return tokens
        }

        private fun ms(millis: Int) = millis * LiveTranscriber.SAMPLE_RATE / 1_000
    }

    @Test
    fun streamsMultiSentenceSpeechAndJoinsPassesCleanly() = runBlocking {
        val decoder = ToneDecoder()
        val audio = concat(
            silence(400),
            tone(220, 2_000), silence(100), tone(220, 3_000), silence(100), tone(220, 4_000),
            silence(300), // triggers pause pass
            tone(220, 5_000), silence(100), tone(220, 6_000),
            silence(200),
        )
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val job = async { LiveTranscriber.transcribe(decoder, channel) }
        val step = ms(40)
        var pos = 0
        while (pos < audio.size) {
            val end = minOf(pos + step, audio.size)
            channel.send(audio.copyOfRange(pos, end))
            delay(1)
            pos = end
        }
        channel.close()
        val text = job.await()
        assertEquals("w2000 w3000 w4000 w5000 w6000.", text)
        assertTrue("Expected streaming passes during speech", decoder.passLengths.size >= 2)
        assertTrue(decoder.warmUps >= 1)
    }

    @Test
    fun cancelsSlowSpeculativePassImmediatelyWhenAudioEnds() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = AtomicInteger(0)
        val calls = AtomicInteger(0)

        val decoder = object : SpeechDecoder {
            override fun warmUp() {}
            override suspend fun decode(samples: ShortArray): List<Token> {
                val n = calls.incrementAndGet()
                if (n == 1) {
                    started.complete(Unit)
                    try {
                        delay(10_000)
                    } catch (e: CancellationException) {
                        cancelled.incrementAndGet()
                        throw e
                    }
                }
                return listOf(Token(" Final", 10, 50, 0.99f), Token(" answer.", 55, 95, 0.99f))
            }
        }

        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        var fakeTime = 1_000_000_000L
        val job = async { LiveTranscriber.transcribe(decoder, channel) { fakeTime } }

        // First phrase + pause triggers speculative pass 1.
        channel.send(concat(silence(400), tone(300, 3_000), silence(300)))
        started.await()

        // More speech arrives while pass 1 is still stuck, then user taps Done immediately.
        channel.send(concat(tone(400, 4_000), silence(100)))
        fakeTime += 10_000_000L // only 10 ms elapsed, so cancelling pass 1 beats waiting for it
        channel.close()

        assertEquals("Final answer.", job.await())
        assertEquals(1, cancelled.get())
    }

    /** Transcribes on the test's own clock, so the result does not depend on how busy the computer is. */
    private fun TestScope.transcribing(
        decoder: SpeechDecoder,
        channel: Channel<ShortArray>,
        userDone: CompletableDeferred<Int> = CompletableDeferred(),
        onText: (String) -> Unit = {},
        onPause: (String) -> Unit = {},
    ) = async {
        LiveTranscriber.transcribe(
            decoder,
            channel,
            userDone,
            onText = { text, paused ->
                onText(text)
                if (paused) onPause(text)
            },
        ) { testScheduler.currentTime * 1_000_000 }
    }

    /** Every pass takes 300 ms, and what it hears are the bursts of sound in it. */
    private class SlowToneDecoder(private val tones: ToneDecoder = ToneDecoder()) : SpeechDecoder by tones {
        val passes get() = tones.passLengths.size
        var dropped = 0

        override suspend fun decode(samples: ShortArray): List<Token> {
            val tokens = tones.decode(samples)
            try {
                delay(300)
            } catch (cancelled: CancellationException) {
                dropped++
                throw cancelled
            }
            return tokens
        }
    }

    private fun TestScope.speak(channel: Channel<ShortArray>, audio: ShortArray) = launch {
        audio.asList().chunked(ms(40)).forEach {
            delay(40)
            channel.send(it.toShortArray())
        }
    }

    @Test
    fun dropsAPassStartedInAShortGapWhenTheUserGoesOn() = runTest {
        val decoder = SlowToneDecoder()
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val job = transcribing(decoder, channel)
        speak(channel, concat(silence(400), tone(300, 1_000), silence(600))).join()
        val (passes, dropped) = decoder.passes to decoder.dropped
        speak(channel, concat(tone(300, 2_000), silence(120), tone(300, 3_000), silence(400))).join()
        channel.close()
        assertEquals("w1000 w2000 w3000.", job.await())
        assertEquals(1, decoder.dropped - dropped)
        assertEquals(2, decoder.passes - passes)
    }

    @Test
    fun showsTheFirstWordsSoon() = runTest {
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val shown = mutableListOf<Long>()
        val job = transcribing(SlowToneDecoder(), channel, onText = { shown += testScheduler.currentTime })
        speak(channel, concat(silence(400), tone(3_000, 2_000), silence(400))).join()
        channel.close()
        job.await()
        // A fifth of a second of speech, and the 300 ms that a pass takes.
        assertTrue("$shown", shown[0] in 900..1_000)
        // The first pass that counts starts after half a second of speech. The next ones wait for more.
        assertTrue("$shown", shown[1] in 1_200..1_300)
        assertTrue("$shown", shown[2] - shown[1] >= 700)
    }

    /** The decoder mishears whatever is shorter than half a second. */
    @Test
    fun theFirstGlimpseIsOnlyForShow() = runTest {
        val slow = SlowToneDecoder()
        val decoder = object : SpeechDecoder by slow {
            override suspend fun decode(samples: ShortArray) =
                slow.decode(samples).map { if (samples.size < ms(500)) it.copy(text = it.text.replace("w2000", "oops")) else it }
        }
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val shown = mutableListOf<String>()
        val job = transcribing(decoder, channel, onText = shown::add)
        speak(channel, concat(silence(400), tone(3_000, 2_000), silence(400))).join()
        channel.close()
        assertEquals("oops.", shown.first())
        assertEquals("w2000.", job.await())
        assertEquals(setOf("w2000."), shown.drop(1).toSet())
    }

    @Test
    fun returnsAtOnceWhenDoneIsTappedAfterThePassHasFinished() = runTest {
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val userDone = CompletableDeferred<Int>()
        val shown = mutableListOf<String>()
        val job = transcribing(SlowToneDecoder(), channel, userDone, shown::add)
        speak(channel, concat(silence(400), tone(300, 2_000), silence(600))).join()
        assertEquals(listOf("w2000."), shown)
        // The channel stays open: nothing waits for the rest of the recording.
        val tapped = testScheduler.currentTime
        userDone.complete(0)
        assertEquals("w2000.", job.await())
        assertEquals(tapped, testScheduler.currentTime)
    }

    /** Hears "poll" when a pass has little context, like the real engine now and then does. */
    private fun shortSighted(calls: MutableList<Int>) = object : SpeechDecoder {
        val slow = SlowToneDecoder()
        override fun warmUp() {}
        override suspend fun decode(samples: ShortArray): List<Token> {
            calls += samples.size * 1_000 / LiveTranscriber.SAMPLE_RATE
            val tokens = slow.decode(samples)
            return if (calls.last() < 2_300) tokens.map { it.copy(text = it.text.replace("w9000", "poll")) } else tokens
        }
    }

    /** A word, eight more with short gaps, then one the engine mishears without enough context. */
    private fun sentence() = concat(
        silence(400),
        tone(300, 10_000),
        silence(400),
        *(1..8).flatMap { listOf(tone(300, (it * 1_000).toShort()), silence(120)) }.toTypedArray(),
        tone(300, 9_000),
    )

    @Test
    fun saysThatTheUserPausedOnlyWhenTheTextHasEverything() = runTest {
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val shown = mutableListOf<String>()
        val pauses = mutableListOf<String>()
        val job = transcribing(SlowToneDecoder(), channel, onText = shown::add, onPause = pauses::add)
        val talking = (1..8).flatMap { listOf(tone(300, (it * 1_000).toShort()), silence(60)) }.toTypedArray()
        speak(channel, concat(silence(400), *talking, silence(1_000))).join()
        assertTrue("There was text while the user was talking: $shown", shown.size > pauses.size)
        assertEquals(setOf("w1000 w2000 w3000 w4000 w5000 w6000 w7000 w8000."), pauses.toSet())
        channel.close()
        job.await()
    }

    @Test
    fun checksTheLastWordsAgainWithMoreContextWhileTheUserPauses() = runTest {
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val userDone = CompletableDeferred<Int>()
        val calls = mutableListOf<Int>()
        val shown = mutableListOf<String>()
        val job = transcribing(shortSighted(calls), channel, userDone, shown::add)
        speak(channel, concat(sentence(), silence(1_500))).join()
        userDone.complete(0)
        assertEquals("w10000 w1000 w2000 w3000 w4000 w5000 w6000 w7000 w8000 w9000.", job.await())
        assertTrue("The quick pass comes first: $shown", shown.any { it.endsWith("w8000 poll.") })
    }

    @Test
    fun neverMakesTheUserWaitForTheSecondCheck() = runTest {
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val userDone = CompletableDeferred<Int>()
        val shown = mutableListOf<String>()
        val job = transcribing(shortSighted(mutableListOf()), channel, userDone, shown::add)
        val speaker = speak(channel, concat(sentence(), silence(1_500)))
        withTimeout(10_000) { while (shown.none { it.endsWith("w8000 poll.") }) delay(10) }
        val tapped = testScheduler.currentTime
        userDone.complete(0)
        assertEquals("w10000 w1000 w2000 w3000 w4000 w5000 w6000 w7000 w8000 poll.", job.await())
        assertEquals(tapped, testScheduler.currentTime)
        speaker.cancel()
    }

    @Test
    fun readsEverythingRecordedBeforeDoneEvenIfItIsBehind() = runTest {
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val userDone = CompletableDeferred<Int>()
        val job = transcribing(SlowToneDecoder(), channel, userDone)
        speak(channel, concat(silence(400), tone(300, 2_000), silence(600))).join()
        // The user went on to say more and tapped Done, but none of that has arrived here yet.
        val rest = concat(tone(300, 3_000), silence(200))
        userDone.complete(ms(1_300) + rest.size)
        delay(500)
        assertTrue(job.isActive)
        speak(channel, rest).join()
        assertEquals("w2000 w3000.", job.await())
    }

    /** Hears nothing of the last word in the pass that checks the quick one. */
    @Test
    fun theSecondCheckNeverLosesWords() = runTest {
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val userDone = CompletableDeferred<Int>()
        val shown = mutableListOf<String>()
        val slow = SlowToneDecoder()
        var forgetful = 0
        val decoder = object : SpeechDecoder by slow {
            override suspend fun decode(samples: ShortArray): List<Token> {
                val again = shown.any { it.endsWith("w9000.") }
                val tokens = slow.decode(samples)
                if (again) forgetful++
                return if (again) tokens.filter { it.text != " w9000" } else tokens
            }
        }
        val job = transcribing(decoder, channel, userDone, shown::add)
        speak(channel, concat(sentence(), silence(1_500))).join()
        userDone.complete(0)
        assertEquals("w10000 w1000 w2000 w3000 w4000 w5000 w6000 w7000 w8000 w9000.", job.await())
        assertEquals("The check did run", 1, forgetful)
    }

    @Test
    fun aRepeatedWordIsNotMistakenForTheOverlap() {
        fun word(text: String, start: Int) = Token(" $text", start, start + 14, 0.95f)
        val earlier = listOf(word("turn", 60), word("right", 100), word("right", 116))
        assertEquals(null, LiveTranscriber.joint(earlier, listOf(word("right", 116), word("now", 150))))
        assertEquals(1 to 1, LiveTranscriber.joint(earlier, listOf(word("turn", 60), word("left", 100))))
        // The times of a word can drift, so the second "right" may look like the first.
        val apart = listOf(word("turn", 60), word("right", 100), word("right", 139))
        assertEquals(null, LiveTranscriber.joint(apart, listOf(word("right", 117), word("now", 150))))
    }

    @Test
    fun wordsSaidSeveralTimesInARowAllSurvive() {
        fun word(text: String, start: Int) = Token(" $text", start, start + 14, 0.95f)
        val earlier = listOf(100, 120, 140, 160).map { word("no", it) }
        val later = listOf(120, 140, 160).map { word("no", it) } + word("wait", 185)
        val (keep, skip) = LiveTranscriber.joint(earlier, later)!!
        assertEquals("no no no no wait", (earlier.take(keep) + later.drop(skip)).joinToString("") { it.text }.trim())
    }

    @Test
    fun aSecondPhraseIsNotLostWhenItsPassHearsNothing() = runTest {
        val slow = SlowToneDecoder()
        val decoder = object : SpeechDecoder by slow {
            override suspend fun decode(samples: ShortArray): List<Token> {
                val tokens = slow.decode(samples)
                // Like the engine now and then: no words at all from this cut of the audio.
                return if (tokens.size > 2) emptyList() else tokens
            }
        }
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val job = transcribing(decoder, channel)
        speak(channel, concat(silence(400), tone(300, 2_000), silence(700), tone(300, 3_000), silence(100))).join()
        channel.close()
        assertEquals("w2000. w3000.", job.await())
    }

    /** Whatever was said before, a pass only repeats a few seconds of it. The user may be waiting for it. */
    @Test
    fun aLongWordDoesNotStartTheWholeDictationOver() {
        for (longWordMs in listOf(300, 700, 1_500)) {
            val dictation = LiveTranscriber.Dictation()
            fun hear(vararg words: Pair<String, Int>) {
                words.forEach { (_, millis) -> dictation.push(tone(millis, 8_000)) }
                dictation.push(silence(200))
                val pass = dictation.nextPass() ?: throw AssertionError("nothing to transcribe")
                val from = pass.start * 100 / LiveTranscriber.SAMPLE_RATE
                var at = pass.heard * 100 / LiveTranscriber.SAMPLE_RATE - words.sumOf { it.second } / 10
                // Without silence in between, as in fluent speech.
                dictation.accept(pass, words.map { (text, ms) -> Token(" $text", at - from, at - from + ms / 10, 0.95f).also { at += ms / 10 } })
            }
            dictation.push(silence(400))
            repeat(60) { hear("word" to 300, "after" to 300, "word$it" to 400) }
            hear("tremendously" to longWordMs, "so" to 100, "far" to 500)
            dictation.push(tone(400, 8_000))
            dictation.push(silence(200))
            val pass = dictation.nextPass() ?: throw AssertionError("nothing to transcribe")
            val seconds = pass.sampleCount / LiveTranscriber.SAMPLE_RATE.toDouble()
            assertTrue("After a word of $longWordMs ms, a pass over $seconds s", seconds < 6)
        }
    }

    /** As when the phone was busy, or when an earlier pass took too long. */
    @Test
    fun worksOffABacklogInParts() {
        val dictation = LiveTranscriber.Dictation()
        dictation.push(silence(400))
        repeat(130) {
            dictation.push(tone(600, 8_000))
            dictation.push(silence(100))
        }
        val lengths = mutableListOf<Double>()
        var words = 0
        while (true) {
            val pass = dictation.lastPass() ?: break
            lengths += pass.sampleCount / LiveTranscriber.SAMPLE_RATE.toDouble()
            val from = pass.start * 100 / LiveTranscriber.SAMPLE_RATE
            val spoken = (0 until 130).map { 40 + it * 70 }
                .filter { it >= from && (it + 60) * 160 <= pass.endExclusive }
            words = maxOf(words, spoken.size)
            dictation.accept(pass, spoken.map { Token(" word${it / 70}", it - from, it - from + 60, 0.95f) })
        }
        assertTrue("$lengths", lengths.size in 5..7 && lengths.all { it < 24 })
        assertEquals(List(130) { "word$it" }, dictation.text().split(' '))
    }

    /** In a noisy place nothing stands out as speech. The words still come while the user is talking. */
    @Test
    fun transcribesInPartsWhenNothingStandsOut() {
        val dictation = LiveTranscriber.Dictation()
        dictation.push(tone(9_000, 3_000))
        assertEquals(null, dictation.nextPass())
        dictation.push(tone(2_000, 3_000))
        val pass = dictation.nextPass() ?: throw AssertionError("nothing to transcribe")
        dictation.accept(pass, listOf(Token(" first", 5, 40, 0.95f), Token(" second", 900, 940, 0.95f)))
        dictation.push(tone(4_000, 3_000))
        val last = dictation.lastPass() ?: throw AssertionError("the last words are missing")
        assertTrue("${last.sampleCount}", last.sampleCount < ms(9_000))
        assertEquals(ms(15_000), last.endExclusive)
    }

    @Test
    fun aNoiseWithoutWordsEndsTheSearch() = runTest {
        val slow = SlowToneDecoder()
        val decoder = object : SpeechDecoder by slow {
            override suspend fun decode(samples: ShortArray): List<Token> {
                val tokens = slow.decode(samples)
                return if (samples.any { it.toInt() == 3_000 }) emptyList() else tokens
            }
        }
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val job = transcribing(decoder, channel)
        speak(channel, concat(silence(400), tone(300, 2_000), silence(700), tone(300, 3_000), silence(100))).join()
        channel.close()
        assertEquals("w2000.", job.await())
        assertTrue("Gives up soon: ${slow.passes} passes", slow.passes <= 6)
    }

    @Test
    fun wordsThatAreAllSaidAtOnceWereNeverSaid() = runTest {
        val slow = SlowToneDecoder()
        val decoder = object : SpeechDecoder by slow {
            override suspend fun decode(samples: ShortArray): List<Token> {
                val tokens = slow.decode(samples)
                val end = samples.size * 100 / LiveTranscriber.SAMPLE_RATE
                val invented = listOf(",", " and", " the", " other", " thing", ".").map { Token(it, end, end, 0.1f) }
                return tokens.filter { it.text != "." } + invented
            }
        }
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val shown = mutableListOf<String>()
        val job = transcribing(decoder, channel, onText = shown::add)
        speak(channel, concat(silence(400), tone(300, 2_000), silence(100), tone(300, 3_000), silence(600))).join()
        channel.close()
        assertEquals("w2000 w3000", job.await())
        assertTrue("$shown", shown.none { "thing" in it })
    }

    @Test
    fun twoWordsAtTheSameMomentStay() = runTest {
        // "Me dijo que va a arreglar": the engine often gives "va" and "a" the same time.
        val slow = SlowToneDecoder()
        val decoder = object : SpeechDecoder by slow {
            override suspend fun decode(samples: ShortArray): List<Token> =
                slow.decode(samples).flatMap { if (it.isWordStart) listOf(it.copy(text = " va"), it.copy(text = " a")) else listOf(it) }
        }
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val job = transcribing(decoder, channel)
        speak(channel, concat(silence(400), tone(300, 2_000), silence(600))).join()
        channel.close()
        assertEquals("va a.", job.await())
    }

    @Test
    fun aVeryShortLastWordIsHeard() = runTest {
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val job = transcribing(SlowToneDecoder(), channel)
        speak(channel, concat(silence(400), tone(300, 2_000), silence(700), tone(60, 3_000), silence(120))).join()
        channel.close()
        assertEquals("w2000 w3000.", job.await())
    }

    @Test
    fun aCorrectionMayChangeWordsButNotDropThem() {
        fun words(text: String) = text.split(' ').mapIndexed { i, word -> Token(" $word", i * 20, i * 20 + 14, 0.95f) }
        fun keeps(old: String, new: String) = LiveTranscriber.hasEveryWordOf(words(old), words(new))
        assertTrue(keeps("look at the poll request", "look at the pull request"))
        assertTrue(keeps("see you to morrow", "see you tomorrow"))
        assertTrue(keeps("pan y leche", "huevos pan y leche"))
        assertTrue(keeps("same words", "same words"))
        assertFalse(keeps("please say yes", "well please say"))
        assertFalse(keeps("right right now", "right now"))
        assertFalse(keeps("see you tomorrow morning", "see you"))
        assertFalse(keeps("one two three four", "one four"))
    }

    @Test
    fun listensOnceMoreBeforeGivingUpOnARecordingWithSound() = runTest {
        val slow = SlowToneDecoder()
        val decoder = object : SpeechDecoder by slow {
            override suspend fun decode(samples: ShortArray): List<Token> {
                val tokens = slow.decode(samples)
                return if (slow.passes == 1) emptyList() else tokens
            }
        }
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val userDone = CompletableDeferred<Int>()
        val job = transcribing(decoder, channel, userDone)
        speak(channel, concat(silence(400), tone(300, 2_000), silence(900))).join()
        userDone.complete(0)
        assertEquals("w2000.", job.await())
        assertEquals(2, slow.passes)
    }

    @Test
    fun waitsForTheTailWhenDoneIsTappedInTheMiddleOfAWord() = runTest {
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val userDone = CompletableDeferred<Int>()
        val job = transcribing(SlowToneDecoder(), channel, userDone)
        speak(channel, concat(silence(400), tone(300, 2_000), silence(300), tone(100, 3_000))).join()
        userDone.complete(0)
        speak(channel, tone(80, 4_000)).join()
        channel.close()
        assertEquals("w2000 w4000.", job.await())
    }

    @Test
    fun dropsMidSentenceFullStopButPreservesComma() {
        val opening = listOf(
            Token(" Please", 10, 30, 0.95f),
            Token(" do", 32, 45, 0.95f),
            Token(" not", 48, 65, 0.95f),
            Token(".", 65, 65, 0.95f),
        )
        val rest = listOf(Token(" send", 120, 150, 0.95f), Token(" it.", 155, 175, 0.95f))
        assertEquals(3, LiveTranscriber.wordsBefore(opening, rest))

        val withComma = listOf(
            Token(" Well", 10, 30, 0.95f),
            Token(",", 30, 30, 0.95f),
        )
        assertEquals(2, LiveTranscriber.wordsBefore(withComma, rest))
    }

    @Test
    fun pureSilenceThrowsNoSpeech() {
        val decoder = ToneDecoder()
        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        channel.trySend(silence(1_000))
        channel.close()
        assertThrows(NoSpeechException::class.java) {
            runBlocking { LiveTranscriber.transcribe(decoder, channel) }
        }
    }
}
