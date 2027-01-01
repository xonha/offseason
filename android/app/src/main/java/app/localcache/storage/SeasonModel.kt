package app.localcache.storage

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/*
 * Whole-season downloads: the data and its state transitions.
 *
 * Nothing here touches Android, so it is covered by plain JVM tests. [SeasonQueue] is the
 * part that talks to the network, the drive and the download engine.
 */

enum class EpisodeState {
    PENDING,
    DOWNLOADING,
    DONE,
    FAILED,
    /** The viewer deleted the file. Left alone until they ask for the season again. */
    REMOVED,
}

enum class JobState {
    ACTIVE,
    /** Held by something that is not the source's fault; retried on its own. */
    WAITING,
    /** Stays put until someone resumes it. */
    PAUSED,
}

data class SeasonEpisode(
    val id: String,
    val number: Int,
    val state: EpisodeState = EpisodeState.PENDING,
    /** Cache key of the source being downloaded, or of the finished file. */
    val cacheKey: String? = null,
    /** Identities of the sources that already failed. */
    val tried: List<String> = emptyList(),
    val error: String? = null,
    /** Identities of sources whose file the drive cannot hold. They are not failures. */
    val tooLarge: List<String> = emptyList(),
    /** Release time, set only on episodes queued by following the series. */
    val releasedAt: Long? = null,
    /** Wall clock time before which there is no point asking for a source again. */
    val nextTryAt: Long? = null,
)

/** Why there is no source to start for an episode right now. */
data class NoSource(
    /** Set when nothing could be asked at all. */
    val offline: String? = null,
    /** An addon did not answer the stream request, so an empty list proves nothing. */
    val requestFailed: Boolean = false,
    /** The addons only had torrents and torrents are off. */
    val torrentsOnly: Boolean = false,
    val allTooLarge: Boolean = false,
    /** The addons answered and listed nothing. */
    val empty: Boolean = false,
)

data class SeasonJob(
    val imdb: String,
    val season: Int,
    /** Storage folder when the job was created. The season never moves to another one. */
    val dir: String,
    val title: String = "",
    val state: JobState = JobState.ACTIVE,
    val reason: String? = null,
    /** False until the episode list has been fetched. */
    val listed: Boolean = false,
    val episodes: List<SeasonEpisode> = emptyList(),
    /** Info hash of the last episode that downloaded, to stay on the same season pack. */
    val infoHash: String? = null,
    /** Created by following: holds only new episodes until the whole season is asked for. */
    val partial: Boolean = false,
) {
    val id: String get() = SeasonRules.jobId(imdb, season)
    val done: Int get() = episodes.count { it.state == EpisodeState.DONE }
    val failed: Int get() = episodes.count { it.state == EpisodeState.FAILED }

    /** Nothing left to try. */
    val finished: Boolean
        get() = listed && episodes.none {
            it.state == EpisodeState.PENDING || it.state == EpisodeState.DOWNLOADING
        }

    val runnable: Boolean get() = state != JobState.PAUSED && !finished

    fun episode(episodeId: String): SeasonEpisode? = episodes.firstOrNull { it.id == episodeId }
}

object SeasonRules {
    const val MAX_CANDIDATES = 3
    const val ADDON_FAILED = "an add-on did not answer, retrying"
    const val TORRENTS_OFF = "torrents are turned off in settings"
    const val ALL_TOO_LARGE = "every source is over 4 GB and the drive is FAT32"
    const val NO_SOURCE_YET = "no source yet"

    private const val HOUR_MS = 60 * 60_000L
    private const val FAST_RETRY_UNTIL_MS = 48 * HOUR_MS
    private const val SLOW_RETRY_MS = 6 * HOUR_MS
    private const val GIVE_UP_AFTER_MS = 14 * 24 * HOUR_MS

    fun jobId(imdb: String, season: Int): String = "$imdb:$season"

    private fun SeasonJob.update(episodeId: String, change: (SeasonEpisode) -> SeasonEpisode): SeasonJob =
        copy(episodes = episodes.map { if (it.id == episodeId) change(it) else it })

    private fun SeasonJob.parkDownloading(): SeasonJob = copy(
        episodes = episodes.map {
            if (it.state == EpisodeState.DOWNLOADING) it.copy(state = EpisodeState.PENDING) else it
        },
    )

