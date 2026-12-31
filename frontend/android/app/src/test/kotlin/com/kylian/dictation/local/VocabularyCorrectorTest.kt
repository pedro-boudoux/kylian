package com.kylian.dictation.local

import org.junit.Assert.assertEquals
import org.junit.Test

class VocabularyCorrectorTest {
    private fun correct(text: String, vararg terms: String): String =
        VocabularyCorrector.apply(text, terms.toList())

    @Test
    fun restoresSplitWordsAccentsAndPhoneticSpellings() {
        assertEquals(
            " pgvector,  OpenAI API!\nSofía: Kylian’s and Kylian's. ",
            correct(
                " PG vector,  open ai api!\nSofia: Killian’s and Killian's. ",
                "Sofía", "Kylian", "OpenAI", "OpenAI API", "pgvector", "S",
            ),
        )
        assertEquals(
            "Philippe, Casandra, Ximena, Zaragoza",
            correct(
                "Filipe, Kasandra, Simena, Saragosa",
                "Philippe", "Casandra", "Ximena", "Zaragoza",
            ),
        )
        assertEquals("Sofía y Sofía", correct("SOFI\u0301A y Sofia", "Sofía"))
    }

    @Test
    fun editsAreForLongTermsAndDoNotMergeOrdinaryWords() {
        for (input in listOf("Kubernates", "Kuberntes", "Kubernetess")) {
            assertEquals("Kubernetes", correct(input, "Kubernetes"))
        }
        assertEquals("care for", correct("care for", "Carrefour"))
        assertEquals("Kubernetes pods", correct("Kubernetes pods", "Kubernetes"))
        assertEquals("kubernetess", correct("kubernetess", "Kubernetes", "kubernetess"))
    }

    @Test
    fun shortTermsRequirePunctuationAndProtectContractionsAndNumbers() {
        assertEquals(
            "Option C beats a net loss. We use C++ and vector databases, not Web Socket.",
            correct(
                "Option C beats a net loss. We use c++ and vector databases, not Web Socket.",
                "C++", ".NET", "A+", "vector database", "WebSockets",
            ),
        )
        assertEquals("I use Yahoo!", correct("I use yahoo", "Yahoo!"))
        val text = "I’d like Windows 11, and we're done."
        assertEquals(text, correct(text, "ID", "Windows 10", "WERE"))
        assertEquals("a b c d", correct("a b c d", "abcd"))
        assertEquals("abc", correct("a b c", "abc"))
    }

    @Test
    fun exactTermsWinTiesAndReplacementsDoNotCascade() {
        val text = "Sofia, Sofía. Kylian's .NET, C++ and Node.js!"
        assertEquals(
            text,
            correct(text, "Sofía", "Sofia", "Killian", "Kylian", ".NET", "C++", "Node.js"),
        )
        assertEquals(
            "open AI API Today",
            correct("open ai api today", "OpenAI", "AI API Today", "OpenAI API"),
        )
        assertEquals("OpenAI", correct("open ai", "OpenAI", "Open AI"))
        assertEquals("O'Reilly’s CI/CD", correct("o'reilly’s ci/cd", "O'Reilly", "CI/CD"))
        assertEquals("nothing here", correct("nothing here"))
        assertEquals("Hi!", correct("Hi!", "...", "☃"))
    }
}
