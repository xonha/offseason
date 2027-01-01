package app.localcache.server

/** The single-range subset of HTTP Range that video players send. */
data class ByteRange(val start: Long, val end: Long, val partial: Boolean) {
    val length: Long get() = end - start + 1

    companion object {
        /** Null when the range cannot be satisfied (HTTP 416). */
        fun parse(header: String?, size: Long): ByteRange? {
            val all = ByteRange(0, size - 1, false)
            val spec = header?.trim()?.removePrefix("bytes=")?.substringBefore(',')?.trim() ?: return all
            val dash = spec.indexOf('-')
            if (dash < 0) return all
            val first = spec.substring(0, dash).trim().toLongOrNull()
            val last = spec.substring(dash + 1).trim().toLongOrNull()
            return when {
                first != null -> {
                    if (first >= size || (last != null && last < first)) null
                    else ByteRange(first, minOf(last ?: (size - 1), size - 1), true)
                }
                // "bytes=-500" means the last 500 bytes.
                last != null && last > 0 -> ByteRange(maxOf(0, size - last), size - 1, true)
                else -> null
            }
        }
    }
}
