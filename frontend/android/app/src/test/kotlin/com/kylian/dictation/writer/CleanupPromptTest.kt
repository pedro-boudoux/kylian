package com.kylian.dictation.writer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class CleanupPromptTest {
    @Test
    fun namesTheLanguageUnlessItIsEnglish() {
        assertTrue("(Keep it in German.)" in CleanupPrompt.turn("Wir essen um acht.", Locale.GERMAN))
        assertFalse("Keep it" in CleanupPrompt.turn("Dinner is at eight.", Locale.UK))
        assertFalse("Keep it" in CleanupPrompt.turn("Hm.", null))
    }
}
