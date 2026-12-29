package com.kylian.dictation.writer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class WriterPromptTest {
    private val spanish = Locale.forLanguageTag("es")
    private val portuguese = Locale.forLanguageTag("pt-BR")

    @Test
    fun namesTheLanguageRightAfterARequestThatIsNotInEnglish() {
        assertEquals(
            "Dile a Ana que llego tarde.\n\n(Write everything in Spanish.)",
            WriterPrompt.namingLanguage("Dile a Ana que llego tarde.", spanish),
        )
        assertEquals("Tell Ana I'm late.", WriterPrompt.namingLanguage("Tell Ana I'm late.", Locale.US))
        assertEquals("Hm.", WriterPrompt.namingLanguage("Hm.", null))
    }

    @Test
    fun leavesARequestForAnotherLanguageAlone() {
        for ((request, spoken) in listOf(
            "Escribe un correo en inglés a mi jefe." to spanish,
            "Traduz para inglês, onde fica a farmácia?" to portuguese,
            "Übersetze das ins Französische." to Locale.GERMAN,
        )) assertEquals(request, WriterPrompt.namingLanguage(request, spoken))
        // Its own name does not count.
        assertTrue(WriterPrompt.namingLanguage("Escribe en español.", spanish).endsWith("(Write everything in Spanish.)"))
    }

    @Test
    fun removesBlanksThatNobodyFilledIn() {
        assertEquals(
            "Hi,\n\nThe sink is leaking.\n\nThank you,",
            WriterPrompt.withoutBlanks("Hi [Landlord's Name],\n\nThe sink is leaking.\n\nThank you,\n[Your Name]", "Write to my landlord."),
        )
        assertEquals("Done.", WriterPrompt.withoutBlanks("  Done.\n", "Say done."))
        val wanted = "Add [WIP] to the title."
        assertEquals("[WIP] Title", WriterPrompt.withoutBlanks("[WIP] Title", wanted))
        assertEquals("- [ ] Milk", WriterPrompt.withoutBlanks("- [ ] Milk", "Checklist with [ ], milk."))
    }

    @Test
    fun asksAgainOnlyWhenTheRequestCameBack() {
        val request = "Erinnere Paul daran, dass er den Schlüssel mitbringen soll."
        val again = WriterPrompt.askingAgain(request, request, Locale.GERMAN)
        assertTrue(again.toString(), again!!.endsWith("(Write everything in German.)"))
        // A small change is still a repeat.
        assertNotNull(WriterPrompt.askingAgain("Rappelle Julien d'apporter les billets.", "Rappelle à Julien d'apporter les billets.", Locale.FRENCH))

        assertNull(WriterPrompt.askingAgain("Hey Paul, denk an den Schlüssel!", request, Locale.GERMAN))
        assertNull(WriterPrompt.askingAgain("No.", "Tell Dave no.", null))
        assertNull(
            "Dictation without its fillers is what the user wants",
            WriterPrompt.askingAgain("The plan is to leave at nine.", "So the plan is, um, the plan is to leave at nine.", null),
        )
        assertNull(WriterPrompt.askingAgain("", request, null))
    }

    @Test
    fun aLongDictationIsNotARequestThatCameBack() {
        val dictation = "So this is what I think. " + "It works well and people like it. ".repeat(6).trim()
        assertNull(WriterPrompt.askingAgain(dictation, dictation, null))
    }

    @Test
    fun onlyTypesWhatIsGoingToStay() {
        val request = "Remind Paul to bring the key, and thank him."
        fun settled(answer: String) = WriterPrompt.settledPart(answer, request)
        assertEquals("", settled("Remind"))
        assertEquals("It may be the request once more", "", settled("Remind Paul to bring the"))
        assertEquals("Hey Paul, please", settled("Hey Paul, please"))
        assertEquals("Remind me, Paul, please do", settled("Remind me, Paul, please do"))

        // A blank is removed, so nothing of it may show up.
        assertEquals("Hi", settled("Hi ["))
        assertEquals("Hi", settled("Hi [Your Na"))
        assertEquals("Hi, thanks", settled("Hi [Name], thanks"))
        assertEquals("Hi,\n\nThanks,", settled("Hi,\n\nThanks,\n[Your Name]"))
        // A dash or a line break may be all there is.
        assertEquals("- Milk", settled("- Milk\n- "))
        assertEquals("Hi,", settled("Hi,\n\n"))
        assertEquals("Add [WIP", WriterPrompt.settledPart("Add [WIP", "Put [WIP] in front."))
    }

    @Test
    fun everyAnswerIsTypedInPiecesThatNeverChange() {
        for ((request, answer) in WriterPrompt.EXAMPLES + ("Write to my landlord." to "Hi [Name],\n\n- One\n- [Item]\n- Two\n\nThanks,\n[Your Name]")) {
            val finished = WriterPrompt.withoutBlanks(answer, request)
            for (length in 0..answer.length) {
                val settled = WriterPrompt.settledPart(answer.take(length), request)
                assertTrue("\"$settled\" is not the start of \"$finished\"", finished.startsWith(settled))
            }
        }
    }

    @Test
    fun longRequestsAreReadInPartsWithoutCuttingWords() {
        val request = WriterPrompt.turn("one two three ".repeat(100))
        val parts = WriterPrompt.parts(request, 400)
        assertEquals(request, parts.joinToString(""))
        assertTrue(parts.toString(), parts.size > 3 && parts.all { it.length <= 400 })
        assertTrue(parts.drop(1).all { it.startsWith(" ") })
        assertEquals(listOf("short"), WriterPrompt.parts("short", 400))
        val unspaced = "字".repeat(900)
        assertEquals(listOf(unspaced), WriterPrompt.parts(unspaced, 400))
    }

    @Test
    fun theExamplesFollowTheRules() {
        for ((request, answer) in WriterPrompt.EXAMPLES) {
            assertNull("$request is repeated", WriterPrompt.askingAgain(answer, request, null))
            assertEquals(answer, WriterPrompt.withoutBlanks(answer, request))
        }
    }
}
