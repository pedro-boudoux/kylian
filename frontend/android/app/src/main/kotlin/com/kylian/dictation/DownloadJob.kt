package com.kylian.dictation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import com.kylian.dictation.local.DownloadableModel
import com.kylian.dictation.local.ModelDownloadState
import com.kylian.dictation.local.ModelManager
import com.kylian.dictation.local.WriterModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Keeps a model download going when the user leaves Kylian. Android otherwise freezes the app within
 * seconds. The downloading itself is up to [ModelManager].
 */
class DownloadJob : JobService() {
    private val app get() = application as KylianApp
    private val watching = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val (model, manager) = app.downloads.getOrNull(params.jobId) ?: return false
        setNotification(params, params.jobId, notification(), JOB_END_NOTIFICATION_POLICY_REMOVE)
        // Does nothing if it is already running, and carries on where it stopped after an interruption.
        manager.startDownload(model)
        watching[params.jobId] = app.scope.launch {
            manager.downloadState.first { it !is ModelDownloadState.Downloading && it !is ModelDownloadState.Verifying }
            // The first start of the writing model takes twice as long, so get that over with now.
            if (model == WriterModel) app.prepareWriter()
            jobFinished(params, false)
        }
        return true
    }

    /** Returns true to be started again when the network is back. */
    override fun onStopJob(params: JobParameters): Boolean {
        watching.remove(params.jobId)?.cancel()
        app.downloads.getOrNull(params.jobId)?.manager?.cancelDownload()
        return params.stopReason != JobParameters.STOP_REASON_USER
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.download_channel), NotificationManager.IMPORTANCE_LOW),
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.download_notification))
            .setOngoing(true)
            .build()
    }

    /** One of the models that can be downloaded. Its place in the app's list is the number of its job. */
    data class Download(val model: DownloadableModel, val manager: ModelManager)

    companion object {
        private const val CHANNEL = "downloads"

        /** Must be called while Kylian is on the screen. */
        fun start(app: KylianApp, model: DownloadableModel) {
            val id = app.downloads.indexOfFirst { it.model == model }
            app.downloads[id].manager.startDownload(model)
            app.getSystemService(JobScheduler::class.java).schedule(
                JobInfo.Builder(id, ComponentName(app, DownloadJob::class.java))
                    .setUserInitiated(true)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setEstimatedNetworkBytes(model.sizeBytes, 0)
                    .build(),
            )
        }

        /** Stops whatever [manager] is downloading. */
        fun cancel(app: KylianApp, manager: ModelManager) {
            val jobs = app.getSystemService(JobScheduler::class.java)
            app.downloads.forEachIndexed { id, download -> if (download.manager === manager) jobs.cancel(id) }
            manager.cancelDownload()
        }
    }
}
