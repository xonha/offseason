package app.offseason.storage

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import app.offseason.PowerWatch
import app.offseason.Prefs
import app.offseason.config.AddonConfig
import app.offseason.model.StreamItem
import app.offseason.stream.FetchReport
import app.offseason.stream.TvStreamOrder
import app.offseason.stream.UpstreamFetcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Downloads whole seasons, one episode at a time, through [DownloadEngine].
 *
 * The viewer always wins: anything they play preempts the season episode, and a single
 * loop picks it up again once the engine is free. The queue is persisted, so it carries on
 * after the process dies.
 *
 * Locking: [lock] only guards the job list and is never held while calling the engine, so
 * the engine may call in here while holding its own lock.
 */
object SeasonQueue {
    private const val TAG = "SeasonQueue"

    private const val RETRY_MS = 30_000L
    /** A debrid link that sends nothing for this long is dead; the HTTP client waits hours. */
    private const val HTTP_STALL_MS = 5 * 60_000L

    // Waits that only something done at the TV can end: no point keeping it awake for them.
    private const val OTHER_DIR = "a different storage is selected"
    private const val NO_DRIVE = "drive disconnected"
    private const val READ_ONLY = "drive is not writable (read-only?)"
    private const val TORRENTS_OFF = SeasonRules.TORRENTS_OFF
    private const val NO_ADDON = "no add-on configured"
    private val STUCK = setOf(OTHER_DIR, NO_DRIVE, READ_ONLY, TORRENTS_OFF, NO_ADDON)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    private val lock = Any()
    private var jobs: List<SeasonJob> = emptyList()
    private var store: SeasonStore? = null

    @Volatile
    private var appContext: Context? = null

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var loop: Job? = null
    /** Keeps a loop that is still winding down from overlapping its replacement. */
    private val stepLock = Any()

    @Volatile
    private var stopped = true

    /** How the device was when the current download was started. */
    @Volatile
    private var runMark = Mark(0, 0)

    /** After a wait that was nobody's fault, do not retry before this `uptimeMillis`. */
    @Volatile
    private var holdUntil = 0L

    fun load(context: Context) {
        synchronized(lock) {
            if (store != null) return
            appContext = context.applicationContext
            val file = File(context.applicationContext.filesDir, "season-queue.json")
            store = SeasonStore(file).also { jobs = it.load() }
        }
    }

    /** Called whenever the server comes up. */
    fun start(context: Context) {
        load(context)
        synchronized(lock) {
            if (loop?.isActive == true) return
            stopped = false
            loop = CoroutineScope(Dispatchers.IO).launch {
                launch { watchStalls() }
                while (isActive) {
                    runCatching { synchronized(stepLock) { step() } }.onFailure { Log.e(TAG, "queue step failed", it) }
                    withTimeoutOrNull(RETRY_MS) { wake.receive() }
                }
            }
        }
    }

    /** The service is going away: keep the partial and leave the episode in line. */
    fun stop() {
        synchronized(lock) {
            stopped = true
            loop?.cancel()
            loop = null
        }
        DownloadEngine.stopSeasonRun("paused — Offseason stopped")
    }

    fun kick() {
        wake.trySend(Unit)
    }

    fun snapshot(): List<SeasonJob> = synchronized(lock) { jobs }

    fun job(imdb: String, season: Int): SeasonJob? = find(SeasonRules.jobId(imdb, season))

    private fun find(jobId: String): SeasonJob? = synchronized(lock) { jobs.firstOrNull { it.id == jobId } }

    /** True while there is work that should keep the TV awake and restart after boot. */
    fun hasPendingWork(): Boolean = snapshot().any { it.runnable }

    /** True while some job can move without anyone touching the TV. */
    fun needsAwake(): Boolean {
        val now = System.currentTimeMillis()
        return snapshot().any {
            it.runnable && SeasonRules.hasReady(it, now) &&
                !(it.state == JobState.WAITING && it.reason in STUCK)
        }
    }

    /** Release times of the followed episodes that still have no source. */
    fun awaitedReleases(): List<Long> = snapshot()
        .filter { it.runnable && !(it.state == JobState.WAITING && it.reason in STUCK) }
        .flatMap { it.episodes }
        .filter { it.state == EpisodeState.PENDING }
        .mapNotNull { it.releasedAt }

    /** The next time a followed episode without a source is worth asking about. */
    fun nextRetryAt(now: Long): Long? = snapshot()
        .filter { it.state != JobState.PAUSED }
        .flatMap { it.episodes }
        .filter { it.state == EpisodeState.PENDING }
        .mapNotNull { it.nextTryAt?.takeIf { at -> at > now } }
        .minOrNull()

