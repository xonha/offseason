/*
 * Memory limits for constrained devices adapted from TorrentTuning in
 * https://github.com/morad3741/Local-Cache (MIT, Copyright (c) 2026 heroiamarelo1).
 */
package app.localcache.torrent

/** How much libtorrent may hold in memory. No Android here. */
data class TorrentTuning(
    val connections: Int,
    val diskQueueBytes: Int,
    val receiveBufferBytes: Int,
    /** In 16 KiB blocks. */
    val checkingBlocks: Int,
    val peerList: Int,
    val aioThreads: Int,
    val hashingThreads: Int,
) {
    companion object {
        private const val LOW_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
        private const val LOW_HEAP_BYTES = 192L * 1024 * 1024

        /** Null on a device with memory to spare, which keeps the usual settings. */
        fun forDevice(totalMemoryBytes: Long, heapLimitBytes: Long, cores: Int): TorrentTuning? {
            val constrained = totalMemoryBytes in 1..LOW_TOTAL_BYTES || heapLimitBytes in 1..LOW_HEAP_BYTES
            if (!constrained) return null
            return TorrentTuning(
                connections = 40,
                diskQueueBytes = 4 * 1024 * 1024,
                receiveBufferBytes = 256 * 1024,
                checkingBlocks = 256,
                peerList = 2048,
                aioThreads = if (cores <= 2) 1 else 2,
                hashingThreads = 1,
            )
        }
    }
}

/**
 * How long a torrent has gone without giving anything. Reading back what is already on the
 * drive is not waiting for the swarm, so that time does not count.
 */
internal class PumpClock(now: Long) {
    private var startedAt = now
    private var progressAt = now
    private var best = -1L

    /** Milliseconds without a first byte and without any progress. */
    data class Idle(val sinceStart: Long, val sinceProgress: Long)

    fun tick(now: Long, contiguous: Long, checking: Boolean): Idle {
        if (checking) {
            startedAt = now
            progressAt = now
        }
        if (contiguous > best) {
            best = contiguous
            progressAt = now
        }
        return Idle(if (contiguous <= 0) now - startedAt else 0L, now - progressAt)
    }
}
