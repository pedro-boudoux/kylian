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
    fun theExamplesFollowTheRules() {
        for ((request, answer) in WriterPrompt.EXAMPLES) {
            assertNull("$request is repeated", WriterPrompt.askingAgain(answer, request, null))
            assertEquals(answer, WriterPrompt.withoutBlanks(answer, request))
        }
    }
}
