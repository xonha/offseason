package app.offseason

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import app.offseason.storage.Conditions
import app.offseason.storage.Mark

/**
 * Records screen, suspend and network events under one logcat tag (`adb logcat -s LCPower`),
 * and remembers enough of them for the season queue not to blame a source for a standby.
 */
object PowerWatch {
    const val TAG = "LCPower"

    @Volatile
    private var networkLosses = 0

    @Volatile
    private var driveDrops = 0

    private var sleptSeen = -1L
    private var receiver: BroadcastReceiver? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** Total time suspended since boot: `uptimeMillis` stops then, `elapsedRealtime` does not. */
    private fun sleptMs(): Long = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()

    fun mark(): Mark = Mark(sleptMs(), networkLosses, driveDrops)

    @Synchronized
    fun driveDropped() {
        driveDrops++
        Log.i(TAG, "drive lost during a download")
    }

    @Synchronized
    fun checkSuspend() {
        val slept = sleptMs()
        if (sleptSeen >= 0 && slept - sleptSeen > Conditions.SUSPEND_MIN_MS) {
            Log.i(TAG, "resumed after a suspend gap of ${(slept - sleptSeen) / 1000} s")
        }
        sleptSeen = slept
    }

    fun register(context: Context, onScreenChange: () -> Unit) {
        unregister(context)
        checkSuspend()
        val screen = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                Log.i(TAG, if (intent.action == Intent.ACTION_SCREEN_OFF) "screen off" else "screen on")
                checkSuspend()
                onScreenChange()
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) }
        runCatching { context.registerReceiver(screen, filter) }.onSuccess { receiver = screen }

        val network = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "network available")
            }

            override fun onLost(network: Network) {
                networkLosses++
                Log.i(TAG, "network lost")
            }
        }
        runCatching {
            context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        }.onSuccess { callback = network }
    }

    fun unregister(context: Context) {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        callback?.let {
            runCatching {
                context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
            }
        }
        callback = null
    }
}
