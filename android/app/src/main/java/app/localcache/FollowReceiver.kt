package app.localcache

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.localcache.server.ServerManager
import app.localcache.storage.Follows
import kotlin.concurrent.thread

/** The alarm for followed series: look for new episodes and retry those without a source. */
class FollowReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs.stoppedByUser(context)) return
        if (!ServerManager.isRunning() && Prefs.cacheDirPath(context) != null) {
            // Android 12 and later may refuse this from an alarm to an app targeting 31+.
            // What gets queued is saved, and downloads the next time the server starts.
            runCatching { CacheForegroundService.start(context) }
                .onFailure { Log.w(TAG, "cannot start the server from the background: ${it.message}") }
        }
        val pending = goAsync()
        thread(name = "follow-alarm") {
            try {
                Follows.check(context.applicationContext)
                // Time for the service to see the work and take its own locks.
                Thread.sleep(SETTLE_MS)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "FollowReceiver"
        const val SETTLE_MS = 8_000L
    }
}
