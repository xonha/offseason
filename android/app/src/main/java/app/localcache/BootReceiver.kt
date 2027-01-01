package app.localcache

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Brings the server up with the TV. The drive may still be mounting; the service copes. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val start = BootRules.startAtBoot(
            storageConfigured = Prefs.cacheDirPath(context) != null,
            startWithTv = Prefs.startWithTv(context),
            stoppedByUser = Prefs.stoppedByUser(context),
        )
        if (!start) return
        runCatching { CacheForegroundService.start(context) }
            .onFailure { Log.e("BootReceiver", "could not start the server", it) }
    }
}
