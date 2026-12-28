package com.kylian.dictation.api

import com.kylian.dictation.audio.PcmBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

/** Talks to a real socket, because streaming and cancellation only mean something on one. */
class KylianApiTest {
    private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
    private val api = KylianApi("http://127.0.0.1:${server.localPort}/prefix")
    private val standard = DictationRequest(DictationMode.STANDARD, "en")

    @After
    fun closeServer() = server.close()

    @Test
    fun uploadsSpeechWhileItIsStillBeingRecorded() = runBlocking {
        val audio = PcmBuffer().apply { append(ByteArray(CHUNK) { 1 }, CHUNK) }
        var request = standard
        val result = async(Dispatchers.IO) { api.dictate(audio) { request } }
        withTimeout(TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                server.accept().use { socket ->
                    val head = socket.getInputStream().readUntil("\r\n\r\n")
                    assertTrue(head, head.startsWith("POST /prefix/v1/dictate HTTP/1.1"))
                    // The first audio arrives although the recording has not ended.
                    socket.getInputStream().readUntil("\u0001\u0001\u0001\u0001")
                    assertFalse(audio.isClosed)

                    // The user picks AI Compose while already speaking.
                    request = standard.copy(mode = DictationMode.AI_COMPOSE)
                    audio.append(ByteArray(CHUNK) { 2 }, CHUNK)
                    audio.close()
                    val rest = socket.getInputStream().readUntil("0\r\n\r\n")
                    assertTrue(rest.contains("\u0002\u0002"))
                    assertTrue(rest.contains("name=\"mode\"\r\n\r\nai_compose\r\n--"))
                    assertTrue(rest.contains("name=\"language\"\r\n\r\nen\r\n--"))
                    assertFalse(rest.contains("name=\"profile\""))
                    socket.answer(200, DICTATION_JSON)
                }
            }
            assertEquals("hello there", result.await().finalText)
        }
    }

    @Test
    fun neitherModeSendsAProfile() = runBlocking {
        for (mode in DictationMode.entries) {
            val audio = PcmBuffer().apply {
                append(ByteArray(CHUNK), CHUNK)
                close()
            }
            val result = async(Dispatchers.IO) { api.dictate(audio) { DictationRequest(mode, "en") } }
            withTimeout(TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    server.accept().use { socket ->
                        socket.getInputStream().readUntil("\r\n\r\n")
                        val body = socket.getInputStream().readUntil("0\r\n\r\n")
                        assertTrue(body.contains("name=\"mode\"\r\n\r\n${mode.wire}\r\n--"))
                        assertTrue(body.contains("name=\"language\"\r\n\r\nen\r\n--"))
                        assertFalse(body.contains("name=\"profile\""))
                        socket.answer(200, DICTATION_JSON)
                    }
                }
                assertEquals("hello there", result.await().finalText)
            }
        }
    }

    @Test
    fun cancellingClosesTheUploadAtOnce() = runBlocking {
        val audio = PcmBuffer().apply { append(ByteArray(CHUNK), CHUNK) }
        val upload = launch(Dispatchers.IO) { api.dictate(audio) { standard } }
        withTimeout(TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.getInputStream().readUntil("\r\n\r\n")
                    upload.cancelAndJoin()
                    // The stream ends without the closing boundary, so the backend discards it.
                    assertFalse(socket.getInputStream().readBytes().decodeToString().endsWith("0\r\n\r\n"))
                }
            }
        }
    }

    @Test
    fun surfacesTheBackendsOwnErrorCode() {
        val error = assertThrows(ApiException::class.java) {
            respondTo(422, """{"error":{"code":"no_speech_detected","message":"No speech"}}""") { api.health() }
        }
        assertEquals("no_speech_detected", error.code)
    }

    @Test
    fun treatsAnotherWebServerAsUnreachable() {
        assertThrows(UnreachableException::class.java) { respondTo(200, "<html>Router login</html>") { api.health() } }
        assertThrows(UnreachableException::class.java) { respondTo(200, "{}") { api.health() } }
        assertThrows(UnreachableException::class.java) { respondTo(302, "") { api.health() } }
    }

    @Test
    fun recognisesABackendWithoutADictionary() {
        assertThrows(UnsupportedException::class.java) { respondTo(404, "") { api.vocabulary() } }
        assertThrows(UnreachableException::class.java) { respondTo(200, "<html>") { api.addTerms("Kylian") } }
        val error = assertThrows(ApiException::class.java) {
            respondTo(404, """{"error":{"code":"vocabulary_not_found","message":"Gone"}}""") { api.deleteTerm("1") }
        }
        assertEquals("vocabulary_not_found", error.code)
    }

    @Test
    fun composesOnTheServerWithUtf8Text() = runBlocking {
        val prompt = "Write a note about café and mañana"
        val result = async(Dispatchers.IO) { api.compose(prompt) }
        withTimeout(TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val head = input.readUntil("\r\n\r\n")
                    assertTrue(head, head.startsWith("POST /prefix/v1/compose HTTP/1.1"))
                    val body = input.readJsonBody(head)
                    val json = JSONObject(body)
                    assertEquals(listOf("text"), json.keys().asSequence().toList())
                    assertEquals(prompt, json.getString("text"))
                    socket.answer(200, """{"text":"Note about café and mañana."}""")
                }
            }
            assertEquals("Note about café and mañana.", result.await())
        }
    }

    @Test
    fun surfacesComposeErrorsAndUnsupportedBackends() {
        val disabled = assertThrows(ApiException::class.java) {
            respondTo(422, """{"error":{"code":"ai_engine_disabled","message":"AI is off"}}""") {
                api.compose("Write a note")
            }
        }
        assertEquals("ai_engine_disabled", disabled.code)
        assertThrows(UnsupportedException::class.java) {
            respondTo(404, "") { api.compose("Write a note") }
        }
    }

    @Test
    fun cancellingComposeClosesTheConnectionAtOnce() = runBlocking {
        val call = launch(Dispatchers.IO) { api.compose("Write a note") }
        withTimeout(TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val head = input.readUntil("\r\n\r\n")
                    input.readJsonBody(head)
                    call.cancelAndJoin()
                    // The server sees EOF right away instead of waiting for readTimeout.
                    assertEquals(-1, input.read())
                }
            }
        }
    }

    @Test
    fun healthDistinguishesWritingFromFullRemoteCompose() {
        val writerOnly = Health(mapOf("ollama" to "ready"))
        assertTrue(writerOnly.canWrite)
        assertFalse(writerOnly.canCompose)
    }

    @Test
    fun clearingDeletesEveryPageAndOlderVersions() = runBlocking {
        // More than one page. Entry 7 was tried again once, and entry 9 is deleted by someone else.
        val entries = (1..150).associateWith { if (it == 7) 2 else 1 }.toMutableMap()
        serveHistory(entries, goneOnDelete = 9) { withTimeout(TIMEOUT_MS) { api.clearHistory() } }
        assertEquals(emptyMap<Int, Int>(), entries)
    }

    @Test
    fun clearingStopsAtAnErrorInsteadOfTryingForever() {
        val entries = mutableMapOf(1 to 1, 2 to 1)
        val error = assertThrows(ApiException::class.java) {
            runBlocking { serveHistory(entries, failOnDelete = 2) { withTimeout(TIMEOUT_MS) { api.clearHistory() } } }
        }
        assertEquals("history_failed", error.code)
        assertEquals(setOf(2), entries.keys)
    }

    /** A backend that keeps [entries], given as ID to number of versions. */
    private suspend fun serveHistory(
        entries: MutableMap<Int, Int>,
        goneOnDelete: Int? = null,
        failOnDelete: Int? = null,
        call: suspend () -> Unit,
    ) = coroutineScope {
        fun answer(request: String): Pair<Int, String> {
            if (request.startsWith("GET /prefix/v1/history?limit=100&offset=0 ")) {
                val items = entries.keys.take(100).joinToString(",") {
                    """{"id":"$it","created_at":"2026-01-01T00:00:00Z","text_preview":"Hello"}"""
                }
                return 200 to """{"items":[$items],"total":${entries.size}}"""
            }
            val id = Regex("^DELETE /prefix/v1/history/(\\d+) ").find(request)!!.groupValues[1].toInt()
            if (id == failOnDelete) return 500 to """{"error":{"code":"history_failed","message":"Failed"}}"""
            val versions = entries.remove(id)
            if (id == goneOnDelete || versions == null) {
                return 404 to """{"error":{"code":"history_not_found","message":"Gone"}}"""
            }
            if (versions > 1) entries[id] = versions - 1
            return 204 to ""
        }
        val serving = launch(Dispatchers.IO) {
            while (isActive) {
                val socket = try {
                    server.accept()
                } catch (_: SocketException) {
                    break
                }
                socket.use {
                    val (status, body) = answer(it.getInputStream().readUntil("\r\n\r\n"))
                    it.answer(status, body)
                }
            }
        }
        try {
            call()
        } finally {
            server.close()
            serving.cancelAndJoin()
        }
    }

    private fun respondTo(status: Int, body: String, call: suspend () -> Unit) = runBlocking {
        val serving = launch(Dispatchers.IO) {
            server.accept().use {
                it.getInputStream().readUntil("\r\n\r\n")
                it.answer(status, body)
            }
        }
        try {
            withTimeout(TIMEOUT_MS) { call() }
        } finally {
            serving.cancelAndJoin()
        }
    }

    private fun Socket.answer(status: Int, body: String) = getOutputStream().run {
        val bytes = body.toByteArray()
        write(
            "HTTP/1.1 $status Status\r\nLocation: /elsewhere\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                .toByteArray() + bytes,
        )
        flush()
    }

    private fun InputStream.readJsonBody(head: String): String {
        val length = Regex("(?im)^Content-Length:\\s*(\\d+)\\r?$").find(head)!!.groupValues[1].toInt()
        val bytes = readNBytes(length)
        assertEquals(length, bytes.size)
        return bytes.decodeToString()
    }

    private fun InputStream.readUntil(marker: String): String {
        val seen = StringBuilder()
        while (!seen.endsWith(marker)) {
            val byte = read()
            check(byte >= 0) { "Connection ended before the expected data. Got: $seen" }
            seen.append(byte.toChar())
        }
        return seen.toString()
    }

    private companion object {
        const val CHUNK = 6_400
        const val TIMEOUT_MS = 10_000L
        const val DICTATION_JSON =
            """{"id":"1","final_text":"hello there","compose_status":null}"""
    }
}
