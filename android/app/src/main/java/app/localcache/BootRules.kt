package app.localcache

/** When the server may come up on its own. No Android here. */
object BootRules {
    /** A USB drive can take this long to mount after the TV powers on. */
    private const val DRIVE_SETTLE_MS = 3 * 60_000L

    fun startAtBoot(storageConfigured: Boolean, startWithTv: Boolean, stoppedByUser: Boolean): Boolean =
        storageConfigured && startWithTv && !stoppedByUser

    /**
     * Right after boot a missing cache folder usually means "not mounted yet", so another
     * drive must not be picked in its place.
     */
    fun mayRelocateDrive(uptimeMs: Long): Boolean = uptimeMs >= DRIVE_SETTLE_MS
}

/** Notices the cache folder showing up after the server was already running. */
class DriveWatch {
    private var was: Boolean? = null

    fun appeared(available: Boolean): Boolean {
        val appeared = was == false && available
        was = available
        return appeared
    }
}
