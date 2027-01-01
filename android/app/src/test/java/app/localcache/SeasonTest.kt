package app.localcache

import app.localcache.model.StreamItem
import app.localcache.server.ByteRange
import app.localcache.storage.Conditions
import app.localcache.storage.EpisodeState
import app.localcache.storage.JobState
import app.localcache.storage.Mark
import app.localcache.storage.Pinning
import app.localcache.storage.SeasonEpisode
import app.localcache.storage.SeasonJob
import app.localcache.storage.SeasonRules
import app.localcache.storage.SeasonSources
import app.localcache.storage.SeasonStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private fun job(count: Int = 3) = SeasonJob(
    imdb = "tt1",
    season = 2,
    dir = "/usb",
    listed = true,
    episodes = (1..count).map { SeasonEpisode("tt1:2:$it", it) },
)

class CinemetaTest {
    // 2025-06-01T00:00:00Z
    private val now = 1_748_736_000_000L

    private val body = """
        {"meta":{"name":"Show","videos":[
          {"season":2,"episode":3,"released":"2025-05-31T23:00:00.000Z"},
          {"season":2,"episode":1,"released":"2024-01-01T00:00:00.000Z"},
          {"season":2,"episode":4,"released":"2025-06-02T00:00:00.000Z"},
          {"season":2,"episode":6},
          {"season":0,"episode":1,"released":"2020-01-01T00:00:00.000Z"},
          {"season":1,"episode":1,"released":"2020-01-01T00:00:00.000Z"}
        ]}}
    """.trimIndent()

    @Test
    fun releasedEpisodesOfTheSeasonAscendingWithGaps() {
        val listing = SeasonSources.parseCinemeta(body, "tt1", 2, now)!!
        assertEquals("Show", listing.title)
        assertEquals(listOf("tt1:2:1" to 1, "tt1:2:3" to 3, "tt1:2:6" to 6), listing.episodes)
    }

    @Test
    fun specialsOnlyWhenAskedFor() {
        assertEquals(listOf("tt1:0:1" to 1), SeasonSources.parseCinemeta(body, "tt1", 0, now)!!.episodes)
    }

    @Test
    fun unusableAnswerIsNotAnEmptySeason() {
        assertNull(SeasonSources.parseCinemeta("<html>", "tt1", 2, now))
        assertNull(SeasonSources.parseCinemeta("{}", "tt1", 2, now))
    }
}

class TransitionTest {
    private fun SeasonJob.state(number: Int) = episodes[number - 1].state

    @Test
    fun successMovesOnAndRemembersThePack() {
        var j = SeasonRules.started(job(), "tt1:2:1", "k1")
        j = SeasonRules.succeeded(j, "tt1:2:1", "k1", "abc")
        assertEquals(EpisodeState.DONE, j.state(1))
        assertEquals("abc", j.infoHash)
        assertEquals("tt1:2:2", SeasonRules.next(j)!!.id)
    }

    @Test
    fun threeFailedSourcesGiveTheEpisodeUpAndContinue() {
        var j = job()
        listOf("a", "b").forEach { j = SeasonRules.sourceFailed(j, "tt1:2:1", it, "boom") }
        assertEquals(EpisodeState.PENDING, j.state(1))
        j = SeasonRules.sourceFailed(j, "tt1:2:1", "c", "boom")
        assertEquals(EpisodeState.FAILED, j.state(1))
        assertEquals("tt1:2:2", SeasonRules.next(j)!!.id)
        assertEquals(1, j.failed)
    }

    @Test
    fun preemptedEpisodeIsStillNext() {
        var j = SeasonRules.started(job(), "tt1:2:1", "k1")
        j = SeasonRules.preempted(j, "tt1:2:1")
        assertEquals(JobState.ACTIVE, j.state)
        assertEquals("tt1:2:1", SeasonRules.next(j)!!.id)
        assertEquals("k1", SeasonRules.next(j)!!.cacheKey)
        assertTrue(SeasonRules.next(j)!!.tried.isEmpty())
    }

