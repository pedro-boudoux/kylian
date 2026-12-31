package com.kylian.dictation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.launch

/**
 * Android ends Kylian to update it. This gets it ready again right away, so that the next dictation does not
 * have to wait for that.
 */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as KylianApp
        // Android pauses the process soon after this is finished.
        val pending = goAsync()
        app.scope.launch {
            try {
                app.prepareWriter()
            } finally {
                pending.finish()
            }
        }
    }
}
