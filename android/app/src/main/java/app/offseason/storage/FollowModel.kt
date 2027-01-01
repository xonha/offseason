package app.offseason.storage

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/*
 * Followed series: what counts as a new episode, and when to look again.
 *
 * Nothing here touches Android, so it is covered by plain JVM tests. [Follows] is the part
 * that talks to the network and the alarm clock.
 */

data class EpisodeNo(val season: Int, val episode: Int) : Comparable<EpisodeNo> {
    override fun compareTo(other: EpisodeNo): Int =
        compareValuesBy(this, other, { it.season }, { it.episode })
}

data class Release(val no: EpisodeNo, val atMs: Long)

data class Follow(
    val imdb: String,
    val title: String = "",
    /** Highest episode already out when followed. Null until a listing has been read. */
    val baseline: EpisodeNo? = null,
    /** Episodes never to queue again, whatever happened to them since. */
    val queued: Set<EpisodeNo> = emptySet(),
    val next: Release? = null,
    val checkedAt: Long = 0,
    val error: String? = null,
)

data class SeriesListing(val title: String, val releases: List<Release>)

object FollowRules {
    const val LISTING_FAILED = "cannot load the episode list"
    const val NO_DRIVE_SELECTED = "no drive selected"

    private const val CHECK_EVERY_MS = 6 * 60 * 60_000L
    private const val CHECK_AGAIN_MS = 60 * 60_000L
    private const val AFTER_RELEASE_MS = 5 * 60_000L
    private const val SOONEST_CHECK_MS = 10 * 60_000L
    private const val SOONEST_ALARM_MS = 60_000L
    private const val AWAIT_BEFORE_MS = 12 * 60 * 60_000L
    private const val AWAIT_AFTER_MS = 6 * 60 * 60_000L

    /**
     * Every dated episode of a Cinemeta series document, specials left out. Null when there
     * is none, so a broken answer cannot pass for a series that has not started.
     */
    fun parse(body: String): SeriesListing? {
        val meta = runCatching { JSONObject(body).getJSONObject("meta") }.getOrNull() ?: return null
        val videos = meta.optJSONArray("videos") ?: return null
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
        val releases = (0 until videos.length()).mapNotNull { i ->
            val v = videos.optJSONObject(i) ?: return@mapNotNull null
            val season = v.optInt("season", -1)
            val number = v.optInt("episode", v.optInt("number", -1))
            val date = v.optString("released").ifBlank { v.optString("firstAired") }
            if (season < 1 || number < 0 || date.length < 19) return@mapNotNull null
            val at = runCatching { format.parse(date.take(19))?.time }.getOrNull() ?: return@mapNotNull null
            Release(EpisodeNo(season, number), at)
        }
        return if (releases.isEmpty()) null else SeriesListing(meta.optString("name"), releases)
    }

    /** What a fresh listing says: the entry to keep, and the episodes to queue now. */
    fun apply(follow: Follow, listing: SeriesListing, now: Long): Pair<Follow, List<Release>> {
        val released = listing.releases.filter { it.atMs <= now }
        val baseline = follow.baseline ?: released.maxOfOrNull { it.no } ?: EpisodeNo(0, 0)
        val fresh = released
            .filter { it.no > baseline && it.no !in follow.queued }
            .distinctBy { it.no }
            .sortedBy { it.no }
        val next = listing.releases
            .filter { it.atMs > now && it.no > baseline }
            .minWithOrNull(compareBy<Release> { it.atMs }.thenBy { it.no })
        val updated = follow.copy(
            title = listing.title.ifBlank { follow.title },
            baseline = baseline,
            next = next,
            checkedAt = now,
            error = null,
        )
        return updated to fresh
    }

    /**
     * When the alarm should ring: at the next periodic check, just after the next release or
     * for the next source retry, whichever comes first. Null when there is nothing to do.
     */
    fun nextWake(follows: List<Follow>, retryAt: Long?, now: Long): Long? {
        val periodic = follows.minOfOrNull {
            it.checkedAt + if (it.error == null) CHECK_EVERY_MS else CHECK_AGAIN_MS
        }?.coerceIn(now + SOONEST_CHECK_MS, now + CHECK_EVERY_MS)
        val release = follows
            .mapNotNull { it.next?.atMs?.plus(AFTER_RELEASE_MS) }
            .filter { it > now }
            .minOrNull()
        val retry = retryAt?.coerceAtLeast(now + SOONEST_ALARM_MS)
        return listOfNotNull(periodic, release, retry).minOrNull()
    }

    /**
     * Whether to stay awake with the screen off for a release: from up to a night before it
     * until its sources have had some hours to show up. [releases] are the ones still wanted.
     * An alarm is not enough, because some TVs sleep through every alarm.
     */
    fun awaitsRelease(releases: List<Long>, now: Long): Boolean =
        releases.any { now in (it - AWAIT_BEFORE_MS)..(it + AWAIT_AFTER_MS) }

    /** In the TV's time zone. */
    fun time(ms: Long): String = SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US).format(Date(ms))

    fun describeNext(next: Release): String =
        "Next: season ${next.no.season} episode ${next.no.episode} · ${time(next.atMs)}"
}

