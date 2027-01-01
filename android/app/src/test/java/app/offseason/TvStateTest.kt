package app.offseason

import app.offseason.panel.DownloadData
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
import app.offseason.tv.ComingUp
import app.offseason.tv.QrCode
import app.offseason.tv.ServerControl
import app.offseason.tv.ServerPhase
import app.offseason.tv.ServerStatus
import app.offseason.tv.TvInput
import app.offseason.tv.TvState
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.concurrent.Executor

private const val GB = 1024L * 1024 * 1024

private val usb = StorageData("usb", "SanDisk Ultra", 9 * GB, 900 * GB, 11, null)

private fun data(
    download: DownloadData? = null,
    storage: StorageData = usb,
    jobs: List<SeasonJob> = emptyList(),
    follows: List<Follow> = emptyList(),
    series: Map<String, SeriesInfo> = emptyMap(),
) = StateData(
    version = "0.1.0",
    download = download,
    playback = PlaybackData("idle", null, ""),
    storage = storage,
    engineError = null,
    jobs = jobs,
    follows = follows,
    progress = emptyMap(),
    sizes = emptyMap(),
    series = series,
)

private fun state(
    data: StateData = data(),
    phase: ServerPhase = ServerPhase.RUNNING,
    reason: String? = null,
    lan: String? = "192.168.1.50",
    hasSources: Boolean = true,
) = TvState.from(TvInput(ServerStatus(phase, reason), "123456", lan, 7110, hasSources, data))

private val download = DownloadData(
    key = "k",
    release = "Pioneer.One.S01E02.1080p.mkv",
    id = "tt1:1:2",
    type = "series",
    torrent = false,
    status = "downloading",
    readyBytes = GB / 3,
    verifiedBytes = 0,
    totalBytes = GB,
    bytesPerSec = 3_250_586,
    peers = null,
)

private fun job(season: Int, state: JobState = JobState.ACTIVE, vararg episodes: EpisodeState) = SeasonJob(
    imdb = "tt2",
    season = season,
    dir = "/d",
    title = "Queued Show",
    state = state,
    listed = true,
    episodes = episodes.mapIndexed { i, s -> SeasonEpisode("tt2:$season:${i + 1}", i + 1, s) },
)

class TvStateTest {

    @Test
    fun serverPillFollowsThePhase() {
        assertEquals("Server running", state().serverText)
        assertEquals("Starting server…", state(phase = ServerPhase.STARTING).serverText)
        assertEquals("Server stopped", state(phase = ServerPhase.STOPPED).serverText)
        assertEquals("Server failed: port in use", state(phase = ServerPhase.FAILED, reason = "port in use").serverText)
    }

    @Test
    fun stoppedServerSaysSoInsteadOfClaimingToBeReady() {
        val stopped = state(phase = ServerPhase.STOPPED)
        assertEquals("Server stopped", stopped.idleTitle)
        assertEquals("The panel opens once the server is running.", stopped.addressHint)
        assertEquals("Idle, ready for Stremio", state().idleTitle)
        assertNull(state().addressHint)
    }

    @Test
    fun pinIsGroupedThreeAndThree() {
        assertEquals("123 456", state().pin)
    }

    @Test
    fun noLanAddressMeansNoCodeAndSaysWhy() {
        val offline = state(lan = null)
        assertNull(offline.address)
        assertEquals("No network. Connect the TV to Wi-Fi or Ethernet.", offline.addressHint)
    }

