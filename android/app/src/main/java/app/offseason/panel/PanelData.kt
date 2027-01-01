package app.offseason.panel

import app.offseason.config.AddonConfig
import app.offseason.storage.Follow
import app.offseason.storage.SeasonJob

/* What the panel API reads, as plain data, so the JSON can be built and tested without Android. */

data class DownloadData(
    val key: String,
    /** Release or file name. */
    val release: String,
    /** "tt…:season:episode" for a series, the IMDb id for a movie. */
    val id: String?,
    val type: String?,
    val torrent: Boolean,
    val status: String,
    /** Bytes that can be played from the start of the file. */
    val readyBytes: Long,
    /** Pieces of a torrent that are in, in any order. */
    val verifiedBytes: Long,
    val totalBytes: Long,
    val bytesPerSec: Long,
    val peers: Int?,
)

data class PlaybackData(
    /** "idle", "local" or "streaming". */
    val mode: String,
    val title: String?,
    val detail: String,
)

data class StorageData(
    /** "usb", "internal" or "none". */
    val mode: String,
    val label: String?,
    val usedBytes: Long,
    val limitBytes: Long,
    val files: Int,
    val problem: String?,
)

data class StateData(
    val version: String,
    val download: DownloadData?,
    val playback: PlaybackData,
    val storage: StorageData,
    val engineError: String?,
    val jobs: List<SeasonJob>,
    val follows: List<Follow>,
    /** Percent of each episode file being downloaded, by cache key. */
    val progress: Map<String, Int>,
    /** Size of each known file, by cache key. */
    val sizes: Map<String, Long>,
    val series: Map<String, SeriesInfo>,
)

data class FileData(
    val key: String,
    val type: String,
    val id: String,
    val name: String,
    val bytes: Long,
    val totalBytes: Long,
    val progress: Int,
    /** "complete", "downloading", "paused", "queued", "error" or "incomplete". */
    val status: String,
    /** Part of a season: the automatic cleanup leaves it alone. */
    val pinned: Boolean,
)

data class LibraryData(
    val storage: StorageData,
    val files: List<FileData>,
    val series: Map<String, SeriesInfo>,
)

data class DriveData(
    val path: String,
    val label: String,
    val fsType: String?,
    val freeBytes: Long,
    val selected: Boolean,
)

data class ConfigData(
    val version: String,
    val snapshot: AddonConfig.Snapshot,
    val startWithTv: Boolean,
    val debugLog: Boolean,
    val storage: StorageData,
    val path: String?,
    val drives: List<DriveData>,
    val internalFreeBytes: Long,
    val internalWarning: String,
    val installUrl: String,
    val engineError: String?,
)

data class LogData(val enabled: Boolean, val text: String)
