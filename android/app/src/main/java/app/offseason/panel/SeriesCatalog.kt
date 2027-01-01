package app.offseason.panel

import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** What the panel shows about a series: its name, poster and episode names. */
data class SeriesInfo(
    val name: String? = null,
    /** Loaded by the phone's browser, never by the TV. */
    val poster: String? = null,
    /** Episode names by "season:episode". */
    val episodes: Map<String, String> = emptyMap(),
    val fetchedAt: Long = 0,
    /** When the last attempt failed; what is known from before is kept. */
    val failedAt: Long = 0,
) {
    fun episodeName(season: Int, episode: Int): String? = episodes["$season:$episode"]
}

/**
 * Cinemeta metadata, kept in one small file. Reading never blocks: what is missing or old is
 * fetched on a background thread and shows up on a later poll. No Android here.
 */
class SeriesCatalog(
    private val file: File,
    private val fetch: (imdb: String) -> String?,
    private val now: () -> Long = System::currentTimeMillis,
    private val executor: Executor = Executors.newSingleThreadExecutor { Thread(it, "series-info").apply { isDaemon = true } },
) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, SeriesInfo>()
    private val pending = HashSet<String>()
    private var loaded = false

    fun get(imdb: String): SeriesInfo? = synchronized(lock) {
        load()
        entries[imdb]
    }

    /** Fetches, in the background, whatever is missing or due for a refresh. */
    fun want(imdbs: Collection<String>) {
        val due = synchronized(lock) {
            load()
            imdbs.filter { IMDB.matches(it) && isDue(entries[it]) && pending.add(it) }
        }
        due.forEach { imdb -> executor.execute { refresh(imdb) } }
    }

    private fun isDue(info: SeriesInfo?): Boolean = when {
        info == null -> true
        info.failedAt > 0 -> now() - info.failedAt >= RETRY_AFTER_MS
        else -> now() - info.fetchedAt >= REFRESH_AFTER_MS
    }

    private fun refresh(imdb: String) {
        val fresh = runCatching { fetch(imdb)?.let(::parse) }.getOrNull()
        synchronized(lock) {
            pending.remove(imdb)
            val old = entries.remove(imdb)
            entries[imdb] = fresh?.copy(fetchedAt = now()) ?: (old ?: SeriesInfo()).copy(failedAt = now())
            while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
            runCatching { save() }
        }
    }

    /** Caller holds [lock]. */
    private fun load() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        // Only a cache: an unreadable file is simply fetched again.
        runCatching {
            val all = JSONObject(file.readText()).getJSONObject("series")
            all.keys().forEach { imdb ->
                val o = all.getJSONObject(imdb)
                val episodes = o.optJSONObject("episodes")
                entries[imdb] = SeriesInfo(
                    name = o.optString("name").ifBlank { null },
                    poster = o.optString("poster").ifBlank { null },
                    episodes = episodes?.keys()?.asSequence()?.associateWith { episodes.getString(it) }.orEmpty(),
                    fetchedAt = o.optLong("fetchedAt"),
                    failedAt = o.optLong("failedAt"),
                )
            }
        }
    }

    /** Caller holds [lock]. */
    private fun save() {
        val all = JSONObject()
        entries.forEach { (imdb, info) ->
            all.put(
                imdb,
                JSONObject()
                    .put("name", info.name)
                    .put("poster", info.poster)
                    .put("episodes", JSONObject(info.episodes))
                    .put("fetchedAt", info.fetchedAt)
                    .put("failedAt", info.failedAt),
            )
        }
        val temp = File(file.path + ".tmp")
        temp.writeText(JSONObject().put("series", all).toString())
        temp.renameTo(file)
    }

    companion object {
        const val REFRESH_AFTER_MS = 24 * 60 * 60_000L
        const val RETRY_AFTER_MS = 60 * 60_000L
        private const val MAX_ENTRIES = 200
        private const val MAX_NAME = 200
        private val IMDB = Regex("""tt\d{1,12}""")

        /** Null when the document is not a Cinemeta series. */
        fun parse(body: String): SeriesInfo? {
            val meta = runCatching { JSONObject(body).getJSONObject("meta") }.getOrNull() ?: return null
            val videos = meta.optJSONArray("videos")
            val episodes = HashMap<String, String>()
            for (i in 0 until (videos?.length() ?: 0)) {
                val video = videos?.optJSONObject(i) ?: continue
                val season = video.optInt("season", -1)
                val number = video.optInt("episode", video.optInt("number", -1))
                val name = video.optString("name").ifBlank { video.optString("title") }.trim()
                if (season < 1 || number < 0 || name.isBlank()) continue
                episodes["$season:$number"] = name.take(MAX_NAME)
            }
            val name = meta.optString("name").trim().take(MAX_NAME).ifBlank { null }
            // The panel's content policy only lets the browser load https pictures.
            val poster = meta.optString("poster").trim().takeIf { it.startsWith("https://") }
            if (name == null && poster == null && episodes.isEmpty()) return null
            return SeriesInfo(name = name, poster = poster, episodes = episodes)
        }
    }
}
