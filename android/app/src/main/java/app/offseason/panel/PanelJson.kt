package app.offseason.panel

import app.offseason.config.AddonConfig
import app.offseason.storage.EpisodeState
import app.offseason.storage.Follow
import app.offseason.storage.JobState
import app.offseason.storage.SeasonEpisode
import app.offseason.storage.SeasonJob
import app.offseason.storage.SeasonRules
import org.json.JSONArray
import org.json.JSONObject

/** The documents the API answers with. Absent values are sent as null, not left out. */
object PanelJson {
    private val EPISODE = Regex("""(tt\d+):(\d+):(\d+)""")

    private data class EpisodeId(val imdb: String, val season: Int, val episode: Int)

    private fun episodeId(id: String?): EpisodeId? {
        val match = EPISODE.matchEntire(id.orEmpty()) ?: return null
        val (imdb, season, episode) = match.destructured
        return EpisodeId(imdb, season.toIntOrNull() ?: return null, episode.toIntOrNull() ?: return null)
    }

    /** The series of a download or file, for the metadata lookup. */
    fun seriesOf(type: String?, id: String?): String? = if (type == "series") episodeId(id)?.imdb else null

    private fun JSONObject.orNull(name: String, value: Any?): JSONObject = put(name, value ?: JSONObject.NULL)

    private fun <T> array(items: List<T>, encode: (T) -> Any): JSONArray = JSONArray(items.map(encode))

    private fun percent(part: Long, total: Long): Int? =
        if (total > 0) (part * 100 / total).toInt().coerceIn(0, 100) else null

    fun state(data: StateData): JSONObject = JSONObject()
        .put("version", data.version)
        .orNull("engineError", data.engineError)
        .orNull("download", data.download?.let { download(it, data.series) })
        .put(
            "playback",
            JSONObject()
                .put("mode", data.playback.mode)
                .orNull("title", data.playback.title)
                .put("detail", data.playback.detail),
        )
        .put("storage", storage(data.storage))
        .put("seasons", array(data.jobs) { season(it, data) })
        .put("follows", array(data.follows) { follow(it, data.series[it.imdb]) })

    private fun download(d: DownloadData, series: Map<String, SeriesInfo>): JSONObject {
        val episode = if (d.type == "series") episodeId(d.id) else null
        val info = episode?.let { series[it.imdb] }
        return JSONObject()
            .put("key", d.key)
            .put("title", info?.name ?: d.release)
            .put("release", d.release)
            .orNull("season", episode?.season)
            .orNull("episode", episode?.episode)
            .orNull("episodeTitle", episode?.let { info?.episodeName(it.season, it.episode) })
            .orNull("poster", info?.poster)
            .put("torrent", d.torrent)
            .put("status", d.status)
            .orNull("percent", percent(maxOf(d.readyBytes, d.verifiedBytes), d.totalBytes))
            .orNull("playablePercent", percent(d.readyBytes, d.totalBytes))
            .put("downloadedBytes", maxOf(d.readyBytes, d.verifiedBytes))
            .put("totalBytes", d.totalBytes)
            .put("bytesPerSec", d.bytesPerSec)
            .orNull("peers", d.peers)
    }

    fun storage(s: StorageData): JSONObject = JSONObject()
        .put("mode", s.mode)
        .orNull("label", s.label)
        .put("usedBytes", s.usedBytes)
        .put("limitBytes", s.limitBytes)
        .put("files", s.files)
        .orNull("problem", s.problem)

    /** "preparing", "downloading", "queued", "waiting", "paused" or "finished", and why. */
    private fun seasonState(job: SeasonJob): Pair<String, String?> {
        val pending = job.episodes.filter { it.state == EpisodeState.PENDING }
        val downloading = job.episodes.any { it.state == EpisodeState.DOWNLOADING }
        return when {
            job.finished -> "finished" to null
            job.state == JobState.PAUSED -> "paused" to (job.reason ?: "by you")
            job.state == JobState.WAITING -> "waiting" to job.reason
            !job.listed -> "preparing" to null
            downloading -> "downloading" to null
            pending.isNotEmpty() && pending.all { it.nextTryAt != null } -> "waiting" to SeasonRules.NO_SOURCE_YET
            else -> "queued" to null
        }
    }

    private fun season(job: SeasonJob, data: StateData): JSONObject {
        val info = data.series[job.imdb]
        val (state, reason) = seasonState(job)
        return JSONObject()
            .put("id", job.id)
            .put("imdb", job.imdb)
            .put("season", job.season)
            .put("title", info?.name ?: job.title.ifBlank { job.imdb })
            .orNull("poster", info?.poster)
            .put("partial", job.partial)
            .put("state", state)
            .orNull("reason", reason)
            .put("paused", job.state == JobState.PAUSED)
            .put("done", job.done)
            .put("total", job.episodes.size)
            .put("failed", job.failed)
            .put("canRetry", job.failed > 0 || job.episodes.any { it.state == EpisodeState.REMOVED })
            .put("episodes", array(job.episodes) { episode(job, it, data) })
    }