    /** True when an unfinished season job covers this `tt…:season:episode`. */
    fun ownsEpisode(episodeId: String): Boolean {
        val parts = episodeId.split(":")
        if (parts.size < 3) return false
        val season = parts[1].toIntOrNull() ?: return false
        // A partial job only covers the episodes it holds.
        return job(parts[0], season)?.let {
            !it.finished && (!it.partial || it.episode(episodeId) != null)
        } == true
    }

    fun notificationLine(): String? {
        val now = System.currentTimeMillis()
        val job = snapshot().firstOrNull { it.runnable && SeasonRules.hasReady(it, now) } ?: return null
        val count = if (job.listed) "${job.done}/${job.episodes.size}" else "…"
        val waiting = if (job.state == JobState.WAITING) " · waiting: ${job.reason}" else ""
        return "Season ${job.season}: $count$waiting"
    }

    // ---- requests from the viewer

    /** The season row was played: create the job, or put a stopped one back to work. */
    fun request(context: Context, imdb: String, season: Int) {
        load(context)
        val dir = Prefs.cacheDirPath(context) ?: return
        val id = SeasonRules.jobId(imdb, season)
        synchronized(lock) {
            val existing = jobs.firstOrNull { it.id == id }
            if (existing == null || (existing.finished && existing.dir != dir)) {
                // A finished season asked for on a new drive starts over there.
                commit(jobs.filter { it.id != id } + SeasonJob(imdb = imdb, season = season, dir = dir))
            } else {
                val again = SeasonRules.requestedAgain(existing)
                if (again != existing) replace(recheck(again))
            }
        }
        holdUntil = 0
        start(context)
        kick()
    }

    /** New episodes of a followed series. False when there is no drive to put them on. */
    fun addFollowed(context: Context, imdb: String, title: String, releases: List<Release>): Boolean {
        load(context)
        val dir = Prefs.cacheDirPath(context) ?: return false
        synchronized(lock) {
            releases.groupBy { it.no.season }.forEach { (season, episodes) ->
                val id = SeasonRules.jobId(imdb, season)
                val existing = jobs.firstOrNull { it.id == id }
                val updated = SeasonRules.followed(existing, imdb, season, dir, title, episodes)
                if (updated != existing) commit(jobs.filter { it.id != id } + updated)
            }
        }
        kick()
        return true
    }

    fun pause(jobId: String) {
        change(jobId) { SeasonRules.paused(it, "by you") }
        DownloadEngine.stopSeasonRun("season paused") { key -> owns(jobId, key) }
        kick()
    }

    fun resume(jobId: String) {
        change(jobId) { SeasonRules.resumed(it) }
        holdUntil = 0
        kick()
    }

    fun retry(jobId: String) {
        change(jobId) { recheck(SeasonRules.retried(it)) }
        holdUntil = 0
        kick()
    }

    /** Forget the job. Finished episodes stay on the drive, partial ones are dropped. */
    fun cancel(jobId: String) {
        val job = synchronized(lock) {
            val found = jobs.firstOrNull { it.id == jobId } ?: return
            commit(jobs - found)
            found
        }
        // Following must not queue again what was just cancelled.
        Follows.handled(job.imdb, job.episodes.map { EpisodeNo(job.season, it.number) })
        val keys = job.episodes.filter { it.state != EpisodeState.DONE }.mapNotNull { it.cacheKey }.toSet()
        DownloadEngine.stopSeasonRun("season cancelled") { it in keys }
        keys.forEach { discardPartial(job.dir, it) }
        kick()
    }

    /** An episode counts as done only while its file is there; check before redoing a job. */
    private fun recheck(job: SeasonJob): SeasonJob {
        val context = appContext ?: return job
        if (job.dir != Prefs.cacheDirPath(context) || !File(job.dir).isDirectory) return job
        val complete = LocalLibrary.scan(context).filter { it.complete }.map { it.id }.toSet()
        return job.copy(
            episodes = job.episodes.map {
                if (it.state == EpisodeState.DONE && it.id !in complete) {
                    SeasonEpisode(it.id, it.number)
                } else {
                    it
                }
            },
        )
    }

    // ---- events from the rest of the app

    fun onPreempted(cacheKey: String) = changeOwner(cacheKey) { job, episode ->
        SeasonRules.preempted(job, episode.id)
    }

    fun onUserStopped(cacheKey: String) = changeOwner(cacheKey) { job, _ ->
        SeasonRules.paused(job, "cancelled in the app")
    }

