package app.localcache.storage

import app.localcache.model.StreamItem
import app.localcache.torrent.MagnetLinks
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Which episodes a season has, and which source to try for each. No Android here. */
object SeasonSources {

    data class Listing(val title: String, val episodes: List<Pair<String, Int>>)

    /**
     * Released episodes of [season] from a Cinemeta series document, ascending.
     * Null when the document is not usable, so the caller retries instead of believing
     * the season is empty.
     */
    fun parseCinemeta(body: String, imdb: String, season: Int, nowMs: Long): Listing? {
        val meta = runCatching { JSONObject(body).getJSONObject("meta") }.getOrNull() ?: return null
        val videos = meta.optJSONArray("videos") ?: return null
        val now = utc(nowMs)
        val byNumber = sortedMapOf<Int, String>()
        for (i in 0 until videos.length()) {
            val v = videos.optJSONObject(i) ?: continue
            if (v.optInt("season", -1) != season) continue
            val number = v.optInt("episode", v.optInt("number", -1))
            if (number < 0) continue
            val released = v.optString("released").ifBlank { v.optString("firstAired") }
            // Both sides are ISO-8601 in UTC, so the text order is the time order.
            if (released.length >= 19 && released.take(19) > now) continue
            byNumber[number] = "$imdb:$season:$number"
        }
        return Listing(meta.optString("name"), byNumber.map { it.value to it.key })
    }

    private fun utc(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(ms))

    fun infoHash(stream: StreamItem): String? =
        if (stream.isTorrent) MagnetLinks.infoHashHex(stream.url) else null

    /**
     * Names a source the same way across fetches. A debrid link changes every time it is
     * resolved, so the cache key alone would let one dead release be tried forever.
     */
    fun identity(stream: StreamItem): String =
        infoHash(stream)?.let { "$it:${stream.fileIndex ?: -1}" }
            ?: "${stream.source}|${stream.label}"

    /**
     * The next source to try from [ordered] (already in preference order): the season pack
     * the previous episode came from when there is one, otherwise the first untried.
     */
    fun choose(ordered: List<StreamItem>, preferredHash: String?, tried: Collection<String>): StreamItem? {
        val untried = ordered.filter { identity(it) !in tried }
        return untried.firstOrNull { preferredHash != null && infoHash(it) == preferredHash }
            ?: untried.firstOrNull()
    }
}
