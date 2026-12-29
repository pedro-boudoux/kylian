package com.kylian.dictation.api

import com.kylian.dictation.audio.AudioFormat
import com.kylian.dictation.audio.PcmBuffer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** The backend answered with its structured error envelope. */
class ApiException(val code: String, override val message: String) : Exception(message)

/** The backend could not be reached, or did not answer like a Kylian backend. */
open class UnreachableException(cause: Exception? = null) : Exception(cause)

/** The backend does not know the address, most likely because it is older than the feature. */
class UnsupportedException : UnreachableException()

data class DictationRequest(val mode: DictationMode, val language: String?)

interface DictationBackend {
    /** Recordings given to it never leave the phone. */
    val onThisPhone: Boolean get() = false

    suspend fun health(): Health

    /**
     * Uploads [audio] while it is still being recorded, then returns the transcript. [request] is
     * read once the buffer is closed, so the user can change the mode while speaking. [onPreview]
     * gets the text so far, from backends that have it before the recording ends, and whether the user
     * has paused after exactly these words.
     */
    suspend fun dictate(
        audio: PcmBuffer,
        onPreview: (text: String, paused: Boolean) -> Unit = { _, _ -> },
        request: () -> DictationRequest,
    ): DictationResult

    /** [written] is the text a [Writer] made of the transcript, for backends that cannot compose. */
    suspend fun reportDelivery(id: String, outcome: DeliveryOutcome, written: String? = null)
    suspend fun deleteHistory(id: String)
}

interface VocabularyStore {
    suspend fun vocabulary(): Vocabulary
    suspend fun addTerms(text: String)
    suspend fun changeTerm(id: String, term: String)
    suspend fun deleteTerm(id: String)
}

interface HistoryStore {
    suspend fun history(limit: Int, offset: Int): HistoryPage
    suspend fun historyDetail(id: String): HistoryDetail
    suspend fun deleteHistory(id: String)

    /** Deletes every entry, not only the ones that are shown. */
    suspend fun clearHistory()
    suspend fun regenerate(id: String): HistoryDetail
}

/** Writes what a spoken request asks for. It is given the text only, never the audio. */
interface Writer {
    /**
     * Whether to start on a request when the user pauses, before they say that they are done. If they
     * go on, that work is thrown away. Only for a writer on this phone: nothing else may get a request
     * that the user can still cancel.
     */
    val writesAhead: Boolean get() = false

    /** Asked while the user is still talking, so a writer can use that time to get ready. */
    suspend fun canWrite(): Boolean

    /** [onText] gets the text so far, whenever there is more of it, from writers that can tell. */
    suspend fun compose(request: String, onText: (String) -> Unit = {}): String
}

/** Talks to one server for its whole life, so a dictation never moves to a different one halfway. */
class KylianApi(private val serverUrl: String?) : DictationBackend, VocabularyStore, HistoryStore, Writer {

    override suspend fun health(): Health = decodeResponse { Health.parse(get("/health", HEALTH_TIMEOUT_MS)) }

    override suspend fun history(limit: Int, offset: Int): HistoryPage =
        decodeResponse { HistoryPage.parse(get("/v1/history?limit=$limit&offset=$offset")) }

    override suspend fun historyDetail(id: String): HistoryDetail = decodeResponse { HistoryDetail.parse(get("/v1/history/$id")) }

    override suspend fun regenerate(id: String): HistoryDetail =
        decodeResponse {
            HistoryDetail.parse(sendJson("POST", "/v1/history/$id/regenerate", JSONObject(), TRANSCRIPTION_TIMEOUT_MS))
        }

    override suspend fun canWrite(): Boolean = health().canWrite

    /** The server keeps neither the request nor what it wrote. */
    override suspend fun compose(request: String, onText: (String) -> Unit): String = decodeResponse {
        sendJson("POST", "/v1/compose", JSONObject().put("text", request), COMPOSE_TIMEOUT_MS).getString("text")
    }

    override suspend fun vocabulary(): Vocabulary = decodeResponse { Vocabulary.parse(get("/v1/vocabulary")) }

    /**
     * Adds a word or phrase, or a list with one per line. A list is added as a whole or not at all,
     * and the backend names the line it refuses.
     */
    override suspend fun addTerms(text: String) {
        val lines = text.lines()
        decodeResponse {
            if (lines.size == 1) {
                sendJson("POST", "/v1/vocabulary", JSONObject().put("term", lines.single()), DEFAULT_TIMEOUT_MS)
            } else {
                sendJson("POST", "/v1/vocabulary/batch", JSONObject().put("terms", JSONArray(lines)), DEFAULT_TIMEOUT_MS)
            }
        }
    }

    override suspend fun changeTerm(id: String, term: String) {
        decodeResponse {
            sendJson("PUT", "/v1/vocabulary/$id", JSONObject().put("term", term), DEFAULT_TIMEOUT_MS)
        }
    }

    override suspend fun deleteTerm(id: String) {
        call("DELETE", "/v1/vocabulary/$id", DEFAULT_TIMEOUT_MS) { readBody() }
    }

    override suspend fun deleteHistory(id: String) {
        call("DELETE", "/v1/history/$id", DEFAULT_TIMEOUT_MS) { readBody() }
    }