    /** Files deleted from /settings are not fetched again until the season is asked for. */
    fun onDeleted(cacheKeys: List<String>) {
        cacheKeys.forEach { key ->
            val entryId = CacheRegistry.get(key)?.id
            synchronized(lock) {
                jobs.forEach { job ->
                    job.episodes
                        .firstOrNull {
                            it.cacheKey == key || (it.state != EpisodeState.DONE && it.id == entryId)
                        }
                        ?.let { replace(SeasonRules.removed(find(job.id) ?: job, it.id)) }
                }
            }
        }
        kick()
    }

    /** "Delete cache" wipes the drive on purpose, so nothing is downloaded back on its own. */
    fun onAllDeleted(dir: String) {
        synchronized(lock) {
            commit(
                jobs.map { job ->
                    if (job.dir != dir) {
                        job
                    } else {
                        val wiped = job.episodes
                            .filter { it.state == EpisodeState.DONE }
                            .fold(job) { acc, e -> SeasonRules.removed(acc, e.id) }
                        SeasonRules.paused(wiped, "files deleted")
                    }
                },
            )
        }
    }

    /** A download started by this queue ended on its own. */
    fun onRunEnded(
        entry: CacheEntry,
        completed: Boolean,
        noSpace: Boolean,
        tooLarge: Boolean,
        driveLost: Boolean,
    ) {
        val context = appContext ?: return
        val (job, episode) = owner(entry.cacheKey) ?: return
        if (completed) {
            val hash = SeasonSources.infoHash(LocalLibrary.toStreamItem(entry))
            change(job.id) { SeasonRules.succeeded(it, episode.id, entry.cacheKey, hash) }
            return
        }
        // Decided here, not from runMark: asking around takes long enough for it to be reset.
        if (driveLost) {
            holdUntil = SystemClock.uptimeMillis() + RETRY_MS
            change(job.id) { SeasonRules.waiting(it, Conditions.DRIVE_DROPPED) }
            return
        }
        if (noSpace) {
            change(job.id) { SeasonRules.paused(it, "not enough space on the drive") }
            return
        }
        if (tooLarge) {
            val identity = SeasonSources.identity(LocalLibrary.toStreamItem(entry))
            change(job.id) { SeasonRules.oversized(it, episode.id, identity) }
            discardPartial(job.dir, entry.cacheKey)
            return
        }
        sourceFailed(context, job.id, episode.id, entry, entry.lastError ?: "download failed")
    }

    private fun sourceFailed(
        context: Context,
        jobId: String,
        episodeId: String,
        entry: CacheEntry,
        error: String,
    ) {
        val job = find(jobId) ?: return
        // Not the source's fault: wait, and leave the candidate for later.
        val blocked = blockedReason(context, job) ?: offlineReason(context) ?: interruption()
        if (blocked != null) {
            holdUntil = SystemClock.uptimeMillis() + RETRY_MS
            change(jobId) { SeasonRules.waiting(it, blocked) }
            return
        }
        Log.w(TAG, "source failed for $episodeId: $error")
        val identity = SeasonSources.identity(LocalLibrary.toStreamItem(entry))
        change(jobId) { SeasonRules.sourceFailed(it, episodeId, identity, error) }
        discardPartial(job.dir, entry.cacheKey)
    }

    // ---- the loop

    /** Advances the queue until something is downloading or nothing can move. */
    private fun step() {
        val context = appContext ?: return
        if (SystemClock.uptimeMillis() < holdUntil) return
        for (jobId in snapshot().filter { it.runnable }.map { it.id }) {
            while (true) {
                val job = find(jobId)
                    ?.takeIf { it.runnable && SeasonRules.hasReady(it, System.currentTimeMillis()) }
                    ?: break
                val blocked = blockedReason(context, job)
                if (blocked != null) {
                    change(jobId) { SeasonRules.waiting(it, blocked) }
                    break
                }
                if (!job.listed) {
                    if (!list(context, job)) break
                    continue
                }
                // One download at a time: whatever is running has priority over every job.
                if (DownloadEngine.isBusy()) return
                if (!advance(context, job)) break
            }
        }
    }

    /** Conditions checkable without asking any source. */
    private fun blockedReason(context: Context, job: SeasonJob): String? = when {
        Prefs.cacheDirPath(context) != job.dir -> OTHER_DIR
        // Never create the folder: that is how a season would land somewhere else.
        !File(job.dir).isDirectory -> NO_DRIVE
        !Conditions.isWritableDir(File(job.dir)) -> READ_ONLY
        !hasNetwork(context) -> "no network"
        else -> null
    }

