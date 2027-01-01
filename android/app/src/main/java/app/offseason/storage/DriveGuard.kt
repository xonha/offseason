package app.offseason.storage

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Notices a drive that went away during a download, even if it was back a second later: a file
 * opened before a remount keeps failing although its path works again. No Android here.
 *
 * The file is named after the download. One left behind says that its last run did not end
 * cleanly, which survives the process being killed, as Android does to it on some drops.
 *
 * [probe] throws once the file no longer reaches the drive.
 */
class DriveGuard(private val probe: () -> Unit, private val release: (keep: Boolean) -> Unit = {}) {
    /** Never goes back to false: the system reports a failed write only once. */
    private var lost = false
    private var closed = false

    /** Writes to the drive, which can block on a slow stick. True while the drive is there. */
    @Synchronized
    fun check(): Boolean {
        if (lost || closed) return !lost
        try {
            probe()
        } catch (e: IOException) {
            // A full drive is still there; the download handles that itself.
            lost = !isNoSpace(e.message)
        }
        return !lost
    }

    /** [keep] leaves the file behind, for a partial whose end is still not to be trusted. */
    @Synchronized
    fun close(keep: Boolean = false) {
        if (closed) return
        closed = true
        release(keep)
    }

    companion object {
        const val CHECK_MS = 3_000L

        /** How much of an HTTP partial to fetch again after a drop: it may never have landed. */
        const val UNSAFE_TAIL_BYTES = 64L * 1024 * 1024

        /** A folder, so the library listing, cleanup and size counting all pass over it. */
        private const val DIR = ".drive-guard"

        /** Android's wording (bionic), and the other common one where it differs. */
        private val DRIVE_ERRORS = listOf(
            "i/o error",
            "input/output error",
            "no such device",
            "no such file or directory",
            "transport endpoint is not connected",
            "read-only file system",
            "stale nfs file handle",
            "stale file handle",
        )

        fun isNoSpace(message: String?): Boolean = message != null &&
            (message.contains("ENOSPC") || message.contains("no space left", ignoreCase = true))

        /** An error that speaks of the drive, not of where the video came from. */
        fun isDriveError(message: String?): Boolean =
            message != null && DRIVE_ERRORS.any { message.contains(it, ignoreCase = true) }

        private fun guardFile(root: File, cacheKey: String) =
            File(File(root, DIR), CachePaths.safeName(cacheKey))

        /** True when the last run of this download did not end cleanly. Ask before [open]. */
        fun leftBehind(root: File, cacheKey: String): Boolean = guardFile(root, cacheKey).isFile

        /** Null when no file can be written in [root], which the download itself will report. */
        fun open(root: File, cacheKey: String): DriveGuard? = runCatching {
            val file = guardFile(root, cacheKey)
            val dir = File(root, DIR)
            dir.mkdir()
            forgetOrphans(root, dir)
            val handle = RandomAccessFile(file, "rw")
            // On the drive before the download writes, or a remount could roll it back.
            handle.write(0)
            handle.fd.sync()
            DriveGuard(
                probe = {
                    if (!file.exists()) throw IOException("the guard file is gone")
                    handle.seek(0)
                    handle.write(0)
                    handle.fd.sync()
                },
                release = { keep ->
                    runCatching { handle.close() }
                    if (!keep) {
                        file.delete()
                        dir.delete()
                    }
                },
            )
        }.getOrNull()

        /** Files left by downloads whose partial is gone mean nothing any more. */
        private fun forgetOrphans(root: File, dir: File) {
            // A drive that cannot be listed must not look like one without partials.
            val parts = root.list()?.filter { it.endsWith(".part") } ?: return
            dir.listFiles()
                ?.filter { left -> parts.none { it.startsWith("${left.name}.") } }
                ?.forEach { it.delete() }
        }

        /** Cuts the end of a partial, so that resuming fetches it again. */
        fun trimTail(part: File, bytes: Long = UNSAFE_TAIL_BYTES) {
            if (!part.exists()) return
            RandomAccessFile(part, "rw").use { it.setLength((it.length() - bytes).coerceAtLeast(0)) }
        }
    }
}