/** The follow list and what happens to it. Network, queue and clock are handed in. */
class FollowTracker(private val store: FollowStore, private val now: () -> Long) {
    private val lock = Any()
    private var follows: List<Follow> = store.load()

    fun all(): List<Follow> = synchronized(lock) { follows }

    fun get(imdb: String): Follow? = all().firstOrNull { it.imdb == imdb }

    /** False when it was already followed: players repeat requests. */
    fun follow(imdb: String): Boolean = synchronized(lock) {
        if (follows.any { it.imdb == imdb }) {
            false
        } else {
            commit(follows + Follow(imdb))
            true
        }
    }

    fun unfollow(imdb: String) {
        synchronized(lock) { commit(follows.filter { it.imdb != imdb }) }
    }

    fun handled(imdb: String, episodes: List<EpisodeNo>) {
        synchronized(lock) { change(imdb) { it.copy(queued = it.queued + episodes) } }
    }

    /**
     * Reads the listing of each followed series, longest unchecked first, and queues what is
     * new. [queue] returning false leaves the episodes for the next check.
     */
    fun check(
        fetch: (String) -> String?,
        queue: (imdb: String, title: String, releases: List<Release>) -> Boolean,
        deadline: Long = Long.MAX_VALUE,
    ) {
        for (imdb in all().sortedBy { it.checkedAt }.map { it.imdb }) {
            if (now() > deadline) return
            val listing = fetch(imdb)?.let { FollowRules.parse(it) }
            // Held while queuing, so two checks or an unfollow cannot interleave.
            synchronized(lock) {
                change(imdb) { follow ->
                    if (listing == null) {
                        follow.copy(checkedAt = now(), error = FollowRules.LISTING_FAILED)
                    } else {
                        val (updated, fresh) = FollowRules.apply(follow, listing, now())
                        when {
                            fresh.isEmpty() -> updated
                            queue(imdb, updated.title, fresh) ->
                                updated.copy(queued = updated.queued + fresh.map { it.no })
                            else -> updated.copy(error = FollowRules.NO_DRIVE_SELECTED)
                        }
                    }
                }
            }
        }
    }

    /** Caller holds [lock]. */
    private fun change(imdb: String, transform: (Follow) -> Follow) {
        val follow = follows.firstOrNull { it.imdb == imdb } ?: return
        val updated = transform(follow)
        commit(follows.map { if (it.imdb == imdb) updated else it })
    }

    /** Caller holds [lock]. */
    private fun commit(updated: List<Follow>) {
        if (updated == follows) return
        follows = updated
        store.save(updated)
    }
}

/** The follow list as one JSON file, written the way the season queue is. */
class FollowStore(private val file: File) {

    fun load(): List<Follow> {
        if (!file.isFile) return emptyList()
        return try {
            val list = JSONObject(file.readText()).getJSONArray("follows")
            (0 until list.length()).mapNotNull { runCatching { decode(list.getJSONObject(it)) }.getOrNull() }
        } catch (_: Exception) {
            file.renameTo(File(file.path + ".corrupt"))
            emptyList()
        }
    }

    /** A failed write is not fatal: the list in memory stays right until the next one. */
    fun save(follows: List<Follow>) {
        runCatching {
            val temp = File(file.path + ".tmp")
            val json = JSONObject().put("follows", JSONArray(follows.map { encode(it) })).toString()
            file.parentFile?.mkdirs()
            temp.outputStream().use { out ->
                out.write(json.toByteArray())
                out.fd.sync()
            }
            if (!temp.renameTo(file)) throw java.io.IOException("could not replace ${file.name}")
        }
    }

    private fun encode(no: EpisodeNo): JSONObject =
        JSONObject().put("season", no.season).put("episode", no.episode)

    private fun decodeNo(o: JSONObject) = EpisodeNo(o.getInt("season"), o.getInt("episode"))

    private fun encode(follow: Follow): JSONObject = JSONObject()
        .put("imdb", follow.imdb)
        .put("title", follow.title)
        .putOpt("baseline", follow.baseline?.let { encode(it) })
        .put("queued", JSONArray(follow.queued.map { encode(it) }))
        .putOpt("next", follow.next?.let { encode(it.no).put("at", it.atMs) })
        .put("checkedAt", follow.checkedAt)
        .put("error", follow.error ?: "")

    private fun decode(o: JSONObject): Follow {
        val queued = o.optJSONArray("queued")
        return Follow(
            imdb = o.getString("imdb"),
            title = o.optString("title"),
            baseline = o.optJSONObject("baseline")?.let { decodeNo(it) },
            queued = queued?.let { a -> (0 until a.length()).map { decodeNo(a.getJSONObject(it)) }.toSet() }
                .orEmpty(),
            next = o.optJSONObject("next")?.let { Release(decodeNo(it), it.getLong("at")) },
            checkedAt = o.optLong("checkedAt"),
            error = o.optString("error").ifBlank { null },
        )
    }
}
