package app.localcache.storage

import org.json.JSONObject
import java.io.File

/** Which files the quota cleanup may touch. No Android here. */
object Pinning {
    const val META_SUFFIX = ".meta.json"

    /** Sidecars written before pinning existed have no flag and count as unpinned. */
    fun isPinned(sidecar: File): Boolean =
        runCatching { JSONObject(sidecar.readText()).optBoolean("pinned", false) }.getOrDefault(false)

    /** Files in [root] that may be deleted to make room, oldest first. */
    fun evictable(root: File, protectedPaths: Set<String>): List<File> =
        root.listFiles()
            ?.filter {
                it.isFile &&
                    it.absolutePath !in protectedPaths &&
                    !it.name.endsWith(META_SUFFIX) &&
                    !isPinned(File(it.absolutePath.removeSuffix(".part") + META_SUFFIX))
            }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()
}
