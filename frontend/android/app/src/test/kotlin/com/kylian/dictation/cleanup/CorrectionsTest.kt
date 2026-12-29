package com.kylian.dictation.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CorrectionsTest {
    private fun check(vararg cases: Pair<String, String>) {
        for ((said, wanted) in cases) assertEquals(wanted, Corrections.apply(said))
    }

    @Test
    fun replacesTheSameKindOfThing() = check(
        "Let's meet at 2, no, 3." to "Let's meet at 3.",
        "Let's do coffee at 2 actually 3." to "Let's do coffee at 3.",
        "I'll pick you up at five, wait, no, six thirty." to "I'll pick you up at six thirty.",
        "They want four hundred dollars, sorry, five hundred dollars, before Friday." to "They want five hundred dollars, before Friday.",
        "Send it to Mark, I mean Mike, before noon." to "Send it to Mike, before noon.",
        "The flight lands on Tuesday, sorry, Wednesday morning." to "The flight lands on Wednesday morning.",
        "It's on the second floor. Oh wait, third floor." to "It's on the third floor.",
        "It takes about twenty minutes, no, more like thirty." to "It takes about thirty minutes.",
        "Grab two bags of ice, actually make it four." to "Grab four bags of ice.",
        "I've known him for six years, actually seven." to "I've known him for seven years.",
        "I'll have tea, no, coffee, and a cookie." to "I'll have coffee, and a cookie.",
        "We're coming with three people. Actually, make that four." to "We're coming with four people.",
    )

    @Test
    fun startsAgainFromTheSameWord() = check(
        "We have to be out by the fifteenth, no, by the twentieth, because of the landlord." to
            "We have to be out by the twentieth, because of the landlord.",
        "She's coming in the first week, I mean the second week of January." to "She's coming in the second week of January.",
        "My flight is at noon. Sorry, at 1." to "My flight is at 1.",
        "The red one. No, the blue one." to "The blue one.",
        "Tell her I said yes. Actually, tell her I said maybe." to "Tell her I said maybe.",
        "I think the numbers on page three, sorry, on page four are wrong." to "I think the numbers on page four are wrong.",
        "Wir treffen uns am Montag, nein, am Dienstag um acht." to "Wir treffen uns am Dienstag um acht.",
    )

    @Test
    fun leavesEverythingElseAlone() {
        for (text in listOf(
            "No, we're not going on Friday, we're going on Saturday.",
            "I don't need two, no, I need three.",
            "I went to the store, no, the store was closed.",
            "I like the red one, no, the blue one is better.",
            "I was late, sorry, I was driving.",
            "I missed your call, sorry, I was driving.",
            "Is it on the left? No, on the right.",
            "Let's go on Tuesday, no, Wednesday works better.",
            "I'd like the soup, no onions please.",
            "There's no way he said that.",
            "I actually enjoyed the movie.",
            "We won 3 to 2, not 2 to 3.",
            "I talked to Sarah, no, Mike was there.",
            "I talked to Sarah, no, Mike told me.",
            "I'll be there, no, really, I will.",
            "I was late, sorry, traffic.",
            "Yes, no, maybe.",
            "I'm free on Monday, well, Tuesday too.",
            "It's 4. No, 5 people came.",
            "I have two kids, no pets.",
        )) assertEquals(text, Corrections.apply(text))
    }

    @Test
    fun knowsWhereThereMayBeMore() {
        for (text in listOf("Can you buy milk, no scratch that, bread.", "I'll come by car, no, I think by bike.", "I work here. Sorry, there.")) {
            assertTrue(text, Corrections.mayBeIn(text))
        }
        for (text in listOf(
            "Somebody should look at that before we launch. Actually, let's make it a requirement.",
            "There's no way he said that.", "No, I haven't seen it yet.", "I actually enjoyed the movie.", "I'm sorry, but I can't.",
        )) assertFalse(text, Corrections.mayBeIn(text))
    }
}