    private fun hasNetwork(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val active = manager.activeNetwork ?: return false
        return manager.getNetworkCapabilities(active)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun interruption(): String? {
        PowerWatch.checkSuspend()
        return Conditions.interruption(runMark, PowerWatch.mark())
    }

    /** A connected TV can still be offline: ask whether any configured addon answers at all. */
    private fun offlineReason(context: Context): String? {
        val upstreams = AddonConfig.load(context).upstreams()
        if (upstreams.isEmpty()) return NO_ADDON
        val reachable = upstreams.any { upstream ->
            runCatching {
                client.newCall(Request.Builder().url(upstream.manifestUrl).build()).execute().use { true }
            }.getOrDefault(false)
        }
        return if (reachable) null else "cannot reach the add-ons (internet?)"
    }

    private fun list(context: Context, job: SeasonJob): Boolean {
        val url = "https://v3-cinemeta.strem.io/meta/series/${job.imdb}.json"
        val body = runCatching {
            client.newCall(Request.Builder().url(url).header("Accept", "application/json").build())
                .execute()
                .use { if (it.isSuccessful) it.body?.string() else null }
        }.getOrNull()
        val listing = body?.let {
            SeasonSources.parseCinemeta(it, job.imdb, job.season, System.currentTimeMillis())
        }
        if (listing == null) {
            change(job.id) { SeasonRules.waiting(it, "cannot load the episode list") }
            return false
        }
        if (listing.episodes.isEmpty() && job.episodes.isEmpty()) {
            change(job.id) { SeasonRules.paused(it, "no released episodes") }
            return false
        }
        change(job.id) { SeasonRules.listed(it, listing.title, listing.episodes) }
        return true
    }

    /** Works on the next episode. True when the loop should keep going with this job. */
    private fun advance(context: Context, job: SeasonJob): Boolean {
        val episode = SeasonRules.next(job) ?: return false
        val onDrive = LocalLibrary.forTitle(context, "series", episode.id)

        onDrive.firstOrNull { it.complete }?.let { found ->
            LocalLibrary.pin(found.file)
            CacheRegistry.registerLocal(found.copy(pinned = true))
            val hash = SeasonSources.infoHash(LocalLibrary.toStreamItem(found))
            // A partial left by another source of this episode is dead weight now.
            episode.cacheKey?.takeIf { it != found.cacheKey }?.let { discardPartial(job.dir, it) }
            change(job.id) { SeasonRules.succeeded(it, episode.id, found.cacheKey, hash) }
            return true
        }

        // Carry on with the partial we were on; an expired link just costs one fresh resolve.
        val partial = onDrive.firstOrNull { it.cacheKey == episode.cacheKey && it.url.isNotBlank() }
        val key = if (partial != null) {
            CacheRegistry.registerLocal(partial)
            partial.cacheKey
        } else {
            val stream = resolve(context, job, episode) ?: return find(job.id)?.state == JobState.ACTIVE
            CacheRegistry.register(stream, "series", episode.id)
            stream.cacheKey
        }
        CacheRegistry.attachCachePath(context, key)
        val entry = CacheRegistry.get(key) ?: return false
        if (entry.isTorrent && !Prefs.allowTorrents(context)) {
            change(job.id) { SeasonRules.waiting(it, TORRENTS_OFF) }
            return false
        }
        entry.pinned = true

        change(job.id) { SeasonRules.started(it, episode.id, key) }
        runMark = PowerWatch.mark()
        val started = DownloadEngine.startSeason(context, key) {
            !stopped && find(job.id)?.let {
                it.state == JobState.ACTIVE && it.episode(episode.id)?.cacheKey == key
            } == true
        }
        if (!started) change(job.id) { SeasonRules.preempted(it, episode.id) }
        return false
    }

    /**
     * Asks the addons now rather than when the job was made, because debrid links expire.
     * Null means the job was updated: either it is waiting or the episode was given up.
     */
    private fun resolve(context: Context, job: SeasonJob, episode: SeasonEpisode): StreamItem? {
        runMark = PowerWatch.mark()
        val report = FetchReport()
        val streams = UpstreamFetcher(context).fetchAll("series", episode.id, report)
        if (streams.isEmpty()) {
            val offline = offlineReason(context) ?: interruption()
            val why = NoSource(
                offline = offline,
                requestFailed = report.failed > 0,
                torrentsOnly = report.torrentsSkipped > 0,
                empty = true,
            )
            if (offline != null || why.requestFailed) holdUntil = SystemClock.uptimeMillis() + RETRY_MS
            change(job.id) { SeasonRules.noSource(it, episode.id, why) }
            if (find(job.id)?.episode(episode.id)?.nextTryAt != null) Follows.schedule(context)
            return null
        }
        val cfg = AddonConfig.load(context)
        val limit = Filesystems.limitFor(job.dir)
        val fitting = streams.filterNot {
            SeasonSources.identity(it) in episode.tooLarge || Filesystems.knownTooLarge(it, limit)
        }
        val ordered = TvStreamOrder.buildOrdered(
            allStreams = fitting,
            quality = cfg.streamQuality,
            enabledDebrid = cfg.debridServices,
            completeResults = true,
            maxFitBytes = if (StorageMode.isInternal(context)) StorageMode.roomBytesForNewFile(context) else 0L,
        ).picks.filter { AutoNextEpisode.usablePick(context, it) }.map { it.stream }

        val choice = SeasonSources.choose(ordered, job.infoHash, episode.tried)
        if (choice == null) {
            change(job.id) {
                SeasonRules.noSource(it, episode.id, NoSource(allTooLarge = fitting.isEmpty()))
            }
        }
        return choice
    }

    private suspend fun watchStalls() {
        var key: String? = null
        var bytes = 0L
        // uptimeMillis: time spent suspended is not time the source was silent.
        var since = SystemClock.uptimeMillis()
        while (true) {
            delay(RETRY_MS)
            val active = DownloadEngine.activeKey()
            val entry = active?.let { CacheRegistry.get(it) }
            val now = SystemClock.uptimeMillis()
            // Torrents have their own stall timeout.
            if (entry == null || entry.isTorrent || active != key || entry.downloadedBytes != bytes) {
                key = active
                bytes = entry?.downloadedBytes ?: 0L
                since = now
                continue
            }
            if (now - since < HTTP_STALL_MS) continue
            val (job, episode) = owner(entry.cacheKey) ?: continue
            if (episode.state != EpisodeState.DOWNLOADING) continue
            DownloadEngine.stopSeasonRun("source stopped responding") { it == entry.cacheKey }
            appContext?.let { sourceFailed(it, job.id, episode.id, entry, "the source stopped responding") }
            since = now
            kick()
        }
    }

    // ---- state helpers

    private fun discardPartial(dir: String, cacheKey: String) {
        if (DownloadEngine.activeKey() == cacheKey) return
        val prefix = CachePaths.safeName(cacheKey)
        val files = File(dir).listFiles()?.filter { it.name.startsWith("$prefix.") }.orEmpty()
        files.filter { it.name.endsWith(".part") }.forEach {
            it.delete()
            CacheRegistry.markEvicted(cacheKey)
        }
        // A source that failed before sending anything leaves only its sidecar behind.
        files.filter { it.name.endsWith(Pinning.META_SUFFIX) }
            .map { File(it.path.removeSuffix(Pinning.META_SUFFIX)) }
            .filter { !it.exists() && !File(it.path + ".part").exists() }
            .forEach { LocalLibrary.deleteMeta(it) }
    }

    private fun owner(cacheKey: String): Pair<SeasonJob, SeasonEpisode>? {
        for (job in snapshot()) {
            val episode = job.episodes.firstOrNull { it.cacheKey == cacheKey }
            if (episode != null) return job to episode
        }
        return null
    }

    private fun owns(jobId: String, cacheKey: String): Boolean =
        find(jobId)?.episodes?.any { it.cacheKey == cacheKey } == true

    private fun changeOwner(cacheKey: String, transform: (SeasonJob, SeasonEpisode) -> SeasonJob) {
        synchronized(lock) {
            val (job, episode) = owner(cacheKey) ?: return
            if (episode.state == EpisodeState.DONE) return
            replace(transform(job, episode))
        }
    }

    private fun change(jobId: String, transform: (SeasonJob) -> SeasonJob) {
        synchronized(lock) {
            val job = jobs.firstOrNull { it.id == jobId } ?: return
            replace(transform(job))
        }
    }

    /** Caller holds [lock]. */
    private fun replace(job: SeasonJob) {
        commit(jobs.map { if (it.id == job.id) job else it })
    }

    /** Caller holds [lock]. */
    private fun commit(updated: List<SeasonJob>) {
        if (updated == jobs) return
        jobs = updated
        runCatching { store?.save(updated) }.onFailure { Log.e(TAG, "could not save the queue", it) }
    }
}
