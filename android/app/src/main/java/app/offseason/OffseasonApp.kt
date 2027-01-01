package app.offseason

import android.app.Application
import android.os.SystemClock
import android.util.Log
import app.offseason.panel.SeriesCatalog
import app.offseason.server.PortFinder
import app.offseason.server.ServerManager
import app.offseason.storage.Follows
import app.offseason.storage.SeasonQueue
import app.offseason.storage.StorageMode
import app.offseason.storage.UsbDriveDetector
import app.offseason.tv.ServerControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class OffseasonApp : Application() {
    /** For the small things fetched for the screens: series details and posters. */
    val httpClient: OkHttpClient by lazy { OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build() }

    val serverControl: ServerControl by lazy {
        ServerControl(::startServer, ServerManager::isRunning, Executors.newSingleThreadExecutor { Thread(it, "server-start") })
    }

    private fun startServer(): String? {
        val started = try {
            ServerManager.start(this)
        } catch (e: IOException) {
            Log.e(TAG, "Server start failed", e)
            throw IOException("${e.message}. Ports tried: ${PortFinder.candidates.joinToString()}", e)
        }
        CacheForegroundService.start(this)
        Prefs.setStoppedByUser(this, false)
        return started.portNote
    }

    /** Outlives a server restart, with what it has already fetched. */
    val seriesCatalog: SeriesCatalog by lazy {
        SeriesCatalog(File(filesDir, "series.json"), fetch = { imdb ->
            val url = "https://v3-cinemeta.strem.io/meta/series/$imdb.json"
            httpClient.newCall(Request.Builder().url(url).header("Accept", "application/json").build())
                .execute()
                .use { if (it.isSuccessful) it.body?.string() else null }
        })
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        healCachePath()
        SeasonQueue.load(this)
        Follows.load(this)
    }

    /**
     * Reattach to the cache folder if the drive came back under a different mount point,
     * otherwise the app reports an empty cache while movies are sitting on the stick.
     */
    private fun healCachePath() {
        if (StorageMode.isInternal(this)) {
            val internal = StorageMode.internalCacheDir(this)
            if (!internal.isDirectory) internal.mkdirs()
            if (Prefs.cacheDirPath(this) != internal.absolutePath) {
                Prefs.setInternalSelection(
                    this,
                    internal.absolutePath,
                    Prefs.cacheMaxGb(this),
                )
            }
            return
        }

        val saved = Prefs.cacheDirPath(this) ?: return
        if (File(saved).isDirectory) return
        if (!BootRules.mayRelocateDrive(SystemClock.elapsedRealtime())) return

        val found = UsbDriveDetector.relocateCacheDir(this)
        if (found == null) {
            Log.w(TAG, "cache folder $saved is gone and no USB drive can replace it")
            return
        }

        Prefs.setUsbSelection(this, found.dir.absolutePath, found.label, found.usbRootPath)
        runCatching {
            app.offseason.config.AddonConfig.importFromUsb(
                this,
                File(found.usbRootPath),
                found.dir,
            )
        }
        val how = if (found.reused) "found existing cache" else "adopted drive"
        Log.i(TAG, "$how: $saved -> ${found.dir.absolutePath}")
    }

    companion object {
        private const val TAG = "OffseasonApp"

        lateinit var instance: OffseasonApp
            private set
    }
}
