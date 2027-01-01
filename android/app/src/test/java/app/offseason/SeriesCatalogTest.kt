package app.offseason

import app.offseason.panel.SeriesCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executor

class SeriesCatalogTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val direct = Executor { it.run() }
    private var now = 1_000L
    private var fetches = 0
    private var answer: String? = """{"meta":{"name":"Show","poster":"https://img/p.jpg","videos":[
        {"season":1,"episode":1,"name":"Pilot"},{"season":1,"number":2,"title":"Second"},
        {"season":0,"episode":1,"name":"Special"},{"season":1,"episode":3,"name":""}]}}"""

    private fun catalog(file: File) = SeriesCatalog(
        file,
        fetch = {
            fetches++
            answer
        },
        now = { now },
        executor = direct,
    )

    @Test
    fun parsesNameHttpsPosterAndEpisodeNames() {
        val info = SeriesCatalog.parse(answer!!)!!
        assertEquals("Show", info.name)
        assertEquals("https://img/p.jpg", info.poster)
        assertEquals(mapOf("1:1" to "Pilot", "1:2" to "Second"), info.episodes)
        assertNull(SeriesCatalog.parse("""{"meta":{"name":"x","poster":"http://img/p.jpg"}}""")!!.poster)
        assertNull(SeriesCatalog.parse("""{"meta":{}}"""))
        assertNull(SeriesCatalog.parse("<html>"))
    }

    @Test
    fun fetchesOnceThenAfterTheRefreshPeriodAndKeepsTheFile() {
        val file = File(folder.root, "series.json")
        val catalog = catalog(file)
        catalog.want(listOf("tt1", "not-an-id", "../x"))
        catalog.want(listOf("tt1"))
        assertEquals(1, fetches)
        assertEquals("Pilot", catalog.get("tt1")?.episodeName(1, 1))

        assertEquals("Show", catalog(file).get("tt1")?.name)
        catalog(file).want(listOf("tt1"))
        assertEquals(1, fetches)
        now += SeriesCatalog.REFRESH_AFTER_MS
        catalog(file).want(listOf("tt1"))
        assertEquals(2, fetches)
    }

    @Test
    fun aFailureKeepsWhatWasKnownAndWaitsBeforeRetrying() {
        val catalog = catalog(File(folder.root, "series.json"))
        catalog.want(listOf("tt1"))
        now += SeriesCatalog.REFRESH_AFTER_MS
        answer = null
        catalog.want(listOf("tt1"))
        catalog.want(listOf("tt1"))
        assertEquals(2, fetches)
        assertEquals("Show", catalog.get("tt1")?.name)
        now += SeriesCatalog.RETRY_AFTER_MS
        catalog.want(listOf("tt1"))
        assertEquals(3, fetches)
    }

    @Test
    fun aDamagedFileIsIgnored() {
        val file = folder.newFile("series.json").apply { writeText("{broken") }
        val catalog = catalog(file)
        assertNull(catalog.get("tt1"))
        catalog.want(listOf("tt1"))
        assertEquals("Show", catalog.get("tt1")?.name)
    }
}
