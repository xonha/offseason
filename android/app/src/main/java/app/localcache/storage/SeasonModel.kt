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
    const val ADDON_FAILED = "um addon não respondeu, tentando de novo"
    const val TORRENTS_OFF = "torrents desligados nas configurações"
    const val ALL_TOO_LARGE = "todas as fontes passam de 4 GB e o HD é FAT32"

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

    /** Lowest numbered unfinished episode, so a preempted one is picked up again first. */
    fun next(job: SeasonJob): SeasonEpisode? = job.episodes.firstOrNull {
        it.state == EpisodeState.PENDING || it.state == EpisodeState.DOWNLOADING
    }

    fun started(job: SeasonJob, episodeId: String, cacheKey: String): SeasonJob =
        job.update(episodeId) { it.copy(state = EpisodeState.DOWNLOADING, cacheKey = cacheKey, error = null) }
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
    fun noSource(job: SeasonJob, episodeId: String, why: NoSource): SeasonJob = when {
        why.offline != null -> waiting(job, why.offline)
        why.requestFailed -> waiting(job, ADDON_FAILED)
        why.torrentsOnly -> waiting(job, TORRENTS_OFF)
        why.allTooLarge -> noCandidates(job, episodeId, ALL_TOO_LARGE, replace = true)
        why.empty -> noCandidates(job, episodeId, "nenhuma fonte encontrada")
        else -> noCandidates(job, episodeId, "nenhuma fonte utilizável (torrents desligados?)")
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
        listed = false,
        episodes = job.episodes.map {
            if (it.state == EpisodeState.FAILED || it.state == EpisodeState.REMOVED) {
                it.copy(
                    state = EpisodeState.PENDING,
                    tried = emptyList(),
                    tooLarge = emptyList(),
                    error = null,
                    cacheKey = null,
                )
            } else {
                it
            }
        },
    )

    /** What asking for the season again from the player means for an existing job. */
    fun requestedAgain(job: SeasonJob): SeasonJob = when {
        job.finished -> retried(job)
        job.state == JobState.PAUSED -> if (job.failed > 0) retried(job) else resumed(job)
        else -> job
    }

    fun describe(job: SeasonJob?, season: Int): String {
        if (job == null) return "Baixar a temporada $season inteira no HD"
        val count = "${job.done}/${job.episodes.size}"
        val failures = if (job.failed > 0) " · ${job.failed} com falha" else ""
        return when {
            job.finished && job.episodes.isNotEmpty() && job.done == job.episodes.size ->
                "✅ Completa no HD"
            job.finished -> "Concluída: $count no HD$failures"
            job.state == JobState.PAUSED -> "Pausada: ${job.reason ?: "pelo usuário"} · $count$failures"
            job.state == JobState.WAITING -> "Aguardando: ${job.reason ?: "…"} · $count$failures"
            !job.listed -> "Preparando a lista de episódios…"
            else -> "Baixando $count$failures"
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
                )
            },
        )
    }
}
