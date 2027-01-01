package app.offseason.storage

import java.io.File

/** What the device had been through at some instant, to compare before blaming a source. */
data class Mark(val sleptMs: Long, val networkLosses: Int, val driveDrops: Int = 0)

object Conditions {
    /** Smaller differences are clock jitter, not a suspend. */
    const val SUSPEND_MIN_MS = 5_000L

    const val DRIVE_DROPPED = "the drive disconnected, retrying"

    /** What got in the way between the two marks that no source is to blame for, if anything. */
    fun interruption(since: Mark, now: Mark): String? = when {
        now.driveDrops > since.driveDrops -> DRIVE_DROPPED
        now.sleptMs - since.sleptMs > SUSPEND_MIN_MS || now.networkLosses > since.networkLosses ->
            "the TV slept or the network dropped, retrying"
        else -> null
    }

    /** True when the device suspended, lost the network or lost the drive between the two marks. */
    fun interrupted(since: Mark, now: Mark): Boolean = interruption(since, now) != null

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
