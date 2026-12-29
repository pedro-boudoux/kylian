package com.kylian.dictation.local

import android.content.ContentValues
import android.database.SQLException
import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.DeliveryOutcome
import com.kylian.dictation.api.HistoryDetail
import com.kylian.dictation.api.HistoryItem
import com.kylian.dictation.api.HistoryPage
import com.kylian.dictation.api.HistoryStore
import com.kylian.dictation.api.Vocabulary
import com.kylian.dictation.api.VocabularyStore
import com.kylian.dictation.api.VocabularyTerm
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Pure validation rules for local personal dictionary entries, matching Kylian's backend limits. */
object VocabularyRules {
    const val ENTRY_LIMIT = 200
    const val CHARACTER_LIMIT = 4_000
    const val TERM_LIMIT = 100

    data class Normalized(val term: String, val key: String)

    fun validate(raw: String): Normalized {
        val term = raw.trim()
        if (term.isEmpty()) throw ApiException("vocabulary_invalid", "Enter a word or short phrase")
        if (term.codePointCount(0, term.length) > TERM_LIMIT) {
            throw ApiException("vocabulary_invalid", "Keep each entry under $TERM_LIMIT characters")
        }
        if (term.any { Character.isISOControl(it) || it == '\u2028' || it == '\u2029' }) {
            throw ApiException("vocabulary_invalid", "Entry contains unsupported characters")
        }
        val key = Normalizer.normalize(term, Normalizer.Form.NFC).lowercase(Locale.ROOT)
        return Normalized(term, key)
    }

    fun validateBatch(
        lines: List<String>,
        existingKeys: Set<String>,
        existingCount: Int,
        existingChars: Int,
    ): List<Normalized> {
        val seen = existingKeys.toMutableSet()
        var count = existingCount
        var chars = existingChars
        val validated = mutableListOf<Normalized>()
        for ((index, raw) in lines.withIndex()) {
            val lineNum = index + 1
            val item = try {
                validate(raw)
            } catch (error: ApiException) {
                throw ApiException(error.code, if (lines.size == 1) error.message else "Line $lineNum: ${error.message}")
            }
            if (!seen.add(item.key)) {
                val msg = "Already in dictionary"
                throw ApiException("vocabulary_duplicate", if (lines.size == 1) msg else "Line $lineNum: $msg")
            }
            if (count >= ENTRY_LIMIT) {
                throw ApiException("vocabulary_limit", "Dictionary is full ($ENTRY_LIMIT words)")
            }
            val nextChars = chars + item.term.codePointCount(0, item.term.length)
            if (nextChars > CHARACTER_LIMIT) {
                throw ApiException("vocabulary_limit", "Dictionary character limit reached")
            }
            count++
            chars = nextChars
            validated += item
        }
        return validated
    }
}

/** Reports a full or damaged storage like any other refused request, so every screen can explain it. */
private suspend fun <T> inStorage(dispatcher: CoroutineDispatcher, work: () -> T): T = withContext(dispatcher) {
    try {
        work()
    } catch (_: SQLException) {
        throw ApiException("storage_failed", "Couldn’t use this phone’s storage. Check that it isn’t full.")
    }
}

