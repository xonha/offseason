package app.localcache.server

import android.content.Context
import app.localcache.storage.Follows
import app.localcache.storage.SeasonQueue
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * `/season/<imdb>/<season>.mp4`, `/follow/<imdb>.mp4` and `/unfollow/<imdb>.mp4`: what the
 * rows added under an episode's streams play.
 *
 * Playing one is the request, and the player gets a static clip saying so. It is long on
 * purpose, so Stremio does not mark the episode as watched or move on to the next one.
 */
object SeasonClip {
    private val SEASON = Regex("""^/season/(tt\d+)/(\d{1,3})\.mp4$""")
    private val FOLLOW = Regex("""^/(follow|unfollow)/(tt\d+)\.mp4$""")

    private val cached = ConcurrentHashMap<String, ByteArray>()

    fun serve(context: Context, session: IHTTPSession): Response {
        val uri = session.uri.orEmpty()
        val asset: String
        val request: () -> Unit
        val season = SEASON.find(uri)
        val follow = FOLLOW.find(uri)
        if (season != null) {
            val (imdb, number) = season.destructured
            asset = "season-clip.mp4"
            request = { SeasonQueue.request(context, imdb, number.toInt()) }
        } else if (follow != null) {
            val (verb, imdb) = follow.destructured
            asset = "$verb-clip.mp4"
            request = {
                if (verb == "follow") Follows.follow(context, imdb) else Follows.unfollow(context, imdb)
            }
        } else {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "")
        }
        val bytes = cached.getOrPut(asset) { context.assets.open(asset).use { it.readBytes() } }
        val size = bytes.size.toLong()
        val range = ByteRange.parse(session.headers["range"], size)
        if (range == null) {
            return NanoHTTPD.newFixedLengthResponse(
                Response.Status.RANGE_NOT_SATISFIABLE,
                NanoHTTPD.MIME_PLAINTEXT,
                "",
            ).apply { addHeader("Content-Range", "bytes */$size") }
        }

        // Only the opening request counts: a player's later seeks must not undo a pause
        // or a cancel made from /settings while the clip is still on screen.
        if (session.method == Method.GET && range.start == 0L) request()

        return NanoHTTPD.newFixedLengthResponse(
            if (range.partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
            "video/mp4",
            ByteArrayInputStream(bytes, range.start.toInt(), range.length.toInt()),
            range.length,
        ).apply {
            addHeader("Accept-Ranges", "bytes")
            if (range.partial) addHeader("Content-Range", "bytes ${range.start}-${range.end}/$size")
            addHeader("Access-Control-Allow-Origin", "*")
            addHeader("Cache-Control", "no-store")
        }
    }
}