    @Test
    fun userCancelPausesAndOnlyResumeRestarts() {
        var j = SeasonRules.started(job(), "tt1:2:1", "k1")
        j = SeasonRules.paused(j, "cancelled in the app")
        assertEquals(JobState.PAUSED, j.state)
        assertTrue(!j.runnable)
        assertEquals(JobState.PAUSED, SeasonRules.waiting(j, "no network").state)
        assertEquals(JobState.ACTIVE, SeasonRules.resumed(j).state)
    }

    @Test
    fun waitingBurnsNoCandidate() {
        var j = SeasonRules.started(job(), "tt1:2:1", "k1")
        j = SeasonRules.waiting(j, "no network")
        assertEquals(JobState.WAITING, j.state)
        assertTrue(j.runnable)
        assertTrue(j.episodes[0].tried.isEmpty())
        assertEquals(EpisodeState.PENDING, j.state(1))
        assertEquals("k1", j.episodes[0].cacheKey)
    }

    @Test
    fun noSpacePausesResumablyWithoutCycling() {
        var j = SeasonRules.started(job(), "tt1:2:1", "k1")
        j = SeasonRules.paused(j, "not enough space on the drive")
        assertTrue(j.episodes[0].tried.isEmpty())
        assertTrue(SeasonRules.describe(j, 2).startsWith("Paused: not enough space"))
        assertEquals("tt1:2:1", SeasonRules.next(SeasonRules.resumed(j))!!.id)
    }

    @Test
    fun deletedEpisodeIsNotFetchedUntilAskedAgain() {
        var j = SeasonRules.removed(job(2), "tt1:2:1")
        assertEquals("tt1:2:2", SeasonRules.next(j)!!.id)
        j = SeasonRules.succeeded(j, "tt1:2:2", "k2", null)
        assertTrue(j.finished)
        assertEquals(EpisodeState.PENDING, SeasonRules.requestedAgain(j).state(1))
    }

    @Test
    fun askingAgainDoesNothingToARunningJob() {
        val j = SeasonRules.started(job(), "tt1:2:1", "k1")
        assertEquals(j, SeasonRules.requestedAgain(j))
    }

    @Test
    fun relistingKeepsProgressAndAddsNewEpisodes() {
        var j = SeasonRules.succeeded(job(1), "tt1:2:1", "k1", null)
        assertEquals("✅ Complete on the drive", SeasonRules.describe(j, 2))
        j = SeasonRules.requestedAgain(j)
        j = SeasonRules.listed(j, "Show", listOf("tt1:2:1" to 1, "tt1:2:2" to 2))
        assertEquals(EpisodeState.DONE, j.state(1))
        assertEquals("Downloading 1/2", SeasonRules.describe(j, 2))
    }

    @Test
    fun jobWithoutAListIsNeverComplete() {
        val j = SeasonJob(imdb = "tt1", season = 2, dir = "/usb")
        assertTrue(!j.finished && j.runnable)
    }
}

class StoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun roundTripRequeuesWhatWasDownloading() {
        val file = File(temp.root, "q.json")
        var j = SeasonRules.started(job(), "tt1:2:1", "k1")
        j = SeasonRules.sourceFailed(j, "tt1:2:2", "x", "boom")
        j = j.copy(infoHash = "abc", title = "Show \"quoted\"")
        SeasonStore(file).save(listOf(j))
        val loaded = SeasonStore(file).load().single()
        assertEquals(SeasonRules.preempted(j, "tt1:2:1"), loaded)
        assertTrue(!File(file.path + ".tmp").exists())
    }

    @Test
    fun corruptFileIsSetAsideNotFatal() {
        val file = temp.newFile("q.json").apply { writeText("{\"jobs\":[{") }
        assertTrue(SeasonStore(file).load().isEmpty())
        assertTrue(File(file.path + ".corrupt").exists())
    }

    @Test
    fun oneBadJobDoesNotLoseTheOthers() {
        val file = File(temp.root, "q.json")
        SeasonStore(file).save(listOf(job()))
        file.writeText(file.readText().replace("{\"jobs\":[", "{\"jobs\":[{},"))
        assertEquals(1, SeasonStore(file).load().size)
    }
}

