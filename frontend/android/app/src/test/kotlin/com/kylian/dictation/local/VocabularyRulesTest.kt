package com.kylian.dictation.local

import com.kylian.dictation.api.ApiException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class VocabularyRulesTest {
    @Test
    fun normalizesAndDeduplicatesWithNfcCaseFold() {
        val items = VocabularyRules.validateBatch(
            lines = listOf("  Kylian ", "Sofi\u0301a"),
            existingKeys = emptySet(),
            existingCount = 0,
            existingChars = 0,
        )
        assertEquals(listOf("Kylian", "Sofi\u0301a"), items.map { it.term })
        assertEquals("sofía", items[1].key)

        val dup = assertThrows(ApiException::class.java) {
            VocabularyRules.validateBatch(
                lines = listOf("Kylian", "kylian"),
                existingKeys = emptySet(),
                existingCount = 0,
                existingChars = 0,
            )
        }
        assertEquals("vocabulary_duplicate", dup.code)
        assertTrue(dup.message.startsWith("Line 2:"))
    }

    @Test
    fun rejectsEmptyTooLongControlCharsAndLimitOverflow() {
        assertEquals("vocabulary_invalid", assertThrows(ApiException::class.java) { VocabularyRules.validate("   ") }.code)
        assertEquals(
            "vocabulary_invalid",
            assertThrows(ApiException::class.java) { VocabularyRules.validate("a".repeat(101)) }.code,
        )
        assertEquals(
            "vocabulary_invalid",
            assertThrows(ApiException::class.java) { VocabularyRules.validate("bad\u0007bell") }.code,
        )
        assertEquals(
            "vocabulary_limit",
            assertThrows(ApiException::class.java) {
                VocabularyRules.validateBatch(listOf("extra"), emptySet(), VocabularyRules.ENTRY_LIMIT, 100)
            }.code,
        )
        assertEquals(
            "vocabulary_limit",
            assertThrows(ApiException::class.java) {
                VocabularyRules.validateBatch(listOf("12345"), emptySet(), 10, VocabularyRules.CHARACTER_LIMIT - 2)
            }.code,
        )
    }

    @Test
    fun utcTimestampsSortLexicographicallyAtZeroMillis() {
        val exact = utcTimestamp(Instant.parse("2026-12-25T05:00:00Z"))
        val later = utcTimestamp(Instant.parse("2026-12-25T05:00:00.123Z"))
        assertEquals("2026-12-25T05:00:00.000Z", exact)
        assertTrue(exact < later)
        assertEquals(Instant.parse("2026-12-25T05:00:00Z"), Instant.parse(exact))
    }
}
