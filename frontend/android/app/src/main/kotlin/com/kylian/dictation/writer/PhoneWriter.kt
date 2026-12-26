package com.kylian.dictation.writer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.Writer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Writes on this phone, by way of [WriterService]. The connection keeps the model in memory, so it ends
 * a few minutes after the last request.
 *
 * Every function must be called on [scope]'s thread (the main thread in the app).
 */
class PhoneWriter(private val context: Context, private val scope: CoroutineScope) : Writer {

    private inner class Connection : ServiceConnection {
        val service = CompletableDeferred<IWriter>()

        /** Completed with the text, or with null when the service cannot or did not write. */
        var answer: CompletableDeferred<String?>? = null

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

    override suspend fun compose(request: String): String {
        idleTimer?.cancel()
        val current = connect()
        val answer = CompletableDeferred<String?>()
        var service: IWriter? = null
        try {
            current.answer = answer
            service = current.service.await()
            service.write(
                request,
                object : IWriterCallback.Stub() {
                    override fun onDone(text: String?) {
                        answer.complete(text)
                    }
                },
            )
            return answer.await() ?: throw ApiException("compose_failed", "The model on this phone wrote nothing")
        } catch (_: RemoteException) {
            throw ApiException("compose_failed", "The model on this phone stopped")
        } finally {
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
        if (!started) end(it)
    }

    private fun end(ended: Connection) {
        if (connection === ended) {
            connection = null
            idleTimer?.cancel()
        }
        ended.service.completeExceptionally(ApiException("compose_failed", "The model on this phone stopped"))
        ended.answer?.complete(null)
        try {
            context.unbindService(ended)
        } catch (_: IllegalArgumentException) {
            // It was already unbound.
        }
    }

    private fun endWhenIdle() {
        idleTimer?.cancel()
        idleTimer = scope.launch {
            delay(IDLE_MS)
            release()
        }
    }

    private companion object {
        const val IDLE_MS = 5L * 60 * 1_000
    }
}