class SourceChoiceTest {
    private fun torrent(hash: Char, key: String, index: Int = 0) = StreamItem(
        cacheKey = key,
        source = "T",
        label = key,
        rawName = key,
        url = "magnet:?xt=urn:btih:" + hash.toString().repeat(40),
        isTorrent = true,
        fileIndex = index,
    )

    private val http = StreamItem("h", "T", "Release", "Release", "http://a/1.mp4")

    @Test
    fun prefersThePreviousPackOverTheOrder() {
        val ordered = listOf(http, torrent('a', "a"), torrent('b', "b"))
        assertEquals("b", SeasonSources.choose(ordered, "b".repeat(40), emptyList())!!.cacheKey)
        assertEquals("h", SeasonSources.choose(ordered, null, emptyList())!!.cacheKey)
    }

    @Test
    fun skipsTriedSourcesEvenWhenTheLinkChanged() {
        val refreshed = http.copy(cacheKey = "h2", url = "http://a/2.mp4")
        assertNull(SeasonSources.choose(listOf(refreshed), null, listOf(SeasonSources.identity(http))))
        val pack = torrent('b', "b")
        assertEquals(
            "h",
            SeasonSources.choose(listOf(pack, http), "b".repeat(40), listOf(SeasonSources.identity(pack)))!!.cacheKey,
        )
    }
}

class PinningTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun file(name: String, text: String = "x") = File(temp.root, name).apply { writeText(text) }

    @Test
    fun pinnedFilesAndPartialsAreNeverEvictable() {
        file("done.mp4")
        file("done.mp4.meta.json", """{"pinned":true}""")
        file("half.mkv.part")
        file("half.mkv.meta.json", """{"pinned":true}""")
        file("plain.mp4")
        file("plain.mp4.meta.json", """{"pinned":false}""")
        file("old.mp4")
        file("old.mp4.meta.json", """{"id":"tt1"}""")
        file("stray.bin")
        assertEquals(
            setOf("plain.mp4", "old.mp4", "stray.bin"),
            Pinning.evictable(temp.root, emptySet()).map { it.name }.toSet(),
        )
        assertEquals(
            listOf("old.mp4", "plain.mp4").sorted(),
            Pinning.evictable(temp.root, setOf(File(temp.root, "stray.bin").absolutePath)).map { it.name }.sorted(),
        )
    }
}

class ByteRangeTest {
    @Test
    fun parsesWhatPlayersSend() {
        assertEquals(ByteRange(0, 99, false), ByteRange.parse(null, 100))
        assertEquals(ByteRange(0, 99, true), ByteRange.parse("bytes=0-", 100))
        assertEquals(ByteRange(10, 19, true), ByteRange.parse("bytes=10-19", 100))
        assertEquals(ByteRange(90, 99, true), ByteRange.parse("bytes=-10", 100))
        assertEquals(ByteRange(10, 99, true), ByteRange.parse("bytes=10-5000", 100))
        assertNull(ByteRange.parse("bytes=100-", 100))
        assertNull(ByteRange.parse("bytes=20-10", 100))
    }
}

class ConditionsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun suspendOrNetworkLossMeansTheSourceIsNotToBlame() {
        val start = Mark(sleptMs = 1_000, networkLosses = 2)
        assertTrue(!Conditions.interrupted(start, start))
        assertTrue(!Conditions.interrupted(start, Mark(1_200, 2)))
        assertTrue(Conditions.interrupted(start, Mark(600_000, 2)))
        assertTrue(Conditions.interrupted(start, Mark(1_000, 3)))
    }

    @Test
    fun onlyAFolderThatAcceptsWritesCounts() {
        assertTrue(Conditions.isWritableDir(temp.root))
        assertTrue(temp.root.list()!!.isEmpty())
        assertTrue(!Conditions.isWritableDir(File(temp.root, "missing")))
        assertTrue(!File(temp.root, "missing").exists())
    }
}
