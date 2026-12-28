package com.kylian.dictation.writer

import android.app.Service
import android.content.Intent
import android.os.DeadObjectException
import android.os.RemoteException
import android.util.Log
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * How many tokens there is room for: the instructions, the request, and the answer. Every word takes
 * longer when there is more room, and changing it takes seconds, so only a request of a minute and a
 * half or more gets a lot. A token is three to four bytes in any language, but not as many characters.
 */
private enum class Size(val tokens: Int, val requestBytes: Int, val answerChars: Int) {
    SHORT(2_048, 1_700, 2_500),
    LONG(4_096, 8_000, 5_000),
}

private enum class Task(val instructions: String) {
    COMPOSE(WriterPrompt.INSTRUCTIONS),
    CLEANUP(CleanupPrompt.INSTRUCTIONS),
}

/**
 * Runs the language model, in a process of its own. If the model crashes or Android wants its memory
 * back, only this process ends: the keyboard keeps running and still has the words that were spoken.
 *
 * It keeps and logs nothing of what it reads and writes.
 */
class WriterService : Service() {
    private class Job(val task: Task, val request: String, val callback: IWriterCallback) {
        private val bytes = request.toByteArray().size
        val size = if (bytes <= Size.SHORT.requestBytes) Size.SHORT else Size.LONG
        val isTooLong = bytes > size.requestBytes

        @Volatile var cancelled = false
    }

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "kylian-writer") }

    // Only used on the worker.
    private var model: NativeModel? = null
    private val writers = mutableMapOf<Task, NativeWriter>()
    private var modelSize = Size.SHORT

    @Volatile private var job: Job? = null

    /** The keyboard starts with plain dictation. Whoever picks AI Compose must not wait for that. */
    @Volatile private var composeWaits = false

    private val binder = object : IWriter.Stub() {
        override fun prepare() {
            composeWaits = true
            worker.execute { prepareQuietly(Task.COMPOSE) }
        }

        override fun prepareCleanup(callback: IWriterCallback) = worker.execute {
            val isReady = prepareQuietly(Task.CLEANUP)
            callback.tell { onDone(if (isReady) "" else null) }
        }

        override fun write(request: String, callback: IWriterCallback) = start(Job(Task.COMPOSE, request, callback))
        override fun cleanUp(passage: String, callback: IWriterCallback) = start(Job(Task.CLEANUP, passage, callback))

        private fun start(next: Job) {
            cancel()
            job = next
            worker.execute { run(next) }
        }

        override fun cancel() {
            job?.cancelled = true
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
    private fun prepareQuietly(task: Task): Boolean = try {
        if (modelSize != Size.SHORT) unload()
        writer(task, Size.SHORT) != null
    } catch (error: Exception) {
        Log.e(TAG, "Couldn't load the model: ${error.javaClass.simpleName}")
        unload()
        false
    }

    private fun run(job: Job) {
        if (job.cancelled) return
        val text = try {
            when (job.task) {
                Task.COMPOSE -> write(job)
                Task.CLEANUP -> cleanUp(job)
            }
        } catch (error: Exception) {
            // Its message can quote the request.
            Log.e(TAG, "Couldn't write: ${error.javaClass.simpleName}")
            unload()
            null
        }
        if (!job.cancelled) job.callback.tell { onDone(text) }
    }

    private fun write(job: Job): String? {
        if (job.isTooLong) return null
        val model = writer(job.task, job.size) ?: return null
        val spoken = languageOf(job.request)
        val request = WriterPrompt.namingLanguage(job.request, spoken)
        var answer = model.answer(job, WriterPrompt.turn(request)) ?: return null
        WriterPrompt.askingAgain(answer, job.request, spoken)?.let { again ->
            answer = model.answer(job, WriterPrompt.turn(request, answer, again)) ?: answer
        }
        return WriterPrompt.withoutBlanks(answer, job.request).ifEmpty { null }
    }

    private fun cleanUp(job: Job): String? {
        // Minutes without a period. Making room for that would take longer than anyone waits.
        if (job.size != Size.SHORT) return null
        val writer = writer(job.task, job.size) ?: return null
        writer.startOver()
        for (part in WriterPrompt.parts(CleanupPrompt.turn(job.request, languageOf(job.request)), READ_CHARS)) {
            if (job.cancelled) return null
            writer.read(part)
        }
        if (job.cancelled) return null
        // Cleaned up text is hardly ever longer. More of it means that the model has lost its way.
        val longest = job.request.length * 3 / 2 + 20
        return writer.write { !job.cancelled && it.length <= longest }
    }

    /**
     * Returns null for an answer that was cut off. Text that stops halfway, or goes round in circles, is
     * worse than the user's own words.
     */
    private fun NativeWriter.answer(job: Job, turn: String): String? {
        startOver()
        for (part in WriterPrompt.parts(turn, READ_CHARS)) {
            if (job.cancelled) return null
            read(part)
        }
        if (job.cancelled) return null
        var shown = ""
        return write { answer ->
            val settled = WriterPrompt.settledPart(answer, job.request)
            if (settled != shown && !job.cancelled) {
                shown = settled
                job.callback.tell { onText(settled) }
            }
            !job.cancelled && answer.length <= job.size.answerChars
        }
    }

    private fun IWriterCallback.tell(message: IWriterCallback.() -> Unit) {
        try {
            message()
        } catch (_: DeadObjectException) {
        } catch (error: RemoteException) {
            Log.e(TAG, "Couldn't deliver the text", error)
        }
    }

    /** More room than needed is slower, but not as slow as loading the model again. */
    private fun writer(task: Task, size: Size): NativeWriter? {
        if (task == Task.COMPOSE) composeWaits = false
        if (modelSize < size) unload()
        val loaded = model ?: NativeModel(
            file = WriterFiles.model(this),
            cache = WriterFiles.cache(this).apply(File::mkdirs),
            tokens = size.tokens,
            threads = THREADS,
        ).also {
            model = it
            modelSize = size
        }
        val instructions = WriterPrompt.parts(task.instructions, READ_CHARS)
        return writers[task] ?: loaded.writer(instructions) { task == Task.COMPOSE || !composeWaits }?.also { writers[task] = it }
    }

    private fun unload() {
        writers.clear()
        model?.close()
        model = null
        modelSize = Size.SHORT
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

        /** The model reads two or three steps of this before it can be cancelled. Smaller parts fill steps badly. */
        const val READ_CHARS = 1_000

        /** How certain Android must be of the language. */
        const val SURE = 0.7f
    }
}
