package com.kylian.dictation.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapitalsTest {
    private fun after(before: String?, text: String, names: List<String> = emptyList()) =
        Capitals.fit(text, Surroundings(before), everywhere = true, names)

    @Test
    fun aSentenceStartsWhereAKeyboardSaysSo() {
        for (before in listOf(null, "", "  ", "I'm late. ", "I'm late.", "Really? ", "Dear Sam,\n", "He said \"no.\" ", "Fine (I think.) ", "It's done. \"")) {
            assertTrue("After: $before", Capitals.startsSentence(before))
        }
        for (before in listOf("I'm late ", "I'm late", "Dear Sam, ", "at 3 p.m. ", "well... ", "He said \"", "three: ", "cats & ", "version 2")) {
            assertFalse("After: $before", Capitals.startsSentence(before))
        }
    }

    @Test
    fun goesOnWithoutACapital() {
        assertEquals("because the bus is late. Sorry!", after("I'll be there at six ", "Because the bus is late. Sorry!"))
        assertEquals("a friend told me.", after("This is what", "A friend told me."))
        assertEquals("Because the bus is late.", after("I'm not there yet. ", "Because the bus is late."))
        assertEquals("Because the bus is late.", after("", "Because the bus is late."))
    }

    @Test
    fun keepsTheCapitalsThatAreAlwaysThere() {
        for (text in listOf("I think so.", "I'm late.", "Tuesday works.", "NASA called.", "Dr. Lee called.")) {
            assertEquals(text, after("She said that ", text))
        }
        assertEquals("Kylian's friend", after("I met ", "Kylian's friend", names = listOf("Kylian")))
        assertEquals("tailscale works", after("I think ", "Tailscale works", names = listOf("tailscale")))
    }

    @Test
    fun aFieldCanDoWithoutCapitals() {
        val field = Surroundings("", wantsCapitals = false)
        assertEquals("weather in Toronto. and I mean today", Capitals.fit("Weather in Toronto. And I mean today", field, everywhere = true))
        assertEquals("Weather in Toronto.", Capitals.fit("Weather in Toronto.", field, everywhere = false))
    }
}
