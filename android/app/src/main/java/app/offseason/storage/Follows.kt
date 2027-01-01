package app.offseason.storage

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import app.offseason.CacheForegroundService
import app.offseason.FollowReceiver
import app.offseason.PowerWatch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Followed series on this TV: checks them and sets the alarm for the next check. */
object Follows {
    private const val TAG = "Follows"

    // Together these stay inside the minute a broadcast receiver is given.
    private const val NETWORK_WAIT_MS = 15_000L
    private const val CHECK_BUDGET_MS = 20_000L
    private const val WAKE_LOCK_MS = 2 * 60_000L

    private const val TCL_WAKE_TAG = "PowerOnTime"
    private var tclWake: AlarmManager.OnAlarmListener? = null

    /** When the next check is due. */
    @Volatile
    private var dueAt: Long? = null

    private val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()

    @Volatile
    private var tracker: FollowTracker? = null

    @Synchronized
    fun load(context: Context) {
        if (tracker != null) return
        val file = File(context.applicationContext.filesDir, "following.json")
        tracker = FollowTracker(FollowStore(file), System::currentTimeMillis)
    }

    fun all(): List<Follow> = tracker?.all().orEmpty()

    fun get(imdb: String): Follow? = tracker?.get(imdb)

    fun follow(context: Context, imdb: String) {
        load(context)
        if (tracker?.follow(imdb) == true) checkSoon(context)
    }

    fun unfollow(context: Context, imdb: String) {
        load(context)
        tracker?.unfollow(imdb)
        schedule(context)
    }

    fun handled(imdb: String, episodes: List<EpisodeNo>) {
        tracker?.handled(imdb, episodes)
    }

    /** True while an episode is about to come out, or is out and has no source yet. */
    fun awaitsRelease(): Boolean {
        val next = all().filter { it.error != FollowRules.NO_DRIVE_SELECTED }.mapNotNull { it.next?.atMs }
        return FollowRules.awaitsRelease(next + SeasonQueue.awaitedReleases(), System.currentTimeMillis())
    }

    /** For a TV held awake: Android can put an alarm off for hours while the screen is off. */
    fun checkIfDue(context: Context) {
        val due = dueAt ?: return
        if (System.currentTimeMillis() < due) return
        dueAt = null
        checkSoon(context)
    }

    fun checkSoon(context: Context) {
        val app = context.applicationContext
        thread(name = "follow-check") { check(app) }
    }

    /** Blocks. Holds the CPU while it waits for the network and reads the listings. */
    fun check(context: Context) {
        load(context)
        val wake = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${CacheForegroundService.WAKE_LOCK_TAG}::follow")
        try {
            wake?.acquire(WAKE_LOCK_MS)
            if (all().isNotEmpty()) {
                awaitNetwork(context)
                tracker?.check(
                    fetch = ::fetch,
                    queue = { imdb, title, releases -> SeasonQueue.addFollowed(context, imdb, title, releases) },
                    deadline = System.currentTimeMillis() + CHECK_BUDGET_MS,
                )
            }
            SeasonQueue.kick()
        } catch (e: Exception) {
            Log.e(TAG, "check failed", e)
        } finally {
            schedule(context)
            runCatching { if (wake?.isHeld == true) wake.release() }
        }
    }

    /**
     * Inexact on purpose, so it needs no exact-alarm permission. A reboot clears it; the
     * check on server start sets it again.
     */
    fun schedule(context: Context) {
        runCatching {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return
            val intent = PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, FollowReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val now = System.currentTimeMillis()
            val at = FollowRules.nextWake(all(), SeasonQueue.nextRetryAt(now), now)
            dueAt = at
            if (at == null) alarms.cancel(intent) else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
            scheduleTclWake(context.applicationContext, alarms, at)
        }.onFailure { Log.e(TAG, "could not set the alarm", it) }
    }

    /**
     * TCL TVs turn app alarms into ones that do not wake the TV, except for a listener with this
     * tag. A listener only works while the process lives, so the broadcast alarm stays as well.
     */
    @Synchronized
    private fun scheduleTclWake(app: Context, alarms: AlarmManager, at: Long?) {
        tclWake?.let(alarms::cancel)
        tclWake = null
        if (at == null) return
        val listener = AlarmManager.OnAlarmListener {
            Log.i(PowerWatch.TAG, "follow alarm")
            // Times out by itself: covers the check and the time the service needs to see new work.
            app.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${CacheForegroundService.WAKE_LOCK_TAG}::alarm")
                ?.acquire(WAKE_LOCK_MS)
            checkSoon(app)
        }
        alarms.setExact(AlarmManager.RTC_WAKEUP, at, TCL_WAKE_TAG, listener, Handler(Looper.getMainLooper()))
        tclWake = listener
    }

    private fun awaitNetwork(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val until = System.currentTimeMillis() + NETWORK_WAIT_MS
        while (System.currentTimeMillis() < until) {
            val online = manager.activeNetwork
                ?.let { manager.getNetworkCapabilities(it) }
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            if (online) return
            Thread.sleep(1_000)
        }
    }

    private fun fetch(imdb: String): String? = runCatching {
        val url = "https://v3-cinemeta.strem.io/meta/series/$imdb.json"
        client.newCall(Request.Builder().url(url).header("Accept", "application/json").build())
            .execute()
            .use { if (it.isSuccessful) it.body?.string() else null }
    }.getOrNull()
}
