package app.localcache.server

import android.content.Context
import app.localcache.storage.SeasonQueue
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import java.io.ByteArrayInputStream

/**
 * `/season/<imdb>/<season>.mp4` — what the "download the season" row plays.
 *
 * Playing it is the request: the job is created (or revived) and the player gets a long
 * static clip. It is long on purpose, so Stremio does not mark the episode as watched or
 * move on to the next one.
 */
object SeasonClip {
    private const val ASSET = "season-clip.mp4"
    private val PATH = Regex("""^/season/(tt\d+)/(\d{1,3})\.mp4$""")

    @Volatile
    private var cached: ByteArray? = null

    fun serve(context: Context, session: IHTTPSession): Response {
        val match = PATH.find(session.uri.orEmpty())
            ?: return NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "")
        val bytes = cached ?: context.assets.open(ASSET).use { it.readBytes() }.also { cached = it }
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
        if (session.method == Method.GET && range.start == 0L) {
            val (imdb, season) = match.destructured
            SeasonQueue.request(context, imdb, season.toInt())
        }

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