    /** Keeps what is already known about each episode and adds newly released ones. */
    fun listed(job: SeasonJob, title: String, numbers: List<Pair<String, Int>>): SeasonJob {
        val known = job.episodes.associateBy { it.id }
        val merged = numbers.map { (id, n) -> known[id] ?: SeasonEpisode(id, n) }
        val extra = job.episodes.filter { old -> merged.none { it.id == old.id } }
        return job.copy(
            title = title.ifBlank { job.title },
            listed = true,
            episodes = (merged + extra).sortedBy { it.number },
            state = if (job.state == JobState.PAUSED) JobState.PAUSED else JobState.ACTIVE,
            reason = if (job.state == JobState.PAUSED) job.reason else null,
        )
    }

    /**
     * Adds episodes released since the series was followed. Returns [existing] itself when it
     * already has all of them, whatever their state: a deleted one stays deleted.
     */
    fun followed(
        existing: SeasonJob?,
        imdb: String,
        season: Int,
        dir: String,
        title: String,
        releases: List<Release>,
    ): SeasonJob {
        val episodes = releases.map {
            val number = it.no.episode
            SeasonEpisode("$imdb:$season:$number", number, releasedAt = it.atMs)
        }
        if (existing == null || (existing.finished && existing.dir != dir)) {
            return SeasonJob(
                imdb = imdb,
                season = season,
                dir = dir,
                title = title,
                listed = true,
                episodes = episodes.sortedBy { it.number },
                partial = true,
            )
        }
        val added = episodes.filter { existing.episode(it.id) == null }
        if (added.isEmpty()) return existing
        val paused = existing.state == JobState.PAUSED
        return existing.copy(
            title = existing.title.ifBlank { title },
            episodes = (existing.episodes + added).sortedBy { it.number },
            state = if (paused) JobState.PAUSED else JobState.ACTIVE,
            reason = if (paused) existing.reason else null,
        )
    }

    /** Whether [episode] can be worked on at [now]. */
    private fun ready(episode: SeasonEpisode, now: Long): Boolean = when (episode.state) {
        EpisodeState.DOWNLOADING -> true
        // A next try further off than any schedule means the clock went backwards.
        EpisodeState.PENDING -> episode.nextTryAt.let { it == null || it <= now || it - now > SLOW_RETRY_MS }
        else -> false
    }

    /** False when a job is only waiting for a source to show up, or has nothing left. */
    fun hasReady(job: SeasonJob, now: Long): Boolean = !job.listed || job.episodes.any { ready(it, now) }

    /** Lowest numbered episode to work on, so a preempted one is picked up again first. */
    fun next(job: SeasonJob, now: Long = System.currentTimeMillis()): SeasonEpisode? =
        job.episodes.firstOrNull { ready(it, now) }

    /** When to ask again for a followed episode nobody has yet; null to give it up. */
    fun retryAt(releasedAt: Long, now: Long): Long? {
        val age = now - releasedAt
        return when {
            age < FAST_RETRY_UNTIL_MS -> now + HOUR_MS
            age < GIVE_UP_AFTER_MS -> now + SLOW_RETRY_MS
            else -> null
        }
    }

    fun started(job: SeasonJob, episodeId: String, cacheKey: String): SeasonJob =
        job.update(episodeId) {
            it.copy(state = EpisodeState.DOWNLOADING, cacheKey = cacheKey, error = null, nextTryAt = null)
        }
            .copy(state = JobState.ACTIVE, reason = null)

    fun succeeded(job: SeasonJob, episodeId: String, cacheKey: String, infoHash: String?): SeasonJob =
        job.update(episodeId) { it.copy(state = EpisodeState.DONE, cacheKey = cacheKey, error = null) }
            .copy(infoHash = infoHash ?: job.infoHash)

    /** One source failed: try another, or give the episode up after [MAX_CANDIDATES]. */
    fun sourceFailed(job: SeasonJob, episodeId: String, identity: String, error: String): SeasonJob =
        job.update(episodeId) {
            val tried = (it.tried + identity).distinct()
            it.copy(
                state = if (tried.size >= MAX_CANDIDATES) EpisodeState.FAILED else EpisodeState.PENDING,
                cacheKey = null,
                tried = tried,
                error = error,
            )
        }

