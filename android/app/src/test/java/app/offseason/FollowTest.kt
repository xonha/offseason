package app.offseason

import app.offseason.storage.EpisodeNo
import app.offseason.storage.EpisodeState
import app.offseason.storage.Follow
import app.offseason.storage.FollowRules
import app.offseason.storage.FollowStore
import app.offseason.storage.FollowTracker
import app.offseason.storage.JobState
import app.offseason.storage.NoSource
import app.offseason.storage.Release
import app.offseason.storage.SeasonJob
import app.offseason.storage.SeasonRules
import app.offseason.storage.SeasonStore
import app.offseason.stream.StreamResponseBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR

class FollowTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val start = Instant.parse("2025-06-01T00:00:00Z").toEpochMilli()
    private var now = start

    /** season, episode, release time (null for an entry without a date). */
    private val videos = mutableListOf<Triple<Int, Int, Long?>>()
    private val jobs = linkedMapOf<String, SeasonJob>()
    private val queued = mutableListOf<Pair<EpisodeNo, Long>>()
    private var online = true

    private fun body(): String = videos.joinToString(",", """{"meta":{"name":"Show","videos":[""", "]}}") {
        val date = it.third?.let { at -> ""","released":"${Instant.ofEpochMilli(at)}"""" }.orEmpty()
        """{"season":${it.first},"episode":${it.second}$date}"""
    }

    private fun tracker(file: File = File(temp.root, "following.json")) =
        FollowTracker(FollowStore(file)) { now }

    private fun FollowTracker.check() = check(
        fetch = { if (online) body() else null },
        queue = { imdb, title, releases ->
            releases.groupBy { it.no.season }.forEach { (season, episodes) ->
                val id = SeasonRules.jobId(imdb, season)
                val before = jobs[id]
                val after = SeasonRules.followed(before, imdb, season, "/usb", title, episodes)
                jobs[id] = after
                after.episodes.filter { before?.episode(it.id) == null }
                    .forEach { queued += EpisodeNo(season, it.number) to now }
            }
            true
        },
    )

    private fun release(season: Int, episode: Int, at: Long?) {
        videos += Triple(season, episode, at)
    }

    private fun partialJob(vararg numbers: Int) = SeasonRules.followed(
        null,
        "tt1",
        4,
        "/usb",
        "Show",
        numbers.map { Release(EpisodeNo(4, it), start) },
    )

    @Test
    fun weeklyEpisodesOfANewSeasonAreQueuedOnceEach() {
        for (season in 1..3) {
            for (e in 1..8) release(season, e, start - (4 - season) * 365 * DAY + e * 7 * DAY)
        }
        val premiere = start + 7 * DAY
        for (e in 1..6) release(4, e, premiere + (e - 1) * 7 * DAY)
        val tracker = tracker()
        tracker.follow("tt1")
        while (now < premiere + 45 * DAY) {
            tracker.check()
            now += 6 * HOUR
        }
        assertEquals((1..6).map { EpisodeNo(4, it) }, queued.map { it.first })
        queued.forEachIndexed { i, (_, at) ->
            val released = premiere + i * 7 * DAY
            assertTrue(at >= released && at < released + 6 * HOUR)
        }
        assertEquals(listOf("tt1:4"), jobs.keys.toList())
        assertTrue(jobs.getValue("tt1:4").partial)
        assertNull(tracker.get("tt1")!!.next)
    }

    @Test
    fun newMeansReleasedAboveTheBaselineWithADate() {
        release(1, 1, start - 20 * DAY)
        release(1, 3, start - 10 * DAY)
        val tracker = tracker()
        tracker.follow("tt1")
        tracker.check()
        assertEquals(EpisodeNo(1, 3), tracker.get("tt1")!!.baseline)
        assertTrue(queued.isEmpty())

        release(0, 9, start - DAY) // special
        release(1, 2, start - 15 * DAY) // backlog gap, below the baseline
        release(1, 4, null) // no date
        release(1, 6, start - 2 * DAY)
        release(1, 7, start + 2 * DAY) // not out yet
        tracker.check()
        assertEquals(listOf(EpisodeNo(1, 6)), queued.map { it.first })
        assertEquals(EpisodeNo(1, 7), tracker.get("tt1")!!.next!!.no)

        release(1, 5, start - 5 * DAY) // added late, with a past date
        release(2, 1, start - HOUR) // new season
        tracker.check()
        assertEquals(
            listOf(EpisodeNo(1, 6), EpisodeNo(1, 5), EpisodeNo(2, 1)),
            queued.map { it.first },
        )
        assertEquals(listOf(5, 6), jobs.getValue("tt1:1").episodes.map { it.number })
    }

    @Test
    fun theBaselineWaitsForTheFirstListingThatCanBeRead() {
        release(1, 1, start - DAY)
        online = false
        val tracker = tracker()
        tracker.follow("tt1")
        tracker.check()
        assertNull(tracker.get("tt1")!!.baseline)
        assertEquals(FollowRules.LISTING_FAILED, tracker.get("tt1")!!.error)
        online = true
        now += HOUR
        tracker.check()
        assertEquals(EpisodeNo(1, 1), tracker.get("tt1")!!.baseline)
        assertNull(tracker.get("tt1")!!.error)
        assertTrue(queued.isEmpty())
    }

    @Test
    fun aListingWithoutAnyDateIsNotTrusted() {
        assertNull(FollowRules.parse("""{"meta":{"name":"Show","videos":[{"season":1,"episode":1}]}}"""))
        assertNull(FollowRules.parse("not json"))
    }

    @Test
    fun deletedOrCancelledEpisodesStayAway() {
        release(1, 1, start - DAY)
        val tracker = tracker()
        tracker.follow("tt1")
        tracker.check()
        release(1, 2, start)
        tracker.check()
        jobs["tt1:1"] = SeasonRules.removed(jobs.getValue("tt1:1"), "tt1:1:2")
        tracker.check()
        assertEquals(EpisodeState.REMOVED, jobs.getValue("tt1:1").episode("tt1:1:2")!!.state)
        jobs.clear() // cancelled
        tracker.check()
        assertTrue(jobs.isEmpty())
        assertEquals(1, queued.size)
    }

    @Test
    fun anEpisodeCancelledBeforeTheCheckIsNotQueued() {
        release(1, 1, start - DAY)
        val tracker = tracker()
        tracker.follow("tt1")
        tracker.check()
        release(1, 2, start)
        tracker.handled("tt1", listOf(EpisodeNo(1, 2)))
        tracker.check()
        assertTrue(queued.isEmpty())
    }

    @Test
    fun anEpisodeTheJobAlreadyHasIsLeftAlone() {
        val job = SeasonRules.removed(partialJob(1), "tt1:4:1")
        val same = SeasonRules.followed(job, "tt1", 4, "/usb", "Show", listOf(Release(EpisodeNo(4, 1), start)))
        assertTrue(same === job)
    }

    @Test
    fun askingForTheSeasonCompletesAPartialJob() {
        val done = SeasonRules.succeeded(partialJob(3), "tt1:4:3", "k3", null)
        assertTrue(done.finished)
        val again = SeasonRules.requestedAgain(done)
        assertFalse(again.partial)
        assertFalse(again.listed)
        val full = SeasonRules.listed(again, "Show", (1..3).map { "tt1:4:$it" to it })
        assertEquals(listOf(1, 2, 3), full.episodes.map { it.number })
        assertEquals(EpisodeState.DONE, full.episode("tt1:4:3")!!.state)
        assertEquals("tt1:4:1", SeasonRules.next(full, now)!!.id)
    }

    @Test
    fun retryOnAPartialJobDoesNotFetchTheBacklog() {
        val failed = SeasonRules.noCandidates(partialJob(3), "tt1:4:3", "x")
        val again = SeasonRules.retried(failed)
        assertTrue(again.partial)
        assertTrue(again.listed)
        assertEquals(listOf(3), again.episodes.map { it.number })
    }

    @Test
    fun noSourceIsRetriedHourlyThenEverySixHoursThenGivenUp() {
        assertEquals(start + HOUR, SeasonRules.retryAt(start, start))
        assertEquals(start + 48 * HOUR, SeasonRules.retryAt(start, start + 47 * HOUR))
        assertEquals(start + 54 * HOUR, SeasonRules.retryAt(start, start + 48 * HOUR))
        assertNull(SeasonRules.retryAt(start, start + 14 * DAY))

        var job = partialJob(1)
        var tries = 0
        now = start
        while (job.episode("tt1:4:1")!!.state == EpisodeState.PENDING) {
            job = SeasonRules.noSource(job, "tt1:4:1", NoSource(empty = true), now)
            tries++
            now = job.episode("tt1:4:1")!!.nextTryAt ?: now
        }
        assertEquals(EpisodeState.FAILED, job.episode("tt1:4:1")!!.state)
        assertEquals(start + 14 * DAY, now)
        assertEquals(48 + 48 + 1, tries)
    }

    @Test
    fun aRequestedSeasonStillGivesUpAtOnce() {
        val job = SeasonRules.listed(SeasonJob("tt1", 4, "/usb"), "Show", listOf("tt1:4:1" to 1))
        val after = SeasonRules.noSource(job, "tt1:4:1", NoSource(empty = true), now)
        assertEquals(EpisodeState.FAILED, after.episode("tt1:4:1")!!.state)
    }

    @Test
    fun waitingForASourceNeedsNoLockAndBlocksNothing() {
        val job = SeasonRules.noSource(partialJob(1, 2), "tt1:4:1", NoSource(empty = true), now)
        assertEquals(JobState.ACTIVE, job.state)
        assertEquals("tt1:4:2", SeasonRules.next(job, now)!!.id)
        val both = SeasonRules.noSource(job, "tt1:4:2", NoSource(empty = true), now)
        assertTrue(both.runnable)
        assertFalse(SeasonRules.hasReady(both, now))
        assertNull(SeasonRules.next(both, now))
        assertTrue(SeasonRules.hasReady(both, now + HOUR))
        assertEquals("Waiting: no source yet · 0/2", SeasonRules.describe(both, 4))
        // A clock set back must not strand the episode.
        assertTrue(SeasonRules.hasReady(both, now - 30 * DAY))
    }

    @Test
    fun aQueueFileFromBeforeFollowingStillLoads() {
        val file = File(temp.root, "q.json")
        file.writeText(
            """{"jobs":[{"imdb":"tt1","season":2,"dir":"/usb","state":"ACTIVE","listed":true,
               "episodes":[{"id":"tt1:2:1","number":1,"state":"PENDING"}]}]}""",
        )
        val job = SeasonStore(file).load().single()
        assertFalse(job.partial)
        assertNull(job.episodes[0].releasedAt)
        assertNull(job.episodes[0].nextTryAt)
    }

    @Test
    fun bothFilesKeepWhatFollowingAdds() {
        val job = SeasonRules.noSource(partialJob(1), "tt1:4:1", NoSource(empty = true), now)
        val queue = File(temp.root, "q.json")
        SeasonStore(queue).save(listOf(job))
        assertEquals(listOf(job), SeasonStore(queue).load())

        val follow = Follow(
            "tt1",
            "Show",
            EpisodeNo(3, 8),
            setOf(EpisodeNo(4, 1)),
            Release(EpisodeNo(4, 2), now + DAY),
            now,
            "x",
        )
        val file = File(temp.root, "f.json")
        FollowStore(file).save(listOf(follow, Follow("tt2")))
        assertEquals(listOf(follow, Follow("tt2")), FollowStore(file).load())
    }

    @Test
    fun followAndUnfollowAreIdempotent() {
        release(1, 1, start - DAY)
        val tracker = tracker()
        assertTrue(tracker.follow("tt1"))
        tracker.check()
        assertFalse(tracker.follow("tt1"))
        assertEquals(EpisodeNo(1, 1), tracker.get("tt1")!!.baseline)
        assertEquals(1, tracker().all().size)
        tracker.unfollow("tt1")
        tracker.unfollow("tt1")
        assertTrue(tracker().all().isEmpty())
    }

    @Test
    fun theAlarmIsForWhateverComesFirst() {
        assertNull(FollowRules.nextWake(emptyList(), null, now))
        val checked = Follow("tt1", checkedAt = now)
        assertEquals(now + 6 * HOUR, FollowRules.nextWake(listOf(checked), null, now))
        assertEquals(now + HOUR, FollowRules.nextWake(listOf(checked.copy(error = "x")), null, now))
        assertEquals(now + HOUR / 2, FollowRules.nextWake(listOf(checked), now + HOUR / 2, now))
        val soon = checked.copy(next = Release(EpisodeNo(1, 2), now + HOUR))
        assertEquals(now + HOUR + 300_000, FollowRules.nextWake(listOf(soon), null, now))
        // Never a tight loop when a check is overdue.
        assertEquals(now + 600_000, FollowRules.nextWake(listOf(Follow("tt1")), null, now))
    }

    @Test
    fun theTvStaysAwakeOnlyAroundARelease() {
        assertFalse(FollowRules.awaitsRelease(emptyList(), now))
        assertFalse(FollowRules.awaitsRelease(listOf(now + 13 * HOUR), now))
        assertTrue(FollowRules.awaitsRelease(listOf(now + 11 * HOUR), now))
        assertTrue(FollowRules.awaitsRelease(listOf(now - 5 * HOUR), now))
        assertFalse(FollowRules.awaitsRelease(listOf(now - 7 * HOUR), now))
    }

    @Test
    fun followRowsCannotBeAutoPlayed() {
        val follow = StreamResponseBuilder.followRow(false, null, "u")
        assertEquals("🔔 Follow this series", follow.getString("name"))
        assertEquals("Download new episodes as they come out", follow.getString("description"))
        assertFalse(follow.getJSONObject("behaviorHints").has("bingeGroup"))
        val stop = StreamResponseBuilder.followRow(true, "Next: season 4", "u")
        assertEquals("🔕 Stop following", stop.getString("name"))
        assertEquals("Next: season 4", stop.getString("description"))
    }
}
