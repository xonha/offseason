package app.offseason

import android.app.Application
import android.os.SystemClock
import android.util.Log
import app.offseason.panel.SeriesCatalog
import app.offseason.storage.Follows
import app.offseason.storage.SeasonQueue
import app.offseason.storage.StorageMode
import app.offseason.storage.UsbDriveDetector
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

class OffseasonApp : Application() {
    /** Outlives a server restart, with what it has already fetched. */
    val seriesCatalog: SeriesCatalog by lazy {
        val client = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()
        SeriesCatalog(File(filesDir, "series.json"), fetch = { imdb ->
            val url = "https://v3-cinemeta.strem.io/meta/series/$imdb.json"
            client.newCall(Request.Builder().url(url).header("Accept", "application/json").build())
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
