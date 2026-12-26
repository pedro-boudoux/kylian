package com.kylian.dictation.writer

import android.app.Service
import android.content.Intent
import android.os.DeadObjectException
import android.os.RemoteException
import android.util.Log
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.File
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * How many tokens there is room for: the instructions, the request, and the answer. Every word takes
 * longer when there is more room, so only a request of a minute or more gets a lot.
 */
private enum class Size(val tokens: Int, val requestChars: Int, val answerChars: Int) {
    SHORT(2_048, 1_200, 2_500),
    LONG(4_096, 6_000, 5_000),
}

/**
 * Runs the language model, in a process of its own. If the model crashes or Android wants its memory
 * back, only this process ends: the keyboard keeps running and still has the words that were spoken.
 *
 * It keeps and logs nothing of what it reads and writes.
 */
class WriterService : Service() {
    private class Job(val request: String, val callback: IWriterCallback) {
        val size = if (request.length <= Size.SHORT.requestChars) Size.SHORT else Size.LONG

        @Volatile var cancelled = false
    }

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "kylian-writer") }

    // Only used on the worker.
    private var engine: Engine? = null
    private var engineSize = Size.SHORT

    /** Has read the instructions and is waiting for a request. Every request needs a new one. */
    private var prepared: Conversation? = null

    @Volatile private var job: Job? = null
    @Volatile private var writing: Conversation? = null

    private val binder = object : IWriter.Stub() {
        override fun prepare() = worker.execute(::prepareQuietly)

        override fun write(request: String, callback: IWriterCallback) {
            cancel()
            val next = Job(request, callback)
            job = next
            worker.execute { run(next) }
        }

        override fun cancel() {
            job?.cancelled = true
            writing?.cancelProcess()
        }
    }

    override fun onBind(intent: Intent) = binder

    override fun onDestroy() {
        binder.cancel()
        worker.execute(::unload)
        worker.shutdown()
        super.onDestroy()
    }

    /** Problems show up again when there is something to write. */
    private fun prepareQuietly() {
        try {
            prepareConversation()
        } catch (error: Exception) {
            Log.e(TAG, "Couldn't load the model: ${error.javaClass.simpleName}")
        }
    }

    private fun run(job: Job) {
        if (job.cancelled) return
        val text = try {
            write(job)
        } catch (error: Exception) {
            // Its message can quote the request.
            if (!job.cancelled) Log.e(TAG, "Couldn't write: ${error.javaClass.simpleName}")
            null
        }
        if (job.cancelled) return
        try {
            job.callback.onDone(text)
        } catch (_: DeadObjectException) {
        } catch (error: RemoteException) {
            Log.e(TAG, "Couldn't deliver the text", error)
        }
        // Whoever writes one message often writes another, and that one can then start right away.
        if (this.job === job) prepareQuietly()
    }

    private fun write(job: Job): String? {
        if (job.request.length > job.size.requestChars) return null
        val conversation = prepareConversation(job.size)
        if (job.cancelled) return null
        prepared = null
        return conversation.use {
            writing = it
            try {
                if (job.cancelled) return null
                val spoken = languageOf(job.request)
                val limit = job.size.answerChars
                var answer = it.ask(WriterPrompt.namingLanguage(job.request, spoken), limit) ?: return null
                WriterPrompt.askingAgain(answer, job.request, spoken)?.let { again ->
                    answer = it.ask(again, limit) ?: answer
                }
                WriterPrompt.withoutBlanks(answer, job.request).ifEmpty { null }
            } finally {
                writing = null
            }
        }
    }

    /**
     * Returns null for an answer of more than [limit] characters. Text that stops halfway, or goes round in circles, is
     * worse than the user's own words, and the runtime does not tell it apart from a finished answer.
     */
    private fun Conversation.ask(message: String, limit: Int): String? {
        val answer = StringBuilder()
        val finished = CompletableFuture<Unit>()
        sendMessageStream(
            message,
            object : MessageCallback {
                override fun onMessage(message: Message) {
                    answer.append(message)
                    if (answer.length > limit) cancelProcess()
                }

                override fun onDone() {
                    finished.complete(Unit)
                }

                override fun onError(throwable: Throwable) {
                    finished.completeExceptionally(throwable)
                }
            },
        )
        try {
            finished.get()
        } catch (error: ExecutionException) {
            if (answer.length <= limit) throw error
        }
        return answer.toString().takeIf { it.length <= limit }
    }

    private fun prepareConversation(size: Size = Size.SHORT): Conversation {
        if (engineSize != size) unload()
        return prepared ?: createConversation(size).also { prepared = it }
    }

    private fun createConversation(size: Size) = loadedEngine(size).createConversation(
        ConversationConfig(
            systemInstruction = Contents.of(WriterPrompt.INSTRUCTIONS),
            initialMessages = WriterPrompt.EXAMPLES.flatMap { (request, answer) ->
                listOf(Message.user(request), Message.model(answer))
            },
            // Always the likeliest words, so the same request gives the same text.
            samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 1.0),
            // Not Conversation.clone(): with speculative decoding, 0.21.0 leaks memory and sometimes
            // fails (google-ai-edge/LiteRT-LM#4641).
            prefillPrefaceOnInit = true,
            thinkingConfig = ThinkingConfig(enableThinking = false),
        ),
    )

    private fun loadedEngine(size: Size): Engine = engine ?: Engine(
        EngineConfig(
            modelPath = WriterFiles.model(this).path,
            // On a Pixel 6 Pro, the graphics chip was no faster and took half a minute to set up.
            backend = Backend.CPU(THREADS),
            maxNumTokens = size.tokens,
            cacheDir = WriterFiles.cache(this).apply(File::mkdirs).path,
            speculativeDecodingConfig = SpeculativeDecodingConfig(SpeculativeDecodingMode.ON),
        ),
    ).also {
        it.initialize()
        engine = it
        engineSize = size
    }

    private fun unload() {
        prepared?.close()
        prepared = null
        engine?.close()
        engine = null
    }

    /** Recognized on the phone by Android itself, or null when it is not sure. */
    private fun languageOf(text: String): Locale? = try {
        val found = getSystemService(TextClassificationManager::class.java).textClassifier
            .detectLanguage(TextLanguage.Request.Builder(text).build())
        if (found.localeHypothesisCount == 0) {
            null
        } else {
            found.getLocale(0).takeIf { found.getConfidenceScore(it) > SURE }?.toLocale()
        }
    } catch (error: RuntimeException) {
        Log.w(TAG, "No language detection: ${error.javaClass.simpleName}")
        null
    }

    private companion object {
        const val TAG = "KylianWriter"

        /** Four is quicker than two, and leaves the small cores to the keyboard. */
        const val THREADS = 4

        /** How certain Android must be of the language. */
        const val SURE = 0.7f
    }
}
