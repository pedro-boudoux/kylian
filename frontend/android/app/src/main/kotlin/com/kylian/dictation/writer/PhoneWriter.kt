package com.kylian.dictation.writer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.PowerManager
import android.os.RemoteException
import android.os.SystemClock
import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.Writer
import com.kylian.dictation.cleanup.CleanupModel
import com.kylian.dictation.local.readAhead
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Writes and cleans up on this phone, by way of [WriterService]. The connection keeps the model loaded, so
 * it ends a while after the last request.
 *
 * Every function must be called on [scope]'s thread (the main thread in the app).
 */
class PhoneWriter(private val context: Context, private val scope: CoroutineScope) : Writer, CleanupModel {

    private inner class Connection : ServiceConnection {
        val service = CompletableDeferred<IWriter>()

        /** For the latest request. Completed with the text, or with null when the service did not write. */
        var answer: CompletableDeferred<String?>? = null

        /** Completed when the model can clean up, or with null when it cannot. */
        var cleanupReady: CompletableDeferred<String?>? = null

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service.complete(IWriter.Stub.asInterface(binder))
        }

        override fun onServiceDisconnected(name: ComponentName) = lost()
        override fun onBindingDied(name: ComponentName) = lost()
        override fun onNullBinding(name: ComponentName) = lost()

        /** Android would start the service again, but the model and the request are gone. */
        private fun lost() = end(this)
    }

    private var connection: Connection? = null
    private var idleTimer: Job? = null

    override val writesAhead get() = !context.getSystemService(PowerManager::class.java).isPowerSaveMode

    /** Loads the model while the user is still talking. Problems show up when it has to write. */
    override suspend fun canWrite(): Boolean {
        try {
            connect().service.await().prepare()
        } catch (_: RemoteException) {
        } catch (_: ApiException) {
        } finally {
            endWhenIdle()
        }
        return true
    }

    override suspend fun prepareCleanup() {
        val current = connect()
        try {
            val service = current.service.await()
            // Null can also mean that it made way for AI Compose, so ask again.
            val ready = current.cleanupReady?.takeUnless { it.isCompleted && it.await() == null } ?: CompletableDeferred<String?>().also {
                service.prepareCleanup(callback(it) {})
                current.cleanupReady = it
            }
            if (ready.await() == null) throw ApiException("cleanup_failed", "The model on this phone didn't load")
        } catch (_: RemoteException) {
            throw ApiException("cleanup_failed", "The model on this phone stopped")
        } finally {
            endWhenIdle()
        }
    }

    override suspend fun cleanUp(passage: String) = ask({}) { cleanUp(passage, it) }

    override suspend fun compose(request: String, onText: (String) -> Unit) = ask(onText) { write(request, it) }

    private fun callback(answer: CompletableDeferred<String?>, onText: (String) -> Unit) = object : IWriterCallback.Stub() {
        override fun onText(text: String) {
            scope.launch { if (answer.isActive) onText.invoke(text) }
        }

        override fun onDone(text: String?) {
            answer.complete(text)
        }
    }

    private suspend fun ask(onText: (String) -> Unit, send: IWriter.(IWriterCallback) -> Unit): String {
        idleTimer?.cancel()
        val current = connect()
        val answer = CompletableDeferred<String?>()
        var service: IWriter? = null
        try {
            current.answer = answer
            service = current.service.await()
            service.send(callback(answer, onText))
            return answer.await() ?: throw ApiException("compose_failed", "The model on this phone wrote nothing")
        } catch (_: RemoteException) {
            throw ApiException("compose_failed", "The model on this phone stopped")
        } finally {
            // Another request may have taken over by now, and that one must not be cancelled.
            if (current.answer === answer) {
                current.answer = null
                if (!answer.isCompleted) {
                    try {
                        service?.cancel()
                    } catch (_: RemoteException) {
                    }
                }
                endWhenIdle()
            }
        }
    }

    /** Frees the memory now, unless the model is writing. */
    fun release() {
        connection?.takeIf { it.answer == null }?.let(::end)
    }

    private fun connect(): Connection = connection ?: Connection().also {
        connection = it
        val started = context.bindService(
            Intent(context, WriterService::class.java),
            it,
            Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
        )
        // The process for the model takes half a second to start. This is done by then.
        if (started) scope.launch(Dispatchers.IO) { WriterFiles.model(context).readAhead(START_BYTES) } else end(it)
    }

    private fun end(ended: Connection) {
        if (connection === ended) {
            connection = null
            idleTimer?.cancel()
        }
        ended.service.completeExceptionally(ApiException("compose_failed", "The model on this phone stopped"))
        ended.answer?.complete(null)
        ended.cleanupReady?.complete(null)
        try {
            context.unbindService(ended)
        } catch (_: IllegalArgumentException) {
            // It was already unbound.
        }
    }

    private fun endWhenIdle() {
        idleTimer?.cancel()
        idleTimer = scope.launch {
            do {
                val due = SystemClock.elapsedRealtime() + IDLE_MS
                delay(IDLE_MS)
                // Late means that Android had paused the app, and woke it because the user is back.
            } while (SystemClock.elapsedRealtime() > due + LATE_MS)
            release()
        }
    }

    private companion object {
        const val IDLE_MS = 15L * 60 * 1_000
        const val LATE_MS = 5_000L

        /**
         * The model reads this much from the start of its file, and then only a few words here and there. Its
         * cache is much larger, and reading that too would keep the storage busy while Parakeet loads.
         */
        const val START_BYTES = 176L shl 20
    }
}
