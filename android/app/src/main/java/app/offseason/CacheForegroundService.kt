package app.offseason

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.offseason.server.ServerManager
import app.offseason.storage.DiskQuota
import app.offseason.storage.DownloadEngine
import app.offseason.storage.Follows
import app.offseason.storage.LocalLibrary
import app.offseason.storage.SeasonQueue
import app.offseason.torrent.TorrentEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * Keeps the process alive while the user is over in Stremio watching.
 *
 * Without this the HTTP server and the USB download both live only in the activity's
 * process, which Android TV freezes as soon as the app leaves the screen — so downloads
 * never finished and nothing was ever written to the drive.
 */
class CacheForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var renewedAt = 0L
    private val driveWatch = DriveWatch()
    private val scope = CoroutineScope(Dispatchers.Main)
    private var notifyJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Offseason",
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        PowerWatch.register(this) { holdLocks() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification("Starting…"),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                },
            )
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            stopSelf()
            return START_NOT_STICKY
        }

        // The activity normally starts the server first; this covers a restart by Android.
        if (!ServerManager.isRunning()) {
            try {
                ServerManager.start(this)
            } catch (e: Exception) {
                Log.e(TAG, "server start failed", e)
            }
        }

        holdLocks()
        startNotificationUpdates()
        return START_STICKY
    }

    private fun startNotificationUpdates() {
        notifyJob?.cancel()
        notifyJob = scope.launch {
            val manager = getSystemService(NotificationManager::class.java)
            while (true) {
                PowerWatch.checkSuspend()
                Follows.checkIfDue(applicationContext)
                holdLocks()
                noticeDrive()
                val port = ServerManager.activePort() ?: Prefs.serverPort(this@CacheForegroundService)
                val season = SeasonQueue.notificationLine()?.let { "$it · " }.orEmpty()
                val text = "$season${DownloadEngine.statusLine()} · port $port"
                runCatching { manager.notify(NOTIFICATION_ID, buildNotification(text)) }
                delay(5_000)
            }
        }
    }

    /** The drive can mount well after the server is up, above all just after boot. */
    private fun noticeDrive() {
        val available = Prefs.cacheDirPath(this)?.let { File(it).isDirectory } == true
        if (!driveWatch.appeared(available)) return
        Log.i(TAG, "cache folder is back, reading the library again")
        scope.launch(Dispatchers.IO) {
            runCatching { LocalLibrary.rehydrate(applicationContext) }
            runCatching { DiskQuota.trim(applicationContext) }
            SeasonQueue.kick()
        }
    }

    /**
     * Holds the CPU and Wi-Fi from before the screen goes off for as long as a download or a
     * season job can progress or a followed episode is about to come out, renewing without a gap
     * (the first wake lock only lasts 8 hours, which a long queue can outlive), and lets both go
     * once there is nothing to wait for.
     */
    private fun holdLocks() {
        val needed = DownloadEngine.isBusy() || SeasonQueue.needsAwake() || Follows.awaitsRelease()
        val wake = wakeLock ?: newWakeLock() ?: return
        val now = SystemClock.elapsedRealtime()
        if (needed) {
            if (!wake.isHeld || now - renewedAt > WAKE_LOCK_RENEW_MS) {
                val renewal = wake.isHeld
                runCatching { wake.acquire(WAKE_LOCK_TIMEOUT_MS) }
                    .onSuccess { Log.i(PowerWatch.TAG, if (renewal) "wake lock renewed" else "wake lock acquired") }
                renewedAt = now
            }
        } else if (wake.isHeld) {
            runCatching { wake.release() }
                .onSuccess { Log.i(PowerWatch.TAG, "wake lock released") }
        }

        val wifi = wifiLock ?: applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Offseason::download")
            ?.also {
                it.setReferenceCounted(false)
                wifiLock = it
            }
            ?: return
        if (needed == wifi.isHeld) return
        runCatching { if (needed) wifi.acquire() else wifi.release() }
            .onSuccess { Log.i(PowerWatch.TAG, if (needed) "wifi lock acquired" else "wifi lock released") }
    }

    private fun buildNotification(text: String) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Offseason running")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_logo)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun newWakeLock(): PowerManager.WakeLock? =
        getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$WAKE_LOCK_TAG::download")
            ?.also {
                it.setReferenceCounted(false)
                wakeLock = it
            }

    override fun onDestroy() {
        notifyJob?.cancel()
        scope.cancel()
        PowerWatch.unregister(this)
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        ServerManager.stop()
        // The libtorrent session outlives coroutines on its own threads; without this it keeps
        // the swarm connections (and the radio) alive after the service is gone.
        runCatching { TorrentEngine.shutdown() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "CacheForegroundService"
        private const val CHANNEL_ID = Prefs.FILE
        private const val NOTIFICATION_ID = 1
        /**
         * TCL TVs drop every app's wake lock three minutes after the screen goes off, and every
         * three minutes after that, unless one of the held locks has this text in its tag.
         */
        const val WAKE_LOCK_TAG = "TCL-WAKELOCK-Offseason"
        private const val WAKE_LOCK_TIMEOUT_MS = 8L * 60 * 60 * 1000
        private const val WAKE_LOCK_RENEW_MS = 10L * 60 * 1000

        fun start(context: Context) {
            val intent = Intent(context, CacheForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CacheForegroundService::class.java))
        }
    }
}
