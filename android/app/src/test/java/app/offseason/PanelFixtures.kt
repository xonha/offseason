package app.offseason

import app.offseason.config.AddonConfig
import app.offseason.panel.ConfigData
import app.offseason.panel.DownloadData
import app.offseason.panel.DriveData
import app.offseason.panel.FileData
import app.offseason.panel.LibraryData
import app.offseason.panel.LogData
import app.offseason.panel.PanelJson
import app.offseason.panel.PlaybackData
import app.offseason.panel.SeriesInfo
import app.offseason.panel.StateData
import app.offseason.panel.StorageData
import app.offseason.storage.EpisodeNo
import app.offseason.storage.EpisodeState
import app.offseason.storage.Follow
import app.offseason.storage.JobState
import app.offseason.storage.Release
import app.offseason.storage.SeasonEpisode
import app.offseason.storage.SeasonJob
import org.json.JSONObject

/**
 * Sample data for the API. The documents built from it are the files tools/panel_dev.py serves,
 * so the page is developed against what the app really sends.
 */
object PanelFixtures {
    private const val GB = 1024L * 1024 * 1024
    private const val MB = 1024L * 1024
    private const val NOW = 1_798_790_400_000L
    private const val VERSION = "0.1.0"

    private val series = mapOf(
        "tt1748166" to SeriesInfo(
            name = "Pioneer One",
            poster = "https://images.metahub.space/poster/small/tt1748166/img",
            episodes = mapOf(
                "1:1" to "Earthfall",
                "1:2" to "The Man from Mars",
                "1:3" to "Alone in the Night",
                "1:4" to "Triton",
                "1:5" to "Sea Change",
                "1:6" to "War of the World",
            ),
        ),
        "tt9000001" to SeriesInfo(
            name = "Night Shift Radio",
            episodes = mapOf("2:1" to "Dead Air", "2:2" to "Caller Unknown", "2:3" to "The Long Static"),
        ),
        "tt9000002" to SeriesInfo(name = "The Lighthouse Keepers"),
    )

    val storage = StorageData("usb", "SanDisk 32GB", 7222 * MB, 25 * GB, 6, null)

    private fun episode(
        number: Int,
        state: EpisodeState,
        key: String? = null,
        error: String? = null,
        nextTryAt: Long? = null,
    ) = SeasonEpisode("tt:$number", number, state, cacheKey = key, error = error, nextTryAt = nextTryAt)

    private val jobs = listOf(
        SeasonJob(
            imdb = "tt1748166",
            season = 1,
            dir = "/storage/USB",
            title = "Pioneer One",
            listed = true,
            episodes = listOf(
                episode(1, EpisodeState.DONE, "p1"),
                episode(2, EpisodeState.DONE, "p2"),
                episode(3, EpisodeState.DOWNLOADING, "p3"),
                episode(4, EpisodeState.FAILED, error = "no source found"),
                episode(5, EpisodeState.PENDING),
                episode(6, EpisodeState.REMOVED),
            ),
        ),
        SeasonJob(
            imdb = "tt9000001",
            season = 2,
            dir = "/storage/USB",
            title = "Night Shift Radio",
            state = JobState.PAUSED,
            reason = "drive is full",
            listed = true,
            episodes = listOf(
                episode(1, EpisodeState.DONE, "n1"),
                episode(2, EpisodeState.PENDING),
                episode(3, EpisodeState.PENDING),
            ),
        ),
        SeasonJob(
            imdb = "tt9000002",
            season = 1,
            dir = "/storage/USB",
            title = "The Lighthouse Keepers",
            listed = true,
            episodes = listOf(episode(1, EpisodeState.PENDING, nextTryAt = NOW), episode(2, EpisodeState.PENDING, nextTryAt = NOW)),
        ),
    )

    private val follows = listOf(
        Follow(
            imdb = "tt9000001",
            title = "Night Shift Radio",
            baseline = EpisodeNo(2, 3),
            next = Release(EpisodeNo(2, 4), NOW + 7 * 24 * 60 * 60_000L),
            checkedAt = NOW,
        ),
        Follow(imdb = "tt1748166", title = "Pioneer One", checkedAt = NOW, error = "Could not reach Cinemeta"),
    )

