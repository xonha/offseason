package app.offseason.storage

import java.util.Locale

/** What the panel shows for the active play session. */
object PlaybackStatus {
    const val IDLE_LINE = "Idle — ready for Stremio"

    const val IDLE = "idle"
    const val LOCAL = "local"
    const val STREAMING = "streaming"

    @Volatile
    private var cacheKey: String? = null

    @Volatile
    private var mode: String = IDLE

    @Volatile
    private var detail: String = ""


    fun markLocal(key: String, detail: String) {
        cacheKey = key
        mode = LOCAL
        this.detail = detail
    }

    fun markStreaming(key: String, detail: String) {
        cacheKey = key
        mode = STREAMING
        this.detail = detail
    }

    data class Now(val mode: String, val cacheKey: String?, val detail: String)

    /** The last thing a player asked for. */
    fun now(): Now = Now(mode, cacheKey, humanDetail(detail))

    private fun humanDetail(raw: String): String {
        if (raw.isBlank()) return ""
        val bytes = Regex("""serving bytes (\d+) on disk""")
            .find(raw)
            ?.groupValues
            ?.getOrNull(1)
            ?.toLongOrNull()
        if (bytes != null) {
            val mb = bytes / (1024.0 * 1024.0)
            return if (mb >= 1024) {
                "%.1f GB on disk".format(Locale.US, mb / 1024.0)
            } else {
                "%.0f MB on disk".format(Locale.US, mb)
            }
        }
        return raw
    }
}
