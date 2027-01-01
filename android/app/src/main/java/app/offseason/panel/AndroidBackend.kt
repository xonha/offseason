package app.offseason.panel

import android.content.Context
import app.offseason.BuildConfig
import app.offseason.DiagLog
import app.offseason.Prefs
import app.offseason.config.AddonConfig
import app.offseason.storage.CacheRegistry
import app.offseason.storage.DiskQuota
import app.offseason.storage.DownloadEngine
import app.offseason.storage.Follows
import app.offseason.storage.PlaybackStatus
import app.offseason.storage.SeasonQueue
import app.offseason.storage.StorageMode
import app.offseason.storage.UsbDriveDetector
import app.offseason.torrent.TorrentEngine
import java.io.File

/** The panel's view of the app on the TV. */
class AndroidBackend(
    private val context: Context,
    private val catalog: SeriesCatalog,
) : PanelBackend {

    override fun state(): StateData {
        val key = DownloadEngine.activeKey()
        val entry = key?.let { CacheRegistry.get(it) }
        val download = entry?.let {
            DownloadData(
                key = it.cacheKey,
                release = it.label.replace(Regex("""\s+"""), " ").trim().ifBlank { it.cacheKey },
                id = it.id,
                type = it.type,
                torrent = it.isTorrent,
                status = it.status,
                readyBytes = it.downloadedBytes,
                verifiedBytes = if (it.isTorrent) it.verifiedBytes else 0,
                totalBytes = it.totalBytes,
                bytesPerSec = it.bytesPerSec,
                peers = if (it.isTorrent) TorrentEngine.peers() else null,
            )
        }
        val jobs = SeasonQueue.snapshot()
        val follows = Follows.all()
        val keys = jobs.flatMap { job -> job.episodes.mapNotNull { it.cacheKey } }
        val imdbs = jobs.map { it.imdb } + follows.map { it.imdb } +
            listOfNotNull(PanelJson.seriesOf(entry?.type, entry?.id))
        return StateData(
            version = BuildConfig.VERSION_NAME,
            download = download,
            playback = playback(),
            storage = storage(),
            engineError = TorrentEngine.nativeError(),
            jobs = jobs,
            follows = follows,
            progress = keys.associateWith { CacheRegistry.progress(it) },
            sizes = keys.mapNotNull { k -> CacheRegistry.get(k)?.totalBytes?.takeIf { it > 0 }?.let { k to it } }.toMap(),
            series = series(imdbs),
        )
    }

    private fun playback(): PlaybackData {
        val now = PlaybackStatus.now()
        val title = now.cacheKey?.let { CacheRegistry.get(it) }?.label
        return PlaybackData(now.mode, title?.replace(Regex("""\s+"""), " ")?.trim(), now.detail)
    }

    private fun storage(): StorageData {
        val usage = DiskQuota.usage(context)
        val mode = when {
            StorageMode.isInternal(context) -> StorageMode.MODE_INTERNAL
            Prefs.cacheDirPath(context) != null -> "usb"
            else -> "none"
        }
        return StorageData(
            mode = mode,
            label = if (mode == "usb") Prefs.usbLabel(context) else null,
            usedBytes = usage.bytes,
            limitBytes = DiskQuota.effectiveQuotaBytes(context),
            files = usage.files,
            problem = usage.problem,
        )
    }

    /** What is known now; the rest is fetched for a later poll. */
    private fun series(imdbs: List<String>): Map<String, SeriesInfo> {
        val wanted = imdbs.distinct()
        catalog.want(wanted)
        return wanted.mapNotNull { imdb -> catalog.get(imdb)?.let { imdb to it } }.toMap()
    }

    override fun library(): LibraryData {
        val files = DownloadEngine.listCached(context)
        return LibraryData(
            storage = storage(),
            files = files,
            series = series(files.mapNotNull { PanelJson.seriesOf(it.type, it.id) }),
        )
    }

    override fun config(): ConfigData {
        val internal = StorageMode.isInternal(context)
        val selected = Prefs.usbRootPath(context)
        val drives = UsbDriveDetector.scan(context).map {
            DriveData(
                path = it.path,
                label = it.label,
                fsType = UsbDriveDetector.mountInfo(it.path)?.fsType,
                freeBytes = File(it.path).usableSpace,
                selected = !internal && it.path == selected,
            )
        }
        return ConfigData(
            version = BuildConfig.VERSION_NAME,
            snapshot = AddonConfig.load(context),
            startWithTv = Prefs.startWithTv(context),
            debugLog = Prefs.debugLog(context),
            storage = storage(),
            path = Prefs.cacheDirPath(context),
            drives = drives,
            internalFreeBytes = StorageMode.freeBytesForInternal(context),
            internalWarning = StorageMode.LIMITATIONS,
            installUrl = Prefs.stremioInstallUrl(context),
            engineError = TorrentEngine.nativeError(),
        )
    }

    override fun log(): LogData = LogData(DiagLog.enabled, DiagLog.dump())

    override fun logText(): String = DiagLog.dump()

    override fun updateConfig(patch: ConfigPatch): ActionResult {
        patch.debugLog?.let { if (it != Prefs.debugLog(context)) DiagLog.setEnabled(context, it) }
        patch.startWithTv?.let { Prefs.setStartWithTv(context, it) }
        val message = AddonConfig.save(context, patch.applyTo(AddonConfig.load(context)), writeUsb = true)
        return ActionResult(true, message)
    }

    override fun season(action: SeasonAction, jobId: String): Boolean {
        if (SeasonQueue.snapshot().none { it.id == jobId }) return false
        when (action) {
            SeasonAction.PAUSE -> SeasonQueue.pause(jobId)
            SeasonAction.RESUME -> SeasonQueue.resume(jobId)
            SeasonAction.RETRY -> SeasonQueue.retry(jobId)
            SeasonAction.CANCEL -> SeasonQueue.cancel(jobId)
        }
        return true
    }

    override fun unfollow(imdb: String): Boolean {
        if (Follows.get(imdb) == null) return false
        Follows.unfollow(context, imdb)
        return true
    }

    override fun resumeFiles(keys: List<String>): ActionResult =
        ActionResult(true, DownloadEngine.resumeSelected(context, keys))

    override fun deleteFiles(keys: List<String>): ActionResult =
        ActionResult(true, DownloadEngine.deleteSelected(context, keys))

    override fun deleteCache(): ActionResult = StorageMode.deleteCache(context).let { ActionResult(it.ok, it.message) }

    override fun selectUsb(path: String): ActionResult =
        StorageMode.selectUsb(context, path).let { ActionResult(it.ok, it.message) }

    override fun setInternal(enabled: Boolean): ActionResult =
        StorageMode.setInternal(context, enabled).let { ActionResult(it.ok, it.message) }

    override fun cancelDownload(): ActionResult = ActionResult(true, DownloadEngine.cancelActive(deletePartial = true))

    override fun clearLog() = DiagLog.clear()
}