    val state = StateData(
        version = VERSION,
        download = DownloadData(
            key = "p3",
            release = "Pioneer.One.S01E03.720p.x264",
            id = "tt1748166:1:3",
            type = "series",
            torrent = true,
            status = "downloading",
            readyBytes = 240 * MB,
            verifiedBytes = 410 * MB,
            totalBytes = 700 * MB,
            bytesPerSec = 3 * MB + 512 * 1024,
            peers = 14,
        ),
        playback = PlaybackData("local", "Pioneer.One.S01E02.720p.x264", "512 MB on disk"),
        storage = storage,
        engineError = null,
        jobs = jobs,
        follows = follows,
        progress = mapOf("p3" to 58),
        sizes = mapOf("p1" to 690 * MB, "p2" to 702 * MB, "n1" to GB + 100 * MB),
        series = series,
    )

    val idleState = state.copy(
        download = null,
        playback = PlaybackData("idle", null, ""),
        storage = StorageData("none", null, 0, 25 * GB, 0, null),
        jobs = emptyList(),
        follows = emptyList(),
        progress = emptyMap(),
        sizes = emptyMap(),
        series = emptyMap(),
    )

    private fun file(
        key: String,
        id: String,
        name: String,
        bytes: Long,
        totalBytes: Long = bytes,
        status: String = "complete",
        pinned: Boolean = true,
        type: String = "series",
    ) = FileData(
        key, type, id, name, bytes, totalBytes,
        if (status == "complete") 100 else (bytes * 100 / totalBytes).toInt(), status, pinned,
    )

    val library = LibraryData(
        storage = storage,
        files = listOf(
            file("p2", "tt1748166:1:2", "Pioneer.One.S01E02.720p.x264", 702 * MB),
            file("p1", "tt1748166:1:1", "Pioneer.One.S01E01.720p.x264", 690 * MB),
            file("p3", "tt1748166:1:3", "Pioneer.One.S01E03.720p.x264", 410 * MB, 700 * MB, "downloading"),
            file("n1", "tt9000001:2:1", "Night.Shift.Radio.S02E01.1080p.WEB", GB + 100 * MB),
            file("n9", "tt9000001:1:8", "Night.Shift.Radio.S01E08.1080p.WEB", 200 * MB, GB, "paused", false),
            file("m1", "tt9100001", "Tidewater.2025.1080p.WEB-DL", 4 * GB, pinned = false, type = "movie"),
        ),
        series = series,
    )

    val emptyLibrary = LibraryData(StorageData("usb", "SanDisk 32GB", 0, 25 * GB, 0, null), emptyList(), emptyMap())

    val config = ConfigData(
        version = VERSION,
        snapshot = AddonConfig.Snapshot(
            torrentioManifestUrls = listOf("https://torrentio.strem.fun/example-key/manifest.json"),
            cometManifestUrls = emptyList(),
            localCometManifestUrls = emptyList(),
            debridServices = listOf("TorBox"),
            streamQuality = AddonConfig.QUALITY_1080P,
            cacheMaxGb = 100,
        ),
        startWithTv = true,
        debugLog = false,
        storage = storage,
        path = "/storage/1234-ABCD/Offseason",
        drives = listOf(
            DriveData("/storage/1234-ABCD", "SanDisk 32GB", "exfat", 11 * GB, true),
            DriveData("/storage/5678-EF01", "Portable SSD", "ext4", 460 * GB, false),
        ),
        internalFreeBytes = 3 * GB + 300 * MB,
        internalWarning = "Internal storage is small and shared with Android.",
        installUrl = "http://127.0.0.1:7110/manifest.json",
        engineError = null,
    )

    val log = LogData(true, "06:00:01 server started on port 7110\n06:00:09 season tt1748166 s1: 6 episodes\n")

    /** File name to document. */
    fun documents(): Map<String, JSONObject> = mapOf(
        "state.json" to PanelJson.state(state),
        "state-empty.json" to PanelJson.state(idleState),
        "library.json" to PanelJson.library(library),
        "library-empty.json" to PanelJson.library(emptyLibrary),
        "config.json" to PanelJson.config(config),
        "log.json" to PanelJson.log(log),
    )
}
