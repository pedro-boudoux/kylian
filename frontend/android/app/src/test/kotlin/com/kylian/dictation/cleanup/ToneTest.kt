package com.kylian.dictation.cleanup

import org.junit.Assert.assertEquals
import org.junit.Test

class ToneTest {
    private val said = "Hey, are you free tonight? I was thinking we could get dinner, but only if you’re not too tired."

    @Test
    fun formalLeavesTheTextAlone() = assertEquals(said, Tone.FORMAL.apply(said))

    @Test
    fun casualHasFewerCommasAndNoPeriodAtTheEnd() {
        assertEquals(
            "Hey are you free tonight? I was thinking we could get dinner but only if you’re not too tired",
            Tone.CASUAL.apply(said),
        )
        assertEquals("I'm late. Start without me", Tone.CASUAL.apply("I'm late. Start without me."))
        assertEquals("If it rains, we'll cancel", Tone.CASUAL.apply("If it rains, we'll cancel."))
        assertEquals("See you there!", Tone.CASUAL.apply("See you there!"))
    }

    @Test
    fun casualKeepsThePeriodOfALongText() {
        val long = "This is a sentence. ".repeat(11).trim()
        assertEquals(long, Tone.CASUAL.apply(long))
        assertEquals(long.lowercase().removeSuffix("."), Tone.VERY_CASUAL.apply(long))
    }

    @Test
    fun veryCasualHasNoCapitalsAndHardlyAnyCommas() {
        assertEquals(
            "hey are you free tonight? i was thinking we could get dinner but only if you’re not too tired",
            Tone.VERY_CASUAL.apply(said),
        )
        assertEquals("if it rains we'll cancel. ok?", Tone.VERY_CASUAL.apply("If it rains, we'll cancel. OK?"))
    }

    @Test
    fun capitalsAreAChoiceOfTheirOwn() {
        assertEquals(
            "hey are you free tonight? i was thinking we could get dinner but only if you’re not too tired",
            Tone.CASUAL.apply(said, capitals = false),
        )
        assertEquals("if it rains, i'll call sam", Tone.CASUAL.apply("If it rains, I'll call Sam.", capitals = false))
        assertEquals("If it rains I'll call Sam", Tone.VERY_CASUAL.apply("If it rains, I'll call Sam.", capitals = true))
        assertEquals("Formal always has them", said, Tone.FORMAL.apply(said, capitals = false))
    }

    @Test
    fun keepsTheCommasThatALotDependsOn() {
        for (tone in listOf(Tone.CASUAL, Tone.VERY_CASUAL)) {
            assertEquals("we need eggs, milk, and bread", tone.apply("we need eggs, milk, and bread."))
            assertEquals("we need eggs, milk and two loaves", tone.apply("we need eggs, milk and two loaves."))
            assertEquals("it's at 5, 6 or 7 for 1,800 dollars", tone.apply("it's at 5, 6 or 7 for 1,800 dollars."))
        }
    }

    @Test
    fun veryCasualKeepsSpecialSpellings() {
        assertEquals("the iPhone is at NASA by 3 pm", Tone.VERY_CASUAL.apply("The iPhone is at NASA by 3 PM."))
        assertEquals("The iPhone is at NASA by 3 PM", Tone.VERY_CASUAL.apply("The iPhone is at NASA by 3 PM.", capitals = true))
        assertEquals("ask Kylian’s friend sam", Tone.VERY_CASUAL.apply("Ask Kylian’s friend Sam.", names = listOf("Kylian")))
    }

    @Test
    fun keepsThePeriodOfAnAbbreviation() = assertEquals("See you at 3 p.m.", Tone.CASUAL.apply("See you at 3 p.m."))

    @Test
    fun theBeginningLooksLikeTheBeginningOfTheWhole() {
        val rest = "It starts at 7, so don't be late."
        for (tone in Tone.entries) for (capitals in listOf(true, false)) {
            val whole = tone.apply("$said $rest", capitals = capitals)
            val beginning = tone.apply(said, capitals = capitals, isWhole = false)
            assertEquals(beginning, whole.take(beginning.length))
        }
    }
}
