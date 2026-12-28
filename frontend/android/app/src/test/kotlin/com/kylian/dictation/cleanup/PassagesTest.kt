package com.kylian.dictation.cleanup

import org.junit.Assert.assertEquals
import org.junit.Test

class PassagesTest {
    private val first = "We finished the design last week, and the client was happy with all of it."
    private val second = "Now we're working on the backend, which should be done some time next week."

    @Test
    fun splitsBetweenSentences() {
        assertEquals(listOf(first, second), Passages.split("$first $second"))
        assertEquals(listOf("Yes. No problem. See you."), Passages.split("Yes. No problem. See you."))
        assertEquals(listOf("The hotel is? The hotel is full."), Passages.split("The hotel is? The hotel is full."))
        assertEquals(emptyList<String>(), Passages.split("  "))
    }

    @Test
    fun keepsACorrectionWithWhatItCorrects() {
        for (correction in listOf("No, this week.", "Actually, make that this week.", "Sorry, I meant this week.", "Scratch that.")) {
            assertEquals(listOf("$first $correction", second), Passages.split("$first $correction $second"))
        }
    }

    @Test
    fun doesNotSplitAfterAnAbbreviation() {
        val text = "The appointment that I made for next Wednesday starts at 3 p.m. with Dr. Lee."
        assertEquals(listOf(text), Passages.split(text))
    }
}