class LocalVocabularyStore(
    private val db: LocalDatabase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : VocabularyStore {

    override suspend fun vocabulary(): Vocabulary = inStorage(ioDispatcher) {
        val terms = mutableListOf<VocabularyTerm>()
        db.readableDatabase.query(
            "vocabulary",
            arrayOf("id", "term"),
            null,
            null,
            null,
            null,
            "created_at ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                terms += VocabularyTerm(cursor.getString(0), cursor.getString(1))
            }
        }
        Vocabulary(terms, VocabularyRules.ENTRY_LIMIT)
    }

    suspend fun snapshot(): List<String> = vocabulary().terms.map(VocabularyTerm::term)

    override suspend fun addTerms(text: String) = inStorage(ioDispatcher) {
        val lines = text.lines()
        val database = db.writableDatabase
        database.beginTransaction()
        try {
            val existingKeys = mutableSetOf<String>()
            var existingChars = 0
            database.query("vocabulary", arrayOf("term", "normalized_key"), null, null, null, null, null).use { cursor ->
                while (cursor.moveToNext()) {
                    val existing = cursor.getString(0)
                    existingChars += existing.codePointCount(0, existing.length)
                    existingKeys += cursor.getString(1)
                }
            }
            val items = VocabularyRules.validateBatch(lines, existingKeys, existingKeys.size, existingChars)
            val now = utcTimestamp()
            for (item in items) {
                val values = ContentValues().apply {
                    put("id", UUID.randomUUID().toString())
                    put("term", item.term)
                    put("normalized_key", item.key)
                    put("created_at", now)
                    put("updated_at", now)
                }
                database.insertOrThrow("vocabulary", null, values)
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    override suspend fun changeTerm(id: String, term: String) = inStorage(ioDispatcher) {
        val normalized = VocabularyRules.validate(term)
        val database = db.writableDatabase
        database.beginTransaction()
        try {
            var found = false
            var otherChars = 0
            database.query("vocabulary", arrayOf("id", "term", "normalized_key"), null, null, null, null, null).use { cursor ->
                while (cursor.moveToNext()) {
                    val rowId = cursor.getString(0)
                    val rowTerm = cursor.getString(1)
                    val rowKey = cursor.getString(2)
                    if (rowId == id) {
                        found = true
                    } else {
                        if (rowKey == normalized.key) {
                            throw ApiException("vocabulary_duplicate", "Already in dictionary")
                        }
                        otherChars += rowTerm.codePointCount(0, rowTerm.length)
                    }
                }
            }
            if (!found) throw ApiException("vocabulary_not_found", "Word no longer exists")
            if (otherChars + normalized.term.codePointCount(0, normalized.term.length) > VocabularyRules.CHARACTER_LIMIT) {
                throw ApiException("vocabulary_limit", "Dictionary character limit reached")
            }
            val values = ContentValues().apply {
                put("term", normalized.term)
                put("normalized_key", normalized.key)
                put("updated_at", utcTimestamp())
            }
            database.update("vocabulary", values, "id = ?", arrayOf(id))
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    override suspend fun deleteTerm(id: String) = inStorage(ioDispatcher) {
        db.writableDatabase.delete("vocabulary", "id = ?", arrayOf(id))
        Unit
    }
}

class LocalHistoryStore(
    private val db: LocalDatabase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : HistoryStore {

    suspend fun record(rawText: String, finalText: String, outcome: DeliveryOutcome) {
        val values = ContentValues().apply {
            put("id", UUID.randomUUID().toString())
            put("created_at", utcTimestamp())
            put("raw_text", rawText)
            put("final_text", finalText)
            put("delivery_status", outcome.wire)
        }
        inStorage(ioDispatcher) { db.writableDatabase.insertOrThrow("history", null, values) }
    }

    override suspend fun history(limit: Int, offset: Int): HistoryPage = inStorage(ioDispatcher) {
        val database = db.readableDatabase
        val total = database.rawQuery("SELECT COUNT(*) FROM history", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
        val items = mutableListOf<HistoryItem>()
        database.query(
            "history",
            arrayOf("id", "created_at", "final_text"),
            null,
            null,
            null,
            null,
            "created_at DESC",
            "$offset,$limit",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val text = cursor.getString(2)
                val preview = if (text.length > PREVIEW_MAX_CHARS) text.take(PREVIEW_MAX_CHARS) + "…" else text
                items += HistoryItem(
                    id = cursor.getString(0),
                    createdAt = cursor.getString(1),
                    preview = preview,
                    composeFailed = false,
                )
            }
        }
        HistoryPage(items, total)
    }

    override suspend fun historyDetail(id: String): HistoryDetail = inStorage(ioDispatcher) {
        db.readableDatabase.query(
            "history",
            arrayOf("id", "raw_text", "final_text"),
            "id = ?",
            arrayOf(id),
            null,
            null,
            null,
        ).use { cursor ->
            if (!cursor.moveToFirst()) throw ApiException("history_not_found", "Entry no longer exists")
            HistoryDetail(
                id = cursor.getString(0),
                rawText = cursor.getString(1),
                finalText = cursor.getString(2),
                composeFailed = false,
            )
        }
    }

    override suspend fun deleteHistory(id: String) = inStorage(ioDispatcher) {
        db.writableDatabase.delete("history", "id = ?", arrayOf(id))
        Unit
    }

    override suspend fun clearHistory() = inStorage(ioDispatcher) {
        db.writableDatabase.delete("history", null, null)
        Unit
    }

    override suspend fun regenerate(id: String): HistoryDetail = historyDetail(id)

    private companion object {
        const val PREVIEW_MAX_CHARS = 180
    }
}

private val UTC_MILLIS_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

internal fun utcTimestamp(instant: Instant = Instant.now()): String = UTC_MILLIS_FORMAT.format(instant)