    /**
     * The backend deletes one entry at a time. It lists the older version of an entry that was tried
     * again only once the newer one is gone, so this goes on until the list is empty.
     */
    override suspend fun clearHistory() {
        while (true) {
            val entries = history(CLEAR_PAGE_SIZE, 0).items
            if (entries.isEmpty()) return
            for (entry in entries) {
                try {
                    deleteHistory(entry.id)
                } catch (error: ApiException) {
                    // Deleted from another device in the meantime.
                    if (error.code != "history_not_found") throw error
                }
            }
        }
    }

    override suspend fun reportDelivery(id: String, outcome: DeliveryOutcome, written: String?) {
        decodeResponse {
            sendJson("PUT", "/v1/history/$id/delivery", JSONObject().put("status", outcome.wire), DEFAULT_TIMEOUT_MS)
        }
    }

    override suspend fun dictate(
        audio: PcmBuffer,
        onPreview: (text: String, paused: Boolean) -> Unit,
        request: () -> DictationRequest,
    ): DictationResult {
        val boundary = "kylian-${UUID.randomUUID()}"
        val body = call("POST", "/v1/dictate", TRANSCRIPTION_TIMEOUT_MS) {
            doOutput = true
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setChunkedStreamingMode(AudioFormat.SLICE_BYTES)
            // Closing writes the final HTTP chunk. On interruption let call() disconnect instead.
            val out = outputStream
            writeDictation(out, boundary, audio, request)
            out.close()
            readBody()
        }
        return decodeResponse { DictationResult.parse(JSONObject(body)) }
    }

    private fun writeDictation(out: OutputStream, boundary: String, audio: PcmBuffer, request: () -> DictationRequest) {
        fun field(name: String, value: String) =
            out.write("\r\n--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value".toByteArray())

        field("client_metadata", """{"name":"kylian","platform":"android"}""")
        out.write(
            (
                "\r\n--$boundary\r\nContent-Disposition: form-data; name=\"audio\"; filename=\"dictation.wav\"\r\n" +
                    "Content-Type: audio/wav\r\n\r\n"
                ).toByteArray(),
        )
        out.write(AudioFormat.wavHeader(if (audio.isClosed) audio.size else null))
        val chunk = ByteArray(READ_BUFFER_BYTES)
        var offset = 0
        while (true) {
            val count = audio.read(offset, chunk)
            if (count < 0) break
            out.write(chunk, 0, count)
            out.flush()
            offset += count
        }
        val final = request()
        field("mode", final.mode.wire)
        final.language?.let { field("language", it) }
        out.write("\r\n--$boundary--\r\n".toByteArray())
    }

    private suspend fun get(path: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS): JSONObject =
        JSONObject(call("GET", path, timeoutMs) { readBody() })

    private suspend fun sendJson(method: String, path: String, json: JSONObject, timeoutMs: Int): JSONObject =
        JSONObject(
            call(method, path, timeoutMs) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.use { it.write(json.toString().toByteArray()) }
                readBody()
            },
        )

    /** Runs one blocking exchange, closing the socket at once if the coroutine is cancelled. */
    @OptIn(DelicateCoroutinesApi::class) // ATOMIC guarantees the connection is always closed.
    private suspend fun <T> call(
        method: String,
        path: String,
        readTimeoutMs: Int,
        exchange: HttpURLConnection.() -> T,
    ): T = coroutineScope {
        val base = serverUrl ?: throw UnreachableException()
        val connection = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            useCaches = false
            // Following a redirect could send speech to a server the user never chose.
            instanceFollowRedirects = false
        }
        // Blocking socket calls ignore cancellation, so closing the connection is what stops them.
        val closer = launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            try {
                awaitCancellation()
            } finally {
                connection.disconnect()
            }
        }
        try {
            runInterruptible(Dispatchers.IO) { connection.exchange() }
        } catch (error: Exception) {
            // Closing the connection to cancel can surface as any exception, not just I/O errors.
            currentCoroutineContext().ensureActive()
            throw if (error is IOException) UnreachableException(error) else error
        } finally {
            closer.cancel()
        }
    }

    private fun HttpURLConnection.readBody(): String {
        val status = responseCode
        if (status in 200..299) return inputStream.use { it.readBytes().decodeToString() }
        val body = errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
        val error = try {
            JSONObject(body).getJSONObject("error")
        } catch (_: JSONException) {
            throw if (status == HttpURLConnection.HTTP_NOT_FOUND) UnsupportedException() else UnreachableException()
        }
        throw ApiException(error.optString("code"), error.optString("message"))
    }

    private inline fun <T> decodeResponse(decode: () -> T): T = try {
        decode()
    } catch (error: JSONException) {
        throw UnreachableException(error)
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val HEALTH_TIMEOUT_MS = 5_000
        const val DEFAULT_TIMEOUT_MS = 15_000
        const val TRANSCRIPTION_TIMEOUT_MS = 300_000
        const val COMPOSE_TIMEOUT_MS = 60_000
        const val READ_BUFFER_BYTES = 32_000

        /** The most the backend lists at once. */
        const val CLEAR_PAGE_SIZE = 100
    }
}