    private fun episode(job: SeasonJob, e: SeasonEpisode, data: StateData): JSONObject = JSONObject()
        .put("number", e.number)
        .orNull("title", data.series[job.imdb]?.episodeName(job.season, e.number))
        .put(
            "state",
            when (e.state) {
                EpisodeState.PENDING -> "queued"
                EpisodeState.DOWNLOADING -> "downloading"
                EpisodeState.DONE -> "done"
                EpisodeState.FAILED -> "failed"
                EpisodeState.REMOVED -> "deleted"
            },
        )
        .orNull("progress", e.cacheKey?.takeIf { e.state == EpisodeState.DOWNLOADING }?.let { data.progress[it] ?: 0 })
        .orNull("bytes", e.cacheKey?.takeIf { e.state == EpisodeState.DONE }?.let { data.sizes[it] })
        .orNull("reason", e.error?.takeIf { e.state != EpisodeState.DONE })

    private fun follow(f: Follow, info: SeriesInfo?): JSONObject {
        val latest = (f.queued + listOfNotNull(f.baseline)).maxOrNull()?.takeIf { it.season > 0 }
        return JSONObject()
            .put("imdb", f.imdb)
            .put("title", info?.name ?: f.title.ifBlank { f.imdb })
            .orNull("poster", info?.poster)
            .orNull("latest", latest?.let { JSONObject().put("season", it.season).put("episode", it.episode) })
            .orNull(
                "next",
                f.next?.let {
                    JSONObject().put("season", it.no.season).put("episode", it.no.episode).put("at", it.atMs)
                },
            )
            .put("checkedAt", f.checkedAt)
            .orNull("error", f.error)
    }

    /** Series grouped by season, movies apart. */
    fun library(data: LibraryData): JSONObject {
        val byEpisode = data.files.map { it to if (it.type == "series") episodeId(it.id) else null }
        val series = byEpisode
            .filter { it.second != null }
            .groupBy { it.second!!.imdb }
            .map { (imdb, files) ->
                val info = data.series[imdb]
                val seasons = files.groupBy { it.second!!.season }.toSortedMap().map { (season, episodes) ->
                    JSONObject()
                        .put("season", season)
                        .put(
                            "files",
                            array(episodes.sortedBy { it.second!!.episode }) { (file, id) ->
                                file(file, id!!.episode, info?.episodeName(id.season, id.episode))
                            },
                        )
                }
                val title = info?.name ?: imdb
                title to JSONObject()
                    .put("imdb", imdb)
                    .put("title", title)
                    .orNull("poster", info?.poster)
                    .put("bytes", files.sumOf { it.first.bytes })
                    .put("seasons", JSONArray(seasons))
            }
            .sortedBy { it.first.lowercase() }
        val movies = byEpisode.filter { it.second == null }.map { it.first }.sortedBy { it.name.lowercase() }
        return JSONObject()
            .put("storage", storage(data.storage))
            .put("series", JSONArray(series.map { it.second }))
            .put("movies", array(movies) { file(it, null, null) })
    }

    private fun file(f: FileData, episode: Int?, title: String?): JSONObject = JSONObject()
        .put("key", f.key)
        .put("name", f.name)
        .orNull("episode", episode)
        .orNull("title", title)
        .put("bytes", f.bytes)
        .put("totalBytes", f.totalBytes)
        .put("progress", f.progress)
        .put("status", f.status)
        .put("pinned", f.pinned)

    fun config(data: ConfigData): JSONObject {
        val s = data.snapshot
        return JSONObject()
            .put("version", data.version)
            .put(
                "config",
                JSONObject()
                    .put("torrentioManifestUrls", JSONArray(s.torrentioManifestUrls))
                    .put("cometManifestUrls", JSONArray(s.cometManifestUrls))
                    .put("localCometManifestUrls", JSONArray(s.localCometManifestUrls))
                    .put("debridServices", JSONArray(s.debridServices))
                    .put("streamQuality", s.streamQuality)
                    .put("resultMode", s.resultMode)
                    .put("cacheMaxGb", s.cacheMaxGb)
                    .put("autoNextEpisode", s.autoNextEpisode)
                    .put("allowTorrents", s.allowTorrents)
                    .put("startWithTv", data.startWithTv)
                    .put("debugLog", data.debugLog),
            )
            .put("debridOptions", JSONArray(AddonConfig.ALL_DEBRID_SERVICES))
            .put("storage", storage(data.storage))
            .orNull("path", data.path)
            .put(
                "drives",
                array(data.drives) {
                    JSONObject()
                        .put("path", it.path)
                        .put("label", it.label)
                        .orNull("fsType", it.fsType)
                        .put("freeBytes", it.freeBytes)
                        .put("selected", it.selected)
                },
            )
            .put("internalFreeBytes", data.internalFreeBytes)
            .put("internalWarning", data.internalWarning)
            .put("installUrl", data.installUrl)
            .orNull("engineError", data.engineError)
    }

    fun log(data: LogData): JSONObject = JSONObject().put("enabled", data.enabled).put("text", data.text)
}
