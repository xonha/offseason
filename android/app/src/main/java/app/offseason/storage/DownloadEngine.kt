package app.offseason.storage

import android.content.Context
import android.util.Log
import app.offseason.Prefs
import app.offseason.DiagLog
import app.offseason.PowerWatch
import app.offseason.panel.FileData
import app.offseason.server.UpstreamProxy
import app.offseason.torrent.TorrentEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.TimeUnit

object DownloadEngine {
    private const val TAG = "DownloadEngine"

    /** Anything smaller than this is an error page, not a movie. */
    private const val MIN_VALID_BYTES = 1024 * 1024L

    private const val WRITE_BUFFER_BYTES = 4 * 1024 * 1024

    /** Get something on disk fast so playback can begin, before favouring big writes. */
    private const val FIRST_FLUSH_BYTES = 512 * 1024L

    private const val DRIVE_LOST = "the drive disconnected — partial file kept"

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.HOURS)
        .build()

    // One download at a time: debrid links throttle parallel connections, and the drive
    // cannot write two movies and feed the player at once. Whatever the viewer just
    // pressed play on wins, and the previous download steps aside.
    private val lock = Any()
    private var activeJob: Job? = null
    private var activeRun: Run? = null

    @Volatile
    private var activeKeyValue: String? = null

    @Volatile
    private var appContext: Context? = null

    /** Extra incomplete downloads to start after the current one finishes (settings resume). */
    private val resumeQueue = ArrayDeque<String>()

    private data class Target(val final: File, val part: File)

    /** One download attempt, so a cancelled run can tell itself apart from a failure. */
    private class Run(val cacheKey: String, val season: Boolean = false) {
        /** Ran out of room, which another source would not fix. */
        @Volatile
        var noSpace = false

        /** The file does not fit the drive's filesystem; a smaller source would. */
        @Volatile
        var tooLarge = false

        @Volatile
        var cancelled = false

        @Volatile
        var call: Call? = null

        /** The drive went away under this run: it must end, and what it holds is rechecked. */
        @Volatile
        var driveLost = false
            private set

        @Synchronized
        fun loseDrive() {
            if (driveLost) return
            driveLost = true
            PowerWatch.driveDropped()
            runCatching { call?.cancel() }
        }

        fun stop() {
            cancelled = true
            runCatching { call?.cancel() }
        }
    }

    fun ensureStarted(context: Context, cacheKey: String, fromQueue: Boolean = false) {
        appContext = context.applicationContext
        val entry = CacheRegistry.get(cacheKey) ?: return
        val target = resolveTarget(context, entry) ?: return

        if (target.final.exists()) {
            entry.status = "complete"
            entry.downloadedBytes = target.final.length()
            entry.totalBytes = target.final.length()
            entry.lastError = null
            return
        }

        if (target.part.exists() && !entry.isTorrent) {
            entry.downloadedBytes = target.part.length()
        }

        val ctx = context.applicationContext

        if (entry.isTorrent && !Prefs.allowTorrents(ctx)) {
            entry.status = "error"
            entry.lastError = "Torrents are turned off in /settings"
            Log.w(TAG, "refusing magnet ${entry.cacheKey} — torrents disabled")
            DiagLog.w("refusing magnet ${entry.cacheKey} — torrents disabled")
            return
        }

        synchronized(lock) {
            if (!fromQueue) resumeQueue.clear()

            if (activeKeyValue == cacheKey && activeJob?.isActive == true) return

            // Newest request has priority — park whatever was running.
            activeRun?.takeIf { it.season }?.let { SeasonQueue.onPreempted(it.cacheKey) }
            val previous = stopActiveLocked("paused — another movie was started", deletePartial = false)

            launchLocked(ctx, entry, target, Run(cacheKey), previous)
        }
    }

    /**
     * Starts an episode of a season download, only when nothing else is downloading:
     * unlike [ensureStarted] it never preempts and never touches the resume queue.
     * [stillWanted] is checked under the engine lock, so a pause cannot slip in between.
     */
    fun startSeason(context: Context, cacheKey: String, stillWanted: () -> Boolean): Boolean {
        val ctx = context.applicationContext
        appContext = ctx
        val entry = CacheRegistry.get(cacheKey) ?: return false
        if (entry.isTorrent && !Prefs.allowTorrents(ctx)) return false
        synchronized(lock) {
            if (activeKeyValue != null || !stillWanted()) return false
            val target = resolveTarget(ctx, entry) ?: return false
            if (target.part.exists() && !entry.isTorrent) entry.downloadedBytes = target.part.length()
            launchLocked(ctx, entry, target, Run(cacheKey, season = true), previous = null)
            return true
        }
    }

    /** Stops the running download only if the season queue started it, keeping the partial. */
    fun stopSeasonRun(reason: String, matches: (String) -> Boolean = { true }) {
        synchronized(lock) {
            val run = activeRun ?: return
            if (run.season && matches(run.cacheKey)) stopActiveLocked(reason, deletePartial = false)
        }
    }

    private fun launchLocked(ctx: Context, entry: CacheEntry, target: Target, run: Run, previous: Job?) {
        val cacheKey = run.cacheKey
        activeRun = run
        activeKeyValue = cacheKey
        entry.status = "downloading"
        entry.lastError = null
        entry.bytesPerSec = 0
        Log.i(TAG, "start $cacheKey -> ${target.final.absolutePath}")
        DiagLog.i(
            "download start $cacheKey torrent=${entry.isTorrent} " +
                "part=${target.part.absolutePath} status=${entry.status}",
        )

        activeJob = CoroutineScope(Dispatchers.IO).launch {
            var guard: DriveGuard? = null
            var watch: Job? = null
            try {
                // Let the old connection finish tearing down before touching the drive.
                previous?.join()

                if (run.cancelled) return@launch

                guard = target.final.parentFile?.let { root ->
                    // Also true after the process was killed, which forgets the flag.
                    if (!entry.isTorrent && DriveGuard.leftBehind(root, run.cacheKey)) entry.unsafeTail = true
                    DriveGuard.open(root, run.cacheKey)
                }
                // On its own thread: a sync on a slow stick can take a while.
                watch = guard?.let { open ->
                    launch {
                        while (open.check()) delay(DriveGuard.CHECK_MS)
                        run.loseDrive()
                    }
                }

                if (entry.isTorrent) {
                    downloadTorrent(ctx, entry, target, run, guard)
                    return@launch
                }

                if (entry.totalBytes <= 0) {
                    val total = UpstreamProxy.fetchTotalBytesSync(entry.url)
                    if (total > 0) entry.totalBytes = total
                }

                if (run.cancelled) return@launch

                // Before making room, so nothing is evicted for a file that cannot be stored.
                val limit = Filesystems.limitFor(target.final.parent.orEmpty())
                if (Filesystems.tooLarge(entry.totalBytes, limit)) {
                    rejectTooLarge(entry, run)
                    return@launch
                }

                val budget = makeRoom(ctx, entry, target, run) ?: return@launch

                // Record where this file came from before writing a byte, so the drive
                // stays self-describing even if the app or the upstream disappears.
                LocalLibrary.writeMeta(entry)

                download(entry, target, budget, limit, run, guard)
            } finally {
                watch?.cancel()
                // One last look: the run may have failed before the next periodic check.
                if (entry.status != "complete" && guard?.check() == false) run.loseDrive()
                if (run.driveLost && entry.status != "complete") onDriveLost(entry, run)
                guard?.close(keep = !entry.isTorrent && entry.status != "complete" && entry.unsafeTail)
                val finishedOk = synchronized(lock) {
                    if (activeRun === run) {
                        activeRun = null
                        activeJob = null
                        activeKeyValue = null
                    }
                    !run.cancelled && entry.status == "complete"
                }
                if (finishedOk && !run.season) {
                    AutoNextEpisode.onDownloadComplete(ctx, entry)
                }
                if (run.season && !run.cancelled) {
                    SeasonQueue.onRunEnded(entry, finishedOk, run.noSpace, run.tooLarge, run.driveLost)
                }
                if (run.driveLost && !run.cancelled) {
                    // Starting the next one now would only fail on the same drive.
                    pauseQueued()
                } else if (finishedOk || (!run.cancelled && entry.status == "error")) {
                    startNextQueued(ctx)
                }
                SeasonQueue.kick()
            }
        }
    }

    private fun onDriveLost(entry: CacheEntry, run: Run) {
        Log.w(TAG, "$DRIVE_LOST: ${entry.cacheKey}")
        DiagLog.w("$DRIVE_LOST: ${entry.cacheKey}")
        entry.bytesPerSec = 0
        // A drive that is gone reads as full or too small; neither is to be acted on.
        run.noSpace = false
        run.tooLarge = false
        if (entry.isTorrent) {
            // The next run rechecks the pieces and counts again.
            entry.downloadedBytes = 0
            entry.verifiedBytes = 0
        } else {
            entry.unsafeTail = true
        }
        if (!run.cancelled) {
            entry.status = "error"
            entry.lastError = DRIVE_LOST
        }
    }

    private fun pauseQueued() {
        val waiting = synchronized(lock) { resumeQueue.toList().also { resumeQueue.clear() } }
        waiting.mapNotNull { CacheRegistry.get(it) }.forEach {
            it.status = "paused"
            it.lastError = "the drive disconnected"
        }
    }

    /**
     * Start [cacheKey] now, or append to the resume queue if another download is active.
     * Used by settings resume and auto-next episode.
     */
    fun queueOrStart(context: Context, cacheKey: String) {
        appContext = context.applicationContext
        val entry = CacheRegistry.get(cacheKey) ?: return
        if (entry.url.isBlank()) return

        val startNow = synchronized(lock) {
            if (activeKeyValue == null) {
                true
            } else if (activeKeyValue == cacheKey) {
                false
            } else {
                if (!resumeQueue.contains(cacheKey)) {
                    resumeQueue.addLast(cacheKey)
                    if (entry.status != "downloading") {
                        entry.status = "queued"
                        entry.lastError = "queued — waiting"
                    }
                    Log.i(TAG, "queued $cacheKey")
                }
                false
            }
        }
        if (startNow) {
            ensureStarted(context, cacheKey, fromQueue = true)
        }
    }

    /** Every video in the current storage, finished or not. */
    fun listCached(context: Context): List<FileData> {
        LocalLibrary.rehydrate(context)
        val active = activeKeyValue
        return LocalLibrary.scan(context)
            .filter { it.cacheKey.isNotBlank() && it.url.isNotBlank() }
            .map { item ->
                val entry = CacheRegistry.get(item.cacheKey)
                // An unfinished torrent file is sparse and already full-length on disk.
                val done = if (item.isTorrent && !item.complete) {
                    entry?.downloadedBytes ?: 0L
                } else {
                    item.downloadedBytes
                }
                val total = maxOf(item.totalBytes, entry?.totalBytes ?: 0L)
                val progress = when {
                    item.complete -> 100
                    total > 0 -> minOf(99, ((done * 100) / total).toInt())
                    done > 0 -> CacheRegistry.progress(item.cacheKey).coerceAtLeast(1)
                    else -> 0
                }
                val status = when {
                    item.complete -> "complete"
                    item.cacheKey == active -> "downloading"
                    entry?.status == "paused" -> "paused"
                    entry?.status == "queued" -> "queued"
                    entry?.status == "error" -> "error"
                    else -> "incomplete"
                }
                FileData(
                    key = item.cacheKey,
                    type = item.type,
                    id = item.id,
                    name = item.rawName.replace('\n', ' ').trim(),
                    bytes = done,
                    totalBytes = total,
                    progress = progress,
                    status = status,
                    pinned = item.pinned,
                )
            }
    }

    /** Resume one or more paused/incomplete downloads (queued, one at a time). */
    fun resumeSelected(context: Context, cacheKeys: List<String>): String {
        val keys = cacheKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (keys.isEmpty()) return "No downloads selected."

        LocalLibrary.rehydrate(context)
        val ready = keys.filter { key ->
            val entry = CacheRegistry.get(key)
            if (entry == null || entry.url.isBlank()) return@filter false
            val target = resolveTarget(context, entry) ?: return@filter false
            !target.final.exists() && (target.part.exists() || entry.downloadedBytes > 0 || true)
        }
        if (ready.isEmpty()) return "None of the selected files can be resumed (complete files stay as-is)."

        synchronized(lock) {
            resumeQueue.clear()
            ready.drop(1).forEach { resumeQueue.addLast(it) }
            ready.drop(1).forEach { key ->
                CacheRegistry.get(key)?.let { entry ->
                    if (entry.status != "downloading") {
                        entry.status = "queued"
                        entry.lastError = "queued — waiting to resume"
                    }
                }
            }
        }
        ensureStarted(context, ready.first(), fromQueue = true)
        val queued = ready.size - 1
        return if (queued > 0) {
            "Resumed 1 download, $queued queued after it."
        } else {
            "Resumed download."
        }
    }

    /** Delete selected cache files — complete or incomplete (.part / final + meta). */
    fun deleteSelected(context: Context, cacheKeys: List<String>): String {
        val keys = cacheKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (keys.isEmpty()) return "No files selected."

        // Before stopping anything, so the season queue cannot fetch these straight back.
        SeasonQueue.onDeleted(keys)

        var deleted = 0
        val stoppedActive = synchronized(lock) {
            resumeQueue.removeAll(keys.toSet())
            val active = activeKeyValue
            if (active != null && active in keys) {
                stopActiveLocked("deleted from /settings", deletePartial = true)
                active
            } else {
                null
            }
        }

        keys.forEach { key ->
            val entry = CacheRegistry.get(key)
            val path = entry?.filePath
                ?: CachePaths.finalFile(context, key, entry?.url.orEmpty())?.absolutePath
            if (path != null) {
                val final = File(path)
                val part = CachePaths.partFile(final)
                if (key == stoppedActive) {
                    // stopActiveLocked already removed the .part when deletePartial=true
                    if (final.exists() && final.delete()) deleted++
                    LocalLibrary.deleteMeta(final)
                } else {
                    if (part.exists() && part.delete()) deleted++
                    if (final.exists() && final.delete()) deleted++
                    LocalLibrary.deleteMeta(final)
                }
            }
            CacheRegistry.markEvicted(key)
            entry?.status = "cancelled"
            entry?.lastError = "deleted from /settings"
            entry?.downloadedBytes = 0
            entry?.bytesPerSec = 0
        }

        return "Removed $deleted file(s) from storage."
    }

    private fun startNextQueued(context: Context) {
        val next = synchronized(lock) { resumeQueue.removeFirstOrNull() } ?: return
        Log.i(TAG, "queue: starting $next")
        ensureStarted(context, next, fromQueue = true)
    }

    /**
     * Stops the running download. Returns its job so a replacement can wait for the
     * connection and file handle to be released first.
     */
    private fun stopActiveLocked(reason: String, deletePartial: Boolean): Job? {
        val run = activeRun ?: return null
        val job = activeJob

        run.stop()
        // A torrent does not notice the flag until its next poll, and the caller may be about
        // to delete the file underneath it.
        TorrentEngine.abort(run.cacheKey)

        CacheRegistry.get(run.cacheKey)?.let { entry ->
            if (entry.status == "downloading" || entry.status == "queued") {
                entry.status = "paused"
                entry.lastError = reason
            }
            entry.bytesPerSec = 0

            if (deletePartial) {
                entry.filePath?.let { path ->
                    val part = CachePaths.partFile(File(path))
                    if (part.exists() && part.delete()) {
                        Log.i(TAG, "discarded partial ${part.name}")
                    }
                }
                entry.downloadedBytes = 0
                entry.status = "cancelled"
            }
        }

        activeRun = null
        activeJob = null
        activeKeyValue = null
        Log.i(TAG, "stopped ${run.cacheKey}: $reason")
        return job
    }

    /**
     * Cancel the current download, e.g. when a stream turns out to be broken and the
     * viewer wants to try a different one. Returns a message for the UI.
     */
    fun cancelActive(deletePartial: Boolean = true, pauseSeason: Boolean = true): String {
        synchronized(lock) {
            val key = activeKeyValue ?: return "Nothing is downloading"
            // An explicit stop of a season episode holds the whole season.
            if (pauseSeason) SeasonQueue.onUserStopped(key)
            stopActiveLocked("cancelled from the app", deletePartial)
            return if (deletePartial) {
                "Cancelled download and freed its partial file"
            } else {
                "Paused download — partial file kept"
            }
        }
    }

    fun isBusy(): Boolean = synchronized(lock) { activeKeyValue != null }

    fun activeKey(): String? = activeKeyValue

    /**
     * Frees space for this movie and returns the maximum bytes it may occupy,
     * or null if it cannot fit even after deleting old files.
     */
    private fun makeRoom(context: Context, entry: CacheEntry, target: Target, run: Run): Long? {
        val onDisk = if (target.part.exists()) target.part.length() else 0L
        val needed = (entry.totalBytes - onDisk).coerceAtLeast(0)
        val result = DiskQuota.ensureSpace(context, needed, setOf(entry.cacheKey))

        if (needed > 0 && !result.enough) {
            val message = "Needs ${gb(needed)} GB but only ${gb(result.roomBytes)} GB " +
                "is free after cleanup (limit ${Prefs.cacheMaxGb(context)} GB)"
            Log.e(TAG, "$message — ${entry.cacheKey}")
            run.noSpace = true
            entry.status = "error"
            entry.lastError = message
            return null
        }

        return onDisk + result.roomBytes
    }

    private fun rejectTooLarge(entry: CacheEntry, run: Run) {
        val message = "File is ${gb(entry.totalBytes)} GB; this drive is FAT32 and takes up to 4 GB per file"
        Log.e(TAG, "$message — ${entry.cacheKey}")
        run.tooLarge = true
        entry.status = "error"
        entry.lastError = message
    }

    /** Also fills in [CacheEntry.filePath] so progress can be read back from disk. */
    private fun resolveTarget(context: Context, entry: CacheEntry): Target? {
        val cacheRoot = Prefs.cacheDirPath(context)?.let { File(it) } ?: run {
            Log.e(TAG, "no cache dir - pick USB or internal storage first")
            entry.lastError = "No cache folder selected in Offseason app"
            return null
        }

        if (!cacheRoot.exists() && !cacheRoot.mkdirs()) {
            Log.e(TAG, "cannot create $cacheRoot")
            entry.lastError = "Cannot create cache folder: $cacheRoot"
            return null
        }

        val finalFile = File(cacheRoot, CachePaths.safeName(entry.cacheKey) + CachePaths.guessExt(entry.url))
        entry.filePath = finalFile.absolutePath
        return Target(finalFile, CachePaths.partFile(finalFile))
    }

    private fun download(
        entry: CacheEntry,
        target: Target,
        budgetBytes: Long,
        limit: Long?,
        run: Run,
        guard: DriveGuard?,
    ) {
        val partFile = target.part
        if (entry.unsafeTail) {
            runCatching { DriveGuard.trimTail(partFile) }
                .onSuccess { entry.unsafeTail = false }
                .onFailure {
                    entry.status = "error"
                    entry.lastError = "could not reopen the partial file"
                    return
                }
        }
        var downloaded = if (partFile.exists()) partFile.length() else 0L
        entry.downloadedBytes = downloaded

        try {
            val builder = Request.Builder()
                .url(entry.url)
                .header("User-Agent", "Offseason/${app.offseason.BuildConfig.VERSION_NAME}")
            if (downloaded > 0) {
                builder.header("Range", "bytes=$downloaded-")
                Log.i(TAG, "resume ${entry.cacheKey} from $downloaded")
            }

            val call = client.newCall(builder.build())
            run.call = call
            if (run.cancelled) return

            call.execute().use { response ->
                if (!response.isSuccessful && response.code != 206) {
                    throw IllegalStateException("Upstream HTTP ${response.code}")
                }

                val contentType = response.header("Content-Type")?.lowercase() ?: ""
                if (contentType.contains("json") ||
                    contentType.contains("javascript") ||
                    contentType.contains("html")
                ) {
                    throw IllegalStateException("Upstream sent $contentType, not a video")
                }

                // Server ignored our Range header - start over rather than corrupt the file.
                if (downloaded > 0 && response.code == 200) {
                    Log.w(TAG, "range ignored, restarting ${entry.cacheKey}")
                    downloaded = 0
                    entry.downloadedBytes = 0
                }

                val body = response.body ?: throw IllegalStateException("Empty response body")
                val contentLength = body.contentLength()
                entry.totalBytes = when (response.code) {
                    206 -> {
                        val range = response.header("Content-Range")
                        Regex("/(\\d+)$").find(range ?: "")?.groupValues?.get(1)?.toLongOrNull()
                            ?: (downloaded + contentLength)
                    }
                    else -> contentLength.coerceAtLeast(entry.totalBytes)
                }

                if (Filesystems.tooLarge(entry.totalBytes, limit)) throw TooLarge()

                val raw = FileOutputStream(partFile, downloaded > 0)
                // Large coalesced writes: the player is reading the same file off the same
                // flash drive, and lots of small writes make the head-thrashing much worse.
                java.io.BufferedOutputStream(raw, WRITE_BUFFER_BYTES).use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(512 * 1024)
                        var sampleAt = System.currentTimeMillis()
                        var sampleBytes = downloaded
                        val startedAt = downloaded
                        var openedPlayback = false

                        while (true) {
                            if (run.cancelled) throw Cancelled()
                            if (run.driveLost) throw IOException(DRIVE_LOST)
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            downloaded += read
                            entry.downloadedBytes = downloaded

                            // The player cannot start until bytes are visible on disk, and a
                            // 4 MB buffer can hold them back for seconds on a slow link.
                            // Publish the first chunk straight away, then resume coalescing.
                            if (!openedPlayback && downloaded - startedAt >= FIRST_FLUSH_BYTES) {
                                out.flush()
                                openedPlayback = true
                            }

                            val now = System.currentTimeMillis()
                            if (now - sampleAt >= 2000) {
                                entry.bytesPerSec = (downloaded - sampleBytes) * 1000 / (now - sampleAt)
                                sampleAt = now
                                sampleBytes = downloaded
                            }

                            // The server did not say how big the file was.
                            if (Filesystems.tooLarge(downloaded, limit)) {
                                entry.totalBytes = downloaded
                                throw TooLarge()
                            }

                            if (downloaded > budgetBytes) {
                                throw OutOfSpace(
                                    "Movie is bigger than the ${gb(budgetBytes)} GB of space available",
                                )
                            }
                        }
                    }
                    out.flush()
                    raw.fd.sync()
                }

                // Before judging or naming the file: what was written may not be there.
                if (guard?.check() == false) {
                    run.loseDrive()
                    throw IOException(DRIVE_LOST)
                }

                if (downloaded < MIN_VALID_BYTES) {
                    partFile.delete()
                    throw IllegalStateException("Only $downloaded bytes received")
                }

                if (!partFile.renameTo(target.final)) {
                    throw IllegalStateException("Could not rename .part on cache storage")
                }

                entry.status = "complete"
                entry.downloadedBytes = target.final.length()
                entry.totalBytes = target.final.length()
                entry.lastError = null
                Log.i(TAG, "complete ${entry.cacheKey} (${target.final.length()} bytes)")
            }
        } catch (e: Exception) {
            entry.bytesPerSec = 0

            // A deliberate stop is not a failure — leave the .part alone so the same
            // movie can pick up where it left off if the viewer comes back to it.
            if (run.cancelled || e is Cancelled) {
                Log.i(TAG, "cancelled ${entry.cacheKey} at ${entry.downloadedBytes} bytes")
                return
            }

            if (e is TooLarge) {
                rejectTooLarge(entry, run)
                partFile.delete()
                entry.downloadedBytes = 0
                return
            }

            Log.e(TAG, "failed ${entry.cacheKey}: ${e.message}")
            entry.status = "error"
            entry.lastError = e.message ?: e.javaClass.simpleName
            if (e is OutOfSpace || e.message?.contains("ENOSPC") == true) run.noSpace = true
            if (DriveGuard.isDriveError(e.message)) run.loseDrive()
            // A file that cannot fit will never finish — reclaim what it took.
            if (e is OutOfSpace) {
                partFile.delete()
                entry.downloadedBytes = 0
            }
        }
    }

    /**
     * Magnet streams. The torrent engine owns the whole transfer, including how much space it
     * needs — the real file size is only known once metadata arrives from the swarm, which is
     * why the quota check is handed over as a callback instead of running up front.
     */
    private fun downloadTorrent(
        ctx: Context,
        entry: CacheEntry,
        target: Target,
        run: Run,
        guard: DriveGuard?,
    ) {
        // Write the sidecar before any bytes land so the drive stays self-describing.
        LocalLibrary.writeMeta(entry)

        val limit = Filesystems.limitFor(target.final.parent.orEmpty())
        val result = TorrentEngine.download(
            entry = entry,
            partFile = target.part,
            finalFile = target.final,
            cancelled = { run.cancelled || run.driveLost },
            driveThere = { guard?.check() != false },
            onMetadata = { size ->
                if (Filesystems.tooLarge(size, limit)) {
                    rejectTooLarge(entry, run)
                    false
                } else if (makeRoom(ctx, entry, target, run) == null) {
                    false
                } else {
                    LocalLibrary.writeMeta(entry)
                    true
                }
            },
        )

        if (result.ok) return

        entry.bytesPerSec = 0
        if (run.cancelled) {
            Log.i(TAG, "cancelled ${entry.cacheKey} at ${entry.downloadedBytes} bytes")
            return
        }

        if (DriveGuard.isNoSpace(result.error)) run.noSpace = true
        if (DriveGuard.isDriveError(result.error)) run.loseDrive()
        entry.status = "error"
        entry.lastError = result.error ?: entry.lastError ?: "Torrent download failed"
        Log.e(TAG, "torrent failed ${entry.cacheKey}: ${entry.lastError}")
        DiagLog.e("torrent failed ${entry.cacheKey}: ${entry.lastError}")
    }

    private class OutOfSpace(message: String) : IllegalStateException(message)

    private class Cancelled : IllegalStateException("cancelled")

    private class TooLarge : IllegalStateException("too large for the filesystem")

    /** Short line for the ongoing notification and the app screen. */
    fun statusLine(): String {
        val parts = statusParts() ?: return PlaybackStatus.IDLE_LINE
        return "${parts.title} · ${parts.stats}"
    }

    data class StatusParts(val title: String, val stats: String)

    fun statusParts(): StatusParts? {
        val key = activeKeyValue ?: return null
        val entry = CacheRegistry.get(key) ?: return StatusParts("Downloading…", "")
        val done = entry.downloadedBytes
        val total = entry.totalBytes
        val speed = if (entry.bytesPerSec > 0) " @ ${speedText(entry.bytesPerSec)}" else ""
        val name = entry.label
            .replace('\n', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { key }
        val shortName = if (name.length > 72) name.take(69) + "…" else name
        val progress = CacheRegistry.progress(key)
        val state = when (entry.status) {
            "paused" -> "paused — tap stream in Stremio to resume"
            "complete" -> "ready on storage"
            "downloading" -> "downloading"
            else -> entry.status
        }
        val swarm = if (entry.isTorrent) TorrentEngine.statusDetail()?.let { " · $it" }.orEmpty() else ""
        val stats = when {
            entry.isTorrent && total > 0 -> {
                val readyMb = done / (1024 * 1024)
                val inMb = maxOf(entry.verifiedBytes, done) / (1024 * 1024)
                val totalMb = total / (1024 * 1024)
                "$progress% playable · ${readyMb} MB ready · ${inMb} / ${totalMb} MB in$speed · $state$swarm"
            }
            total > 0 -> "$progress% · ${gb(done)} / ${gb(total)} GB$speed · $state$swarm"
            else -> "${gb(done)} GB$speed · $state$swarm"
        }
        return StatusParts(shortName, stats)
    }

    /** MB/s plus Mbps, since stream bitrates are quoted in Mbps. */
    fun speedText(bytesPerSec: Long): String =
        "%.1f MB/s (%.0f Mbps)".format(Locale.US, bytesPerSec / 1_048_576.0, bytesPerSec * 8.0 / 1_000_000)

    private fun gb(bytes: Long): String = "%.2f".format(Locale.US, bytes / 1_073_741_824.0)
}