    fun noCandidates(job: SeasonJob, episodeId: String, error: String, replace: Boolean = false): SeasonJob =
        job.update(episodeId) {
            it.copy(
                state = EpisodeState.FAILED,
                cacheKey = null,
                error = if (replace) error else it.error ?: error,
            )
        }

    /** The file will not fit on this drive: move to another source without burning one. */
    fun oversized(job: SeasonJob, episodeId: String, identity: String): SeasonJob =
        job.update(episodeId) {
            it.copy(state = EpisodeState.PENDING, cacheKey = null, tooLarge = (it.tooLarge + identity).distinct())
        }

    /** Waits when asking again can help; otherwise gives the episode up. */
    fun noSource(
        job: SeasonJob,
        episodeId: String,
        why: NoSource,
        now: Long = System.currentTimeMillis(),
    ): SeasonJob = when {
        why.offline != null -> waiting(job, why.offline)
        why.requestFailed -> waiting(job, ADDON_FAILED)
        why.torrentsOnly -> waiting(job, TORRENTS_OFF)
        why.allTooLarge -> noCandidates(job, episodeId, ALL_TOO_LARGE, replace = true)
        why.empty -> nothingListed(job, episodeId, now)
        else -> noCandidates(job, episodeId, "no usable source (torrents turned off?)")
    }

    /** A followed episode may simply be too new: leave it in line and ask again later. */
    private fun nothingListed(job: SeasonJob, episodeId: String, now: Long): SeasonJob {
        val retry = job.episode(episodeId)?.releasedAt?.let { retryAt(it, now) }
            ?: return noCandidates(job, episodeId, "no sources found")
        val paused = job.state == JobState.PAUSED
        return job.update(episodeId) {
            it.copy(state = EpisodeState.PENDING, cacheKey = null, error = NO_SOURCE_YET, nextTryAt = retry)
        }.copy(
            state = if (paused) JobState.PAUSED else JobState.ACTIVE,
            reason = if (paused) job.reason else null,
        )
    }

    /** The viewer played something else. The partial stays and the episode goes back in line. */
    fun preempted(job: SeasonJob, episodeId: String): SeasonJob =
        job.update(episodeId) {
            if (it.state == EpisodeState.DOWNLOADING) it.copy(state = EpisodeState.PENDING) else it
        }

    fun paused(job: SeasonJob, reason: String): SeasonJob =
        job.parkDownloading().copy(state = JobState.PAUSED, reason = reason)

    fun waiting(job: SeasonJob, reason: String): SeasonJob =
        if (job.state == JobState.PAUSED) job
        else job.parkDownloading().copy(state = JobState.WAITING, reason = reason)

    fun removed(job: SeasonJob, episodeId: String): SeasonJob =
        job.update(episodeId) {
            it.copy(state = EpisodeState.REMOVED, cacheKey = null, error = null)
        }

    fun resumed(job: SeasonJob): SeasonJob =
        if (job.state == JobState.PAUSED) job.copy(state = JobState.ACTIVE, reason = null) else job

    /** Start over on everything that is not on the drive, including deleted episodes. */
    fun retried(job: SeasonJob): SeasonJob = job.copy(
        state = JobState.ACTIVE,
        reason = null,
        // A partial job keeps to its own episodes: listing it would fetch the backlog.
        listed = job.partial,
        episodes = job.episodes.map {
            if (it.state == EpisodeState.FAILED || it.state == EpisodeState.REMOVED) {
                it.copy(
                    state = EpisodeState.PENDING,
                    tried = emptyList(),
                    tooLarge = emptyList(),
                    error = null,
                    cacheKey = null,
                    nextTryAt = null,
                )
            } else {
                it.copy(nextTryAt = null)
            }
        },
    )

    /** What asking for the season again from the player means for an existing job. */
    fun requestedAgain(job: SeasonJob): SeasonJob = when {
        job.partial -> retried(job.copy(partial = false))
        job.finished -> retried(job)
        job.state == JobState.PAUSED -> if (job.failed > 0) retried(job) else resumed(job)
        else -> job
    }

