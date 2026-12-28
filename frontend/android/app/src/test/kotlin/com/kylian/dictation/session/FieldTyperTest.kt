package com.kylian.dictation.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldTyperTest {
    /** A text field with its cursor at [cursor]. */
    private class FakeField(start: String = "", var cursor: Int = start.length, override val multiLine: Boolean = true) : Field {
        val text = StringBuilder(start)
        val keystrokes = mutableListOf<String>()
        override var hasSelection = false

        /** Some editors never say what they contain. */
        var secretive = false

        /** The app is starting the field anew, and does not answer until it has. */
        var restarting = false

        override fun before(length: Int) = if (restarting) null else if (secretive) "" else text.substring(maxOf(0, cursor - length), cursor)
        override fun after(length: Int) = if (secretive) "" else text.substring(cursor, minOf(text.length, cursor + length))
        override fun type(text: String, remove: Int): Boolean {
            keystrokes += text
            this.text.replace(cursor - remove, cursor, text)
            cursor += text.length - remove
            return true
        }
    }

    @Test
    fun typesATextOnceWhetherItComesInPiecesOrNot() {
        for (pieces in listOf(emptyList(), listOf("Hey"), listOf("Hey", "Hey Sam, I'm", "Hey Sam, I'm late"))) {
            val field = FakeField("Well.now", cursor = 5)
            val typer = FieldTyper(field)
            pieces.forEach(typer::type)
            assertTrue(typer.finish("Hey Sam, I'm late!"))
            assertEquals("Well. Hey Sam, I'm late! now", field.text.toString())
        }
    }

    @Test
    fun onlyAddsToTheEnd() {
        val field = FakeField()
        val typer = FieldTyper(field)
        listOf("Hi,", "Hi,", "Hi,\n\nThe", "Hi,\n\nThe sink").forEach(typer::type)
        assertTrue(typer.finish("Hi,\n\nThe sink leaks."))
        assertEquals(listOf("Hi,", "\n\nThe", " sink", " leaks."), field.keystrokes)
        assertEquals("Hi,\n\nThe sink leaks.", field.text.toString())
    }

    @Test
    fun aFieldWithOneLineGetsOneLine() {
        val field = FakeField(multiLine = false)
        val typer = FieldTyper(field)
        listOf("Hi,", "Hi,\n\nThe").forEach(typer::type)
        assertTrue(typer.finish("Hi,\n\nThe sink leaks."))
        assertEquals("Hi, The sink leaks.", field.text.toString())
    }

    @Test
    fun replacesATextThatTurnedOutDifferent() {
        val field = FakeField("Note:")
        val typer = FieldTyper(field)
        typer.type("Hey Sam")
        assertTrue(typer.finish("Tell Sam I'm late."))
        assertEquals("Note: Tell Sam I'm late.", field.text.toString())
    }

    @Test
    fun takesBackOnlyItsOwnText() {
        val field = FakeField("Keep this.")
        val typer = FieldTyper(field)
        typer.type("Hey Sam")
        typer.takeBack()
        assertEquals("Keep this.", field.text.toString())
        typer.takeBack()
        assertEquals("Keep this.", field.text.toString())

        typer.type("Hey Sam")
        field.type("?")
        typer.takeBack()
        assertEquals("The user has typed since", "Keep this. Hey Sam?", field.text.toString())
    }

    @Test
    fun stopsWhenTheTextIsNoLongerInFrontOfTheCursor() {
        val sent = FakeField()
        val typer = FieldTyper(sent)
        typer.type("Hey Sam")
        assertTrue(typer.isInPlace())
        // The user tapped Send, and the app emptied its field.
        sent.text.clear()
        sent.cursor = 0
        assertFalse(typer.isInPlace())
        typer.type("Hey Sam, I'm late")
        assertFalse(typer.finish("Hey Sam, I'm late!"))
        assertEquals("The rest must not end up in the next message", "", sent.text.toString())
    }

    @Test
    fun goesOnWhenTheCursorComesBack() {
        val field = FakeField()
        val typer = FieldTyper(field)
        typer.type("Hey Sam")
        field.cursor = 3
        typer.type("Hey Sam, I'm")
        assertEquals("Hey Sam", field.text.toString())
        field.cursor = 7
        assertTrue(typer.finish("Hey Sam, I'm late!"))
        assertEquals("Hey Sam, I'm late!", field.text.toString())
    }

    @Test
    fun waitsWhereItCouldNotUndoAnything() {
        val selected = FakeField("old")
        selected.hasSelection = true
        FieldTyper(selected).type("Hey")
        assertEquals("Cancelling could not bring the selected text back", "old", selected.text.toString())
    }

    @Test
    fun worksInAFieldThatNeverSaysWhatItContains() {
        val field = FakeField().also { it.secretive = true }
        val typer = FieldTyper(field)
        listOf("Hey", "Hey Sam").forEach(typer::type)
        assertFalse("Without proof, a restarted field counts as another one", typer.isInPlace())
        assertTrue(typer.finish("Hey Sam!"))
        assertEquals("Hey Sam!", field.text.toString())

    }

    @Test
    fun neverRemovesTextBlindly() {
        val field = FakeField().also { it.secretive = true }
        val typer = FieldTyper(field)
        typer.type("Hey")
        assertFalse(typer.finish("Something else."))
        typer.takeBack()
        assertEquals("Hey", field.text.toString())
    }

    @Test
    fun findsItsTextAgainAfterTheAppRestartedTheField() {
        val field = FakeField()
        val typer = FieldTyper(field)
        typer.type("Hey")
        field.restarting = true
        typer.type("Hey Sam")
        assertEquals("Hey", field.text.toString())
        field.restarting = false
        assertTrue(typer.isInPlace())
        typer.type("Hey Sam, I'm")
        assertEquals("Hey Sam, I'm", field.text.toString())
        field.restarting = true
        assertFalse("Half a text is not enough", typer.finish("Hey Sam, I'm late!"))
        field.restarting = false
        assertTrue(typer.finish("Hey Sam, I'm late!"))
        assertEquals("Hey Sam, I'm late!", field.text.toString())

        // The restart can also come with the last piece.
        val short = object : Field by field {
            override fun type(text: String, remove: Int) = field.type(text, remove).also { field.restarting = true }
        }
        field.text.clear()
        field.cursor = 0
        val other = FieldTyper(short)
        assertFalse(other.finish("No."))
        assertFalse(other.finish("No."))
        field.restarting = false
        assertTrue(other.finish("No."))
        assertEquals("It is typed once", "No.", field.text.toString())
        // The user can still cancel.
        other.takeBack()
        assertEquals("", field.text.toString())
    }
}