    @Test
    fun qrCodeReadsBackAsThePanelAddressWithoutThePin() {
        val address = state().address!!
        val cells = QrCode.matrix(address)
        val scale = 4
        val side = cells.width * scale
        val pixels = IntArray(side * side) {
            if (cells.get(it % side / scale, it / side / scale)) 0x000000 else 0xFFFFFF
        }
        val read = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(side, side, pixels)))).text

        assertEquals("http://192.168.1.50:7110/settings", read)
        assertFalse(read.contains("123456"))
    }

    @Test
    fun noStorageShowsTheSetupSteps() {
        val none = state(data(storage = StorageData("none", null, 0, 0, 0, null)))
        assertEquals(listOf(false, true, false), none.setup.map { it.done })
        assertEquals("No storage selected", none.storageName)
        assertEquals("", none.usage)
    }

    @Test
    fun noSourcesShowsTheSetupStepsWithTheAddonAddress() {
        val steps = state(hasSources = false).setup
        assertEquals(listOf(true, false, false), steps.map { it.done })
        assertTrue(steps.last().text.endsWith("127.0.0.1:7110/manifest.json"))
    }

    @Test
    fun setupStepsGoAwayOnceSetUp() {
        assertTrue(state().setup.isEmpty())
    }

    @Test
    fun downloadCardNamesTheSeriesAndEpisode() {
        val info = SeriesInfo("Pioneer One", "https://example.org/p.jpg", mapOf("1:2" to "The Man From Mars"))
        val now = state(data(download = download, series = mapOf("tt1" to info))).now!!

        assertEquals("Pioneer One", now.title)
        assertEquals("S1 E2 · 33% · 3.1 MB/s", now.detail)
        assertEquals("The Man From Mars", now.episodeTitle)
        assertEquals("https://example.org/p.jpg", now.posterUrl)
        assertTrue(state(data(download = download)).canCancel)
        assertFalse(state().canCancel)
    }

    @Test
    fun movieWithoutDetailsUsesTheReleaseName() {
        val movie = download.copy(id = "tt9", type = "movie", release = "Film.mkv", totalBytes = 0, bytesPerSec = 0)
        val now = state(data(download = movie)).now!!

        assertEquals("Film.mkv", now.title)
        assertEquals("… · Waiting", now.detail)
        assertNull(now.percent)
        assertNull(now.posterUrl)
    }

    @Test
    fun waitingSeasonIsWhatComesNext() {
        val waiting = state(data(jobs = listOf(job(4, JobState.WAITING, EpisodeState.DONE, EpisodeState.PENDING))))

        assertEquals(listOf(ComingUp("Queued Show · Season 4", "Waiting, 1 of 2")), waiting.comingUp)
        assertEquals("Next: Queued Show · Season 4, Waiting, 1 of 2", waiting.idleText)
    }

    @Test
    fun followedSeriesShowTheirNextDateOrThatThereIsNone() {
        val friday = Calendar.getInstance().apply { clear(); set(2027, Calendar.JANUARY, 8, 12, 0) }.timeInMillis
        val follows = listOf(
            Follow("tt4", "Undated"),
            Follow("tt3", "Dated", next = Release(EpisodeNo(4, 2), friday)),
        )
        val lines = state(data(follows = follows)).comingUp

        assertEquals(
            listOf(ComingUp("Dated", "S4 E2, Fri, Jan 8"), ComingUp("Undated", "Not announced")),
            lines,
        )
    }

    @Test
    fun comingUpKeepsThreeLinesAndLeavesOutFinishedSeasons() {
        val jobs = listOf(job(1, JobState.ACTIVE, EpisodeState.DONE)) +
            (2..5).map { job(it, JobState.ACTIVE, EpisodeState.PENDING) }
        val lines = state(data(jobs = jobs)).comingUp

        assertEquals(listOf(2, 3, 4).map { "Queued Show · Season $it" }, lines.map { it.title })
    }

    @Test
    fun footerShowsDriveUsageAndProblems() {
        val ready = state()
        assertEquals("SanDisk Ultra", ready.storageName)
        assertEquals("9.0 GB of 900 GB · 11 files", ready.usage)
        assertEquals(1, ready.usedPercent)
        assertEquals(
            "Storage problem: the drive is gone",
            state(data(storage = usb.copy(problem = "the drive is gone"))).problem,
        )
    }
}

class ServerControlTest {
    private val queued = ArrayList<Runnable>()
    private var running = false
    private var failWith: String? = null
    private var starts = 0
    private val control = ServerControl(
        startServer = {
            starts++
            failWith?.let { throw java.io.IOException(it) }
            running = true
            "other port"
        },
        isRunning = { running },
        executor = Executor { queued += it },
    )

    private fun runQueued() = queued.toList().also { queued.clear() }.forEach { it.run() }

    @Test
    fun isStartingUntilTheStartIsOver() {
        var note: String? = null
        control.start { note = it }
        control.start()

        assertEquals(ServerPhase.STARTING, control.status().phase)
        runQueued()
        assertEquals(ServerPhase.RUNNING, control.status().phase)
        assertEquals("other port", note)
        assertEquals(1, starts)
    }

    @Test
    fun keepsTheReasonOfAFailureUntilStopped() {
        failWith = "port in use"
        control.start()
        runQueued()

        assertEquals(ServerStatus(ServerPhase.FAILED, "port in use"), control.status())
        control.stopped()
        assertEquals(ServerStatus(ServerPhase.STOPPED), control.status())
    }
}
