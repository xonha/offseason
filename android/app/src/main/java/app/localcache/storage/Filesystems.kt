package app.localcache.storage

import app.localcache.model.StreamItem
import app.localcache.stream.DebridRules
import java.io.File

/*
 * Which filesystem really holds the cache, and the largest file it takes. No Android here.
 */
object Filesystems {

    /** FAT32 stores a file size in 32 bits. */
    const val FAT_MAX_BYTES = 4L * 1024 * 1024 * 1024 - 1

    /**
     * Filesystem type behind [path], read from the text of /proc/mounts. Apps see removable
     * drives through a fuse layer; the real one is the /mnt/media_rw line of the same volume.
     */
    fun typeOf(path: String, mounts: String): String? {
        val table = mounts.lineSequence()
            .mapNotNull { line ->
                val parts = line.split(" ")
                if (parts.size < 4) null else parts[1].replace("\\040", " ") to parts[2]
            }
            .toList()
        val seen = table
            .filter { (point, _) -> point != "/" && (path == point || path.startsWith("$point/")) }
            .maxByOrNull { it.first.length }
            ?.second
        if (seen != null && seen !in LAYERS) return seen
        val volume = VOLUME.find(path)?.groupValues?.get(1) ?: return seen
        return table.lastOrNull { it.first == "/mnt/media_rw/$volume" }?.second ?: seen
    }

    fun maxFileBytes(fsType: String?): Long? = when (fsType?.lowercase()) {
        "vfat", "msdos", "fat", "fat32" -> FAT_MAX_BYTES
        else -> null
    }

    /** Largest file [dir] takes, or null when there is no limit worth checking. */
    fun limitFor(dir: String): Long? =
        runCatching { maxFileBytes(typeOf(dir, File("/proc/mounts").readText())) }.getOrNull()

    fun tooLarge(bytes: Long, limit: Long?): Boolean = limit != null && bytes > limit

    /** Judged from the size the addon prints; an unknown size is checked again later. */
    fun knownTooLarge(stream: StreamItem, limit: Long?): Boolean {
        val gb = DebridRules.parseSizeGb(stream) ?: return false
        return tooLarge((gb * 1024 * 1024 * 1024).toLong(), limit)
    }

    private val LAYERS = setOf("fuse", "sdcardfs", "esdfs")
    private val VOLUME = Regex("""^/storage/([^/]+)""")
}
