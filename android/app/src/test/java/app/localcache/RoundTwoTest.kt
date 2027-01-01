package app.localcache

import app.localcache.model.StreamItem
import app.localcache.server.AdminAuth
import app.localcache.storage.EpisodeState
import app.localcache.storage.Filesystems
import app.localcache.storage.JobState
import app.localcache.storage.NoSource
import app.localcache.storage.SeasonEpisode
import app.localcache.storage.SeasonJob
import app.localcache.storage.SeasonRules
import app.localcache.storage.SeasonStore
import app.localcache.torrent.PumpClock
import app.localcache.torrent.TorrentTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoundTwoTest {

    @get:Rule
    val folder = TemporaryFolder()

    // ---- admin pages

    private var now = 1_000L
    private val auth = AdminAuth({ now })

    @Test
    fun pinIsSixDigits() {
        repeat(200) { assertTrue(AdminAuth.newPin().matches(Regex("""\d{6}"""))) }
    }

    @Test
    fun rightPinGivesASessionOfItsOwn() {
        val first = auth.login("123456", "123456") as AdminAuth.Login.Ok
        val second = auth.login("123456", "123456") as AdminAuth.Login.Ok
        assertTrue(first.token.length >= 32)
        assertNotEquals(first.token, second.token)
        assertTrue(auth.isValid(first.token))
        assertTrue(auth.isValid(second.token))
        assertFalse(auth.isValid(first.token.dropLast(1)))
        assertFalse(auth.isValid(""))
        assertFalse(auth.isValid(null))
    }

    @Test
    fun anUnsetPinLetsNobodyIn() {
        assertEquals(AdminAuth.Login.Wrong, auth.login("", ""))
    }

    @Test
    fun fiveMissesLockAndTheLockGrows() {
        repeat(4) { assertEquals(AdminAuth.Login.Wrong, auth.login("000000", "123456")) }
        assertEquals(AdminAuth.Login.Locked(AdminAuth.FIRST_LOCK_MS), auth.login("000000", "123456"))
        // Even the right PIN waits, or guessing would just carry on.
        assertTrue(auth.login("123456", "123456") is AdminAuth.Login.Locked)
        now += AdminAuth.FIRST_LOCK_MS
        assertEquals(AdminAuth.Login.Locked(2 * AdminAuth.FIRST_LOCK_MS), auth.login("000000", "123456"))
        repeat(40) {
            now += AdminAuth.MAX_LOCK_MS
            auth.login("000000", "123456")
        }
        assertEquals(AdminAuth.Login.Locked(AdminAuth.MAX_LOCK_MS), auth.login("123456", "123456"))
        now += AdminAuth.MAX_LOCK_MS
        assertTrue(auth.login("123456", "123456") is AdminAuth.Login.Ok)
        assertEquals(AdminAuth.Login.Wrong, auth.login("000000", "123456"))
    }

    @Test
    fun onlyWhatStremioNeedsIsOpen() {
        listOf(
            "/manifest.json", "/health", "/stream/series/tt1:1:1.json", "/season/tt1/1.mp4", "/video/abc",
            "/follow/tt1.mp4", "/unfollow/tt1.mp4",
        )
            .forEach { assertTrue(it, AdminAuth.isOpen(it)) }
        listOf(
            "/", "/settings", "/settings/", "/logs", "/logs/", "/logs.txt", "/status", "/cache",
            "/cancel", "/test", "/login", "/anything", "/healthz",
        ).forEach { assertFalse(it, AdminAuth.isOpen(it)) }
    }

    @Test
    fun postsFromAnotherOriginAreRefused() {
        val host = "192.168.1.50:7110"
        assertTrue(AdminAuth.originAllowed(null, host))
        assertTrue(AdminAuth.originAllowed("http://192.168.1.50:7110", host))
        assertFalse(AdminAuth.originAllowed("http://192.168.1.50:7100", host))
        assertFalse(AdminAuth.originAllowed("http://evil.example", host))
        assertFalse(AdminAuth.originAllowed("https://192.168.1.50:7110", host))
        assertFalse(AdminAuth.originAllowed("null", host))
        assertFalse(AdminAuth.originAllowed("http://192.168.1.50:7110", null))
    }

    @Test
    fun cookieAndLandingPage() {
        assertEquals("abc", AdminAuth.cookie("x=1; s=abc", "s"))
        assertNull(AdminAuth.cookie("xs=abc", "s"))
        assertNull(AdminAuth.cookie(null, "s"))
        assertEquals("/logs", AdminAuth.landing("/logs"))
        assertEquals("/settings", AdminAuth.landing("//evil.example"))
        assertEquals("/settings", AdminAuth.landing(null))
    }

    // ---- starting with the TV

    @Test
    fun bootStartsOnlyWhenAllowed() {
        assertTrue(BootRules.startAtBoot(storageConfigured = true, startWithTv = true, stoppedByUser = false))
        assertFalse(BootRules.startAtBoot(storageConfigured = false, startWithTv = true, stoppedByUser = false))
        assertFalse(BootRules.startAtBoot(storageConfigured = true, startWithTv = false, stoppedByUser = false))
        assertFalse(BootRules.startAtBoot(storageConfigured = true, startWithTv = true, stoppedByUser = true))
    }

    @Test
    fun aDriveStillMountingIsNotReplaced() {
        assertFalse(BootRules.mayRelocateDrive(20_000))
        assertTrue(BootRules.mayRelocateDrive(10 * 60_000L))
    }

    @Test
    fun theDriveShowingUpIsNoticedOnce() {
        val watch = DriveWatch()
        assertFalse(watch.appeared(false))
        assertTrue(watch.appeared(true))
        assertFalse(watch.appeared(true))
        assertFalse(watch.appeared(false))
        assertTrue(watch.appeared(true))
        assertFalse(DriveWatch().appeared(true))
    }

    // ---- FAT32

    private val mounts = """
        /dev/root / ext4 ro 0 0
        /dev/fuse /storage/emulated fuse rw 0 0
        /dev/block/vold/public:8,1 /mnt/media_rw/1A2B-3C4D vfat rw,dirsync 0 0
        /dev/fuse /storage/1A2B-3C4D fuse rw 0 0
        /dev/block/vold/public:8,17 /mnt/media_rw/AAAA-BBBB ntfs ro 0 0
        /dev/fuse /storage/AAAA-BBBB fuse rw 0 0
        /dev/block/sda1 /storage/DIRECT exfat rw 0 0
        /dev/block/vold/public:8,33 /mnt/media_rw/1A2B vfat rw 0 0
    """.trimIndent()

    @Test
    fun findsTheRealFilesystemBehindFuse() {
        val dir = "/storage/1A2B-3C4D/Android/data/x/files/LocalCache"
        assertEquals("vfat", Filesystems.typeOf(dir, mounts))
        assertEquals("ntfs", Filesystems.typeOf("/storage/AAAA-BBBB/LocalCache", mounts))
        assertEquals("exfat", Filesystems.typeOf("/storage/DIRECT/LocalCache", mounts))
        assertEquals("fuse", Filesystems.typeOf("/storage/emulated/0/LocalCache", mounts))
        // No media_rw line of its own, and a shorter volume name must not answer for it.
        assertNull(Filesystems.typeOf("/storage/1A2B-9999/x", mounts).takeIf { it == "vfat" })
        assertEquals(Filesystems.FAT_MAX_BYTES, Filesystems.maxFileBytes("vfat"))
        assertNull(Filesystems.maxFileBytes("fuse"))
    }

    private fun sized(title: String) =
        StreamItem(cacheKey = "k", source = "s", label = title, rawName = "s", url = "http://x", title = title)

    @Test
    fun oversizedSourcesAreRecognised() {
        val limit = Filesystems.FAT_MAX_BYTES
        assertTrue(Filesystems.knownTooLarge(sized("Movie 💾 4.2 GB"), limit))
        assertTrue(Filesystems.knownTooLarge(sized("Movie 💾 4 GB"), limit))
        assertFalse(Filesystems.knownTooLarge(sized("Movie 💾 3.9 GB"), limit))
        assertFalse(Filesystems.knownTooLarge(sized("Movie 💾 900 MB"), limit))
        assertFalse(Filesystems.knownTooLarge(sized("Movie"), limit))
        assertFalse(Filesystems.knownTooLarge(sized("Movie 💾 40 GB"), null))
        assertFalse(Filesystems.tooLarge(limit, limit))
        assertTrue(Filesystems.tooLarge(limit + 1, limit))
    }

    // ---- the season queue

    private val job = SeasonJob(
        imdb = "tt1", season = 1, dir = "/d", listed = true,
        episodes = listOf(SeasonEpisode("tt1:1:1", 1), SeasonEpisode("tt1:1:2", 2)),
    )

    private fun after(why: NoSource) = SeasonRules.noSource(job, "tt1:1:1", why)

    @Test
    fun torrentsOffWithOnlyTorrentsWaits() {
        val result = after(NoSource(torrentsOnly = true, empty = true))
        assertEquals(JobState.WAITING, result.state)
        assertEquals(SeasonRules.TORRENTS_OFF, result.reason)
        assertEquals(EpisodeState.PENDING, result.episodes[0].state)
    }

    @Test
    fun aFailedRequestWaitsWithoutBurningTheEpisode() {
        val result = after(NoSource(requestFailed = true, torrentsOnly = true, empty = true))
        assertEquals(JobState.WAITING, result.state)
        assertEquals(SeasonRules.ADDON_FAILED, result.reason)
        assertEquals(EpisodeState.PENDING, result.episodes[0].state)
        assertEquals("offline", after(NoSource(offline = "offline", requestFailed = true)).reason)
    }

    @Test
    fun anAnsweredEmptyListGivesTheEpisodeUp() {
        val result = after(NoSource(empty = true))
        assertEquals(EpisodeState.FAILED, result.episodes[0].state)
        assertEquals("no sources found", result.episodes[0].error)
    }

    @Test
    fun oversizedSourcesDoNotCountAsFailures() {
        var result = job
        repeat(SeasonRules.MAX_CANDIDATES + 2) { result = SeasonRules.oversized(result, "tt1:1:1", "id$it") }
        assertEquals(EpisodeState.PENDING, result.episodes[0].state)
        assertTrue(result.episodes[0].tried.isEmpty())
        result = SeasonRules.noSource(result, "tt1:1:1", NoSource(allTooLarge = true))
        assertEquals(EpisodeState.FAILED, result.episodes[0].state)
        assertEquals(SeasonRules.ALL_TOO_LARGE, result.episodes[0].error)
        assertTrue(SeasonRules.retried(result).episodes[0].tooLarge.isEmpty())
    }

    @Test
    fun theQueueKeepsOversizedSourcesAndReadsOldFiles() {
        val store = SeasonStore(folder.newFile("q.json"))
        val saved = SeasonRules.oversized(job, "tt1:1:1", "abc:0")
        store.save(listOf(saved))
        assertEquals(listOf(saved), store.load())
        val old = folder.newFile("old.json")
        old.writeText(
            """{"jobs":[{"imdb":"tt1","season":1,"dir":"/d","state":"ACTIVE","listed":true,
                "episodes":[{"id":"tt1:1:1","number":1,"state":"PENDING","tried":["a"]}]}]}""",
        )
        val episode = SeasonStore(old).load().single().episodes.single()
        assertEquals(listOf("a"), episode.tried)
        assertTrue(episode.tooLarge.isEmpty())
    }

    // ---- torrents

    @Test
    fun onlyConstrainedDevicesAreTuned() {
        val gb = 1024L * 1024 * 1024
        assertNull(TorrentTuning.forDevice(4 * gb, gb / 2, 4))
        assertEquals(40, TorrentTuning.forDevice(19 * gb / 10, gb / 2, 4)?.connections)
        assertEquals(1, TorrentTuning.forDevice(4 * gb, gb / 8, 2)?.aioThreads)
    }

    @Test
    fun checkingDoesNotCountAsStalling() {
        val clock = PumpClock(0)
        assertEquals(PumpClock.Idle(0, 0), clock.tick(600_000, 0, checking = true))
        assertEquals(PumpClock.Idle(1_000, 1_000), clock.tick(601_000, 0, checking = false))
        assertEquals(PumpClock.Idle(0, 0), clock.tick(602_000, 10, checking = false))
        assertEquals(PumpClock.Idle(0, 5_000), clock.tick(607_000, 10, checking = false))
        assertEquals(PumpClock.Idle(0, 0), clock.tick(900_000, 10, checking = true))
    }
}
