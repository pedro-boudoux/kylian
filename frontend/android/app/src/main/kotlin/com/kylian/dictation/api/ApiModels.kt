package com.kylian.dictation.api

import org.json.JSONObject

enum class DictationMode(val wire: String) {
    STANDARD("standard"),
    AI_COMPOSE("ai_compose"),
}

enum class DeliveryOutcome(val wire: String) {
    INSERTED("inserted"),
    COPIED_TO_CLIPBOARD("copied_to_clipboard"),
}

data class Health(val components: Map<String, String>) {
    /** Everything Standard Dictation needs. Ollama and history are optional. */
    val canTranscribe: Boolean
        get() = listOf("ffmpeg", "whisper", "model").all { components[it] == READY }

    /** Enough for AI Compose when the phone has already transcribed the request. */
    val canWrite: Boolean get() = components["ollama"] == READY
    val canCompose: Boolean get() = canTranscribe && canWrite
    val missing: List<String> get() = components.filterValues { it == "unavailable" }.keys.toList()

    companion object {
        private const val READY = "ready"

        fun parse(json: JSONObject): Health {
            val components = json.getJSONObject("components")
            return Health(components.keys().asSequence().associateWith(components::getString))
        }
    }
}

data class DictationResult(
    val id: String,
    val finalText: String,
    val composeFailed: Boolean,
) {
    companion object {
        fun parse(json: JSONObject) = DictationResult(
            id = json.getString("id"),
            finalText = json.getString("final_text"),
            composeFailed = json.optString("compose_status") == "failed",
        )
    }
}

data class HistoryItem(
    val id: String,
    val createdAt: String,
    val preview: String,
    val composeFailed: Boolean,
) {
    companion object {
        fun parse(json: JSONObject) = HistoryItem(
            id = json.getString("id"),
            createdAt = json.getString("created_at"),
            preview = json.getString("text_preview"),
            composeFailed = json.optString("compose_status") == "failed",
        )
    }
}

data class HistoryPage(val items: List<HistoryItem>, val total: Long) {
    companion object {
        fun parse(json: JSONObject): HistoryPage {
            val items = json.getJSONArray("items")
            return HistoryPage(
                List(items.length()) { HistoryItem.parse(items.getJSONObject(it)) },
                json.getLong("total"),
            )
        }
    }
}

data class HistoryDetail(
    val id: String,
    val rawText: String,
    val finalText: String,
    val composeFailed: Boolean,
) {
    companion object {
        fun parse(json: JSONObject) = HistoryDetail(
            id = json.getString("id"),
            rawText = json.getString("raw_text"),
            finalText = json.getString("final_text"),
            composeFailed = json.optString("compose_status") == "failed",
        )
    }
}

data class VocabularyTerm(val id: String, val term: String)

data class Vocabulary(val terms: List<VocabularyTerm>, val limit: Int) {
    companion object {
        fun parse(json: JSONObject): Vocabulary {
            val items = json.getJSONArray("items")
            return Vocabulary(
                List(items.length()) { index ->
                    items.getJSONObject(index).run { VocabularyTerm(getString("id"), getString("term")) }
                }.distinctBy(VocabularyTerm::id),
                json.getJSONObject("usage").getInt("entry_limit"),
            )
        }
    }
}
