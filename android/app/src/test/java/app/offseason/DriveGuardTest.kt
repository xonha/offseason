package app.offseason

import app.offseason.storage.Conditions
import app.offseason.storage.DriveGuard
import app.offseason.storage.EpisodeState
import app.offseason.storage.JobState
import app.offseason.storage.Mark
import app.offseason.storage.Pinning
import app.offseason.storage.SeasonEpisode
import app.offseason.storage.SeasonJob
import app.offseason.storage.SeasonRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

class DriveGuardTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun aDropIsAnInterruption() {
        val before = Mark(0, 0)
        val after = Mark(0, 0, driveDrops = 1)

        assertTrue(Conditions.interrupted(before, after))
        assertEquals(Conditions.DRIVE_DROPPED, Conditions.interruption(before, after))
        assertFalse(Conditions.interrupted(after, after))
    }

    /** What the queue does when a run ends in an interruption. */
    @Test
    fun aDropLeavesTheSourceAndThePartialInPlace() {
        val job = SeasonJob(
            imdb = "tt1",
            season = 1,
            dir = "/drive",
            episodes = listOf(
                SeasonEpisode("tt1:1:1", 1, state = EpisodeState.DOWNLOADING, cacheKey = "key"),
            ),
        )

        val waiting = SeasonRules.waiting(job, Conditions.DRIVE_DROPPED)

        assertEquals(JobState.WAITING, waiting.state)
        assertEquals(Conditions.DRIVE_DROPPED, waiting.reason)
        assertEquals("key", waiting.episodes.single().cacheKey)
        assertTrue(waiting.episodes.single().tried.isEmpty())
    }

    @Test
    fun aFailingWriteMeansTheDriveIsLostForGood() {
        var fail = true
        val guard = DriveGuard(probe = { if (fail) throw IOException("write failed: EIO (I/O error)") })

        assertFalse(guard.check())
        fail = false
        assertFalse(guard.check())
    }

    @Test
    fun aFullDriveIsNotADrop() {
        val guard = DriveGuard(probe = { throw IOException("write failed: ENOSPC (No space left on device)") })

        assertTrue(guard.check())
    }

    @Test
    fun aWorkingFolderStaysAliveAndIsLeftClean() {
        val root = folder.newFolder()
        val guard = DriveGuard.open(root, "key")!!

        assertTrue(guard.check())
        assertTrue(guard.check())
        // Nothing the listings, cleanup or size count would take for a video.
        assertTrue(root.listFiles()!!.none { it.isFile })
        assertTrue(Pinning.evictable(root, emptySet()).isEmpty())
        guard.close()
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test
    fun aVanishedFolderIsLostEvenAfterItComesBack() {
        val root = folder.newFolder()
        val guard = DriveGuard.open(root, "key")!!

        root.deleteRecursively()
        assertFalse(guard.check())
        root.mkdirs()
        assertFalse(guard.check())
    }

    /** A killed process closes nothing, so the file stays for the next run to find. */
    @Test
    fun aRunThatDidNotEndCleanlyIsRememberedForThatDownload() {
        val root = folder.newFolder()
        File(root, "tt1_a.mp4.part").writeText("x")
        DriveGuard.open(root, "tt1:a")!!

        assertTrue(DriveGuard.leftBehind(root, "tt1:a"))
        assertFalse(DriveGuard.leftBehind(root, "tt1:b"))
        val other = DriveGuard.open(root, "tt1:b")!!
        other.close()
        assertTrue(DriveGuard.leftBehind(root, "tt1:a"))
        assertFalse(DriveGuard.leftBehind(root, "tt1:b"))

        DriveGuard.open(root, "tt1:a")!!.close(keep = true)
        assertTrue(DriveGuard.leftBehind(root, "tt1:a"))
        DriveGuard.open(root, "tt1:a")!!.close()
        assertFalse(DriveGuard.leftBehind(root, "tt1:a"))
    }

    @Test
    fun aFileLeftForAPartialThatIsGoneIsDropped() {
        val root = folder.newFolder()
        DriveGuard.open(root, "gone")!!

        DriveGuard.open(root, "key")!!.close()

        assertFalse(DriveGuard.leftBehind(root, "gone"))
    }

    @Test
    fun driveErrorsAreToldFromSourceErrors() {
        assertTrue(DriveGuard.isDriveError("Torrent error: Input/output error"))
        assertTrue(DriveGuard.isDriveError("write failed: EIO (I/O error)"))
        assertTrue(DriveGuard.isDriveError("Torrent error: I/O error"))
        assertTrue(DriveGuard.isDriveError("Torrent error: Stale NFS file handle"))
        assertFalse(DriveGuard.isDriveError("Upstream HTTP 404"))
        assertFalse(DriveGuard.isDriveError("Torrent error: No space left on device"))
        assertFalse(DriveGuard.isDriveError(null))
    }

    @Test
    fun theTailOfAPartialIsFetchedAgain() {
        val part = folder.newFile("a.part")
        RandomAccessFile(part, "rw").use { it.setLength(100) }

        DriveGuard.trimTail(part, 30)
        assertEquals(70, part.length())
        DriveGuard.trimTail(part, 100)
        assertEquals(0, part.length())
        DriveGuard.trimTail(File(folder.root, "missing.part"), 30)
        assertFalse(File(folder.root, "missing.part").exists())
    }
}
