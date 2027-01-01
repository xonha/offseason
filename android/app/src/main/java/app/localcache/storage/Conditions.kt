package app.localcache.storage

import java.io.File

/** What the device had been through at some instant, to compare before blaming a source. */
data class Mark(val sleptMs: Long, val networkLosses: Int)

object Conditions {
    /** Smaller differences are clock jitter, not a suspend. */
    const val SUSPEND_MIN_MS = 5_000L

    /** True when the device suspended or lost the network somewhere between the two marks. */
    fun interrupted(since: Mark, now: Mark): Boolean =
        now.sleptMs - since.sleptMs > SUSPEND_MIN_MS || now.networkLosses > since.networkLosses

    /**
     * Writes a file to find out: a read-only mount (NTFS on many TVs) can still report the
     * folder as writable.
     */
    fun isWritableDir(dir: File): Boolean = runCatching {
        val probe = File.createTempFile("write-test", ".tmp", dir)
        try {
            probe.writeText("x")
        } finally {
            probe.delete()
        }
        true
    }.getOrDefault(false)
}