    fun describe(job: SeasonJob?, season: Int): String {
        if (job == null) return "Download all of season $season to the drive"
        val count = "${job.done}/${job.episodes.size}"
        val failures = if (job.failed > 0) " · ${job.failed} failed" else ""
        return when {
            job.finished && job.episodes.isNotEmpty() && job.done == job.episodes.size ->
                "✅ Complete on the drive"
            job.finished -> "Finished: $count on the drive$failures"
            job.state == JobState.PAUSED -> "Paused: ${job.reason ?: "by you"} · $count$failures"
            job.state == JobState.WAITING -> "Waiting: ${job.reason ?: "…"} · $count$failures"
            !job.listed -> "Preparing the episode list…"
            job.episodes.none { it.state == EpisodeState.DOWNLOADING } &&
                job.episodes.filter { it.state == EpisodeState.PENDING }.all { it.nextTryAt != null } ->
                "Waiting: $NO_SOURCE_YET · $count$failures"
            else -> "Downloading $count$failures"
        }
    }
}

/** The queue as one JSON file, written atomically so a power cut cannot leave half of it. */
class SeasonStore(private val file: File) {

    fun load(): List<SeasonJob> {
        if (!file.isFile) return emptyList()
        return try {
            val jobs = JSONObject(file.readText()).getJSONArray("jobs")
            (0 until jobs.length()).mapNotNull { runCatching { decode(jobs.getJSONObject(it)) }.getOrNull() }
        } catch (_: Exception) {
            // Keep the unreadable file for diagnosis instead of overwriting it with nothing.
            file.renameTo(File(file.path + ".corrupt"))
            emptyList()
        }
    }

    fun save(jobs: List<SeasonJob>) {
        val temp = File(file.path + ".tmp")
        val json = JSONObject().put("jobs", JSONArray(jobs.map { encode(it) })).toString()
        file.parentFile?.mkdirs()
        temp.outputStream().use { out ->
            out.write(json.toByteArray())
            out.fd.sync()
        }
        if (!temp.renameTo(file)) throw java.io.IOException("could not replace ${file.name}")
    }

    private fun encode(job: SeasonJob): JSONObject = JSONObject()
        .put("imdb", job.imdb)
        .put("season", job.season)
        .put("dir", job.dir)
        .put("title", job.title)
        .put("state", job.state.name)
        .put("reason", job.reason ?: "")
        .put("listed", job.listed)
        .put("infoHash", job.infoHash ?: "")
        .put("partial", job.partial)
        .put(
            "episodes",
            JSONArray(
                job.episodes.map { e ->
                    JSONObject()
                        .put("id", e.id)
                        .put("number", e.number)
                        .put("state", e.state.name)
                        .put("cacheKey", e.cacheKey ?: "")
                        .put("tried", JSONArray(e.tried))
                        .put("tooLarge", JSONArray(e.tooLarge))
                        .put("error", e.error ?: "")
                        .put("releasedAt", e.releasedAt ?: 0L)
                        .put("nextTryAt", e.nextTryAt ?: 0L)
                },
            ),
        )

    private fun decode(o: JSONObject): SeasonJob {
        val episodes = o.getJSONArray("episodes")
        return SeasonJob(
            imdb = o.getString("imdb"),
            season = o.getInt("season"),
            dir = o.getString("dir"),
            title = o.optString("title"),
            state = JobState.valueOf(o.getString("state")),
            reason = o.optString("reason").ifBlank { null },
            listed = o.optBoolean("listed"),
            infoHash = o.optString("infoHash").ifBlank { null },
            partial = o.optBoolean("partial"),
            episodes = (0 until episodes.length()).map { i ->
                val e = episodes.getJSONObject(i)
                fun strings(name: String): List<String> =
                    e.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
                val state = EpisodeState.valueOf(e.getString("state"))
                SeasonEpisode(
                    id = e.getString("id"),
                    number = e.getInt("number"),
                    // Whatever was mid-download when the process died goes back in line.
                    state = if (state == EpisodeState.DOWNLOADING) EpisodeState.PENDING else state,
                    cacheKey = e.optString("cacheKey").ifBlank { null },
                    tried = strings("tried"),
                    tooLarge = strings("tooLarge"),
                    error = e.optString("error").ifBlank { null },
                    releasedAt = e.optLong("releasedAt").takeIf { it > 0 },
                    nextTryAt = e.optLong("nextTryAt").takeIf { it > 0 },
                )
            },
        )
    }
}
