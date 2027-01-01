package app.offseason

import app.offseason.panel.ActionResult
import app.offseason.panel.BadRequest
import app.offseason.panel.ConfigData
import app.offseason.panel.ConfigPatch
import app.offseason.panel.LibraryData
import app.offseason.panel.LogData
import app.offseason.panel.PanelBackend
import app.offseason.panel.PanelJson
import app.offseason.panel.PanelRequest
import app.offseason.panel.PanelResponse
import app.offseason.panel.PanelRouter
import app.offseason.panel.SeasonAction
import app.offseason.panel.StateData
import app.offseason.panel.serveHttp
import app.offseason.server.AdminAuth
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.Socket

private class FakeBackend : PanelBackend {
    val calls = mutableListOf<String>()
    var patch: ConfigPatch? = null

    override fun state(): StateData = PanelFixtures.state
    override fun library(): LibraryData = PanelFixtures.library
    override fun config(): ConfigData = PanelFixtures.config
    override fun log(): LogData = PanelFixtures.log
    override fun logText(): String = PanelFixtures.log.text

    private fun done(call: String) = ActionResult(true, "did $call").also { calls += call }

    override fun updateConfig(patch: ConfigPatch): ActionResult {
        this.patch = patch
        return done("config")
    }

    override fun season(action: SeasonAction, jobId: String): Boolean {
        done("$action $jobId")
        return jobId == "tt1:1"
    }

    override fun unfollow(imdb: String): Boolean = (imdb == "tt1").also { done("unfollow $imdb") }
    override fun resumeFiles(keys: List<String>) = done("resume $keys")
    override fun deleteFiles(keys: List<String>) = done("delete $keys")
    override fun deleteCache() = done("deleteCache")
    override fun selectUsb(path: String) = done("usb $path")
    override fun setInternal(enabled: Boolean) = done("internal $enabled")
    override fun cancelDownload() = done("cancel")
    override fun clearLog() {
        done("clearLog")
    }
}

private val ASSET_DIR = File("src/main/assets/panel")

private class Panel {
    val backend = FakeBackend()
    val asked = mutableListOf<String>()
    val auth = AdminAuth({ 0L })
    val router = PanelRouter(
        auth = auth,
        pin = { "123456" },
        cookieName = "session",
        asset = { name ->
            asked += name
            File(ASSET_DIR, name).readBytes()
        },
        backend = backend,
    )
    private val token = (auth.login("123456", "123456") as AdminAuth.Login.Ok).token

    fun send(
        method: String,
        path: String,
        body: String? = null,
        signedIn: Boolean = true,
        type: String? = "application/json",
        origin: String? = "http://tv:7110",
        query: Map<String, String> = emptyMap(),
        extra: Map<String, String> = emptyMap(),
    ): PanelResponse {
        val headers = mutableMapOf("host" to "tv:7110")
        if (signedIn) headers["cookie"] = "session=$token"
        origin?.let { headers["origin"] = it }
        if (body != null) {
            type?.let { headers["content-type"] = it }
            headers["content-length"] = body.toByteArray().size.toString()
        }
        headers += extra
        return router.serve(
            PanelRequest(method, path, query, headers) { length -> body.orEmpty().toByteArray().copyOf(length) },
        )
    }
}

class PanelJsonTest {
    private val fixtures = File("../../tools/panel_fixtures")

    /** With UPDATE_PANEL_FIXTURES set the files are written instead of checked. */
    @Test
    fun documentsMatchTheFixturesThePageIsDevelopedAgainst() {
        val update = System.getenv("UPDATE_PANEL_FIXTURES") != null
        PanelFixtures.documents().forEach { (name, document) ->
            val file = File(fixtures, name)
            if (update) {
                file.parentFile?.mkdirs()
                file.writeText(document.toString(2) + "\n")
            }
            assertTrue("$name is out of date", document.similar(JSONObject(file.readText())))
        }
    }

    @Test
    fun downloadIsSentAsSeparateNumbers() {
        val download = PanelJson.state(PanelFixtures.state).getJSONObject("download")
        assertEquals("Pioneer One", download.getString("title"))
        assertEquals("Alone in the Night", download.getString("episodeTitle"))
        assertEquals(58, download.getInt("percent"))
        assertEquals(34, download.getInt("playablePercent"))
        assertEquals(14, download.getInt("peers"))
        assertTrue(PanelJson.state(PanelFixtures.idleState).isNull("download"))
    }

    @Test
    fun seasonsSayWhatTheyAreDoingAndWhy() {
        val seasons = PanelJson.state(PanelFixtures.state).getJSONArray("seasons")
        val states = (0 until seasons.length()).map { seasons.getJSONObject(it).getString("state") }
        assertEquals(listOf("downloading", "paused", "waiting"), states)
        assertEquals("drive is full", seasons.getJSONObject(1).getString("reason"))
        assertEquals("no source yet", seasons.getJSONObject(2).getString("reason"))
        val episodes = seasons.getJSONObject(0).getJSONArray("episodes")
        assertEquals("done", episodes.getJSONObject(0).getString("state"))
        assertEquals("deleted", episodes.getJSONObject(5).getString("state"))
        assertEquals(58, episodes.getJSONObject(2).getInt("progress"))
    }

    @Test
    fun libraryIsGroupedBySeriesAndSeasonWithMoviesApart() {
        val library = PanelJson.library(PanelFixtures.library)
        val series = library.getJSONArray("series")
        assertEquals(2, series.length())
        val radio = series.getJSONObject(0)
        assertEquals("Night Shift Radio", radio.getString("title"))
        val seasons = radio.getJSONArray("seasons")
        assertEquals(1, seasons.getJSONObject(0).getInt("season"))
        assertEquals(2, seasons.getJSONObject(1).getInt("season"))
        val pioneer = series.getJSONObject(1).getJSONArray("seasons").getJSONObject(0).getJSONArray("files")
        assertEquals(listOf(1, 2, 3), (0 until pioneer.length()).map { pioneer.getJSONObject(it).getInt("episode") })
        assertTrue(pioneer.getJSONObject(0).getBoolean("pinned"))
        val movies = library.getJSONArray("movies")
        assertEquals(1, movies.length())
        assertEquals("m1", movies.getJSONObject(0).getString("key"))
    }

    @Test
    fun configCarriesTheAppsSettings() {
        val config = PanelJson.config(PanelFixtures.config).getJSONObject("config")
        assertEquals("1080p", config.getString("streamQuality"))
        assertEquals("fastest", config.getString("resultMode"))
        assertEquals(100, config.getInt("cacheMaxGb"))
        assertEquals(11, config.length())
    }
}

class ConfigPatchTest {
    private fun refused(body: String) {
        try {
            ConfigPatch.parse(JSONObject(body))
            fail("accepted $body")
        } catch (_: BadRequest) {
        }
    }

    @Test
    fun onlyTheNamedSettingsChange() {
        val current = PanelFixtures.config.snapshot
        val next = ConfigPatch.parse(JSONObject("""{"cacheMaxGb":20,"allowTorrents":true}""")).applyTo(current)
        assertEquals(current.copy(cacheMaxGb = 20, allowTorrents = true), next)
        assertEquals(current, ConfigPatch.parse(JSONObject("{}")).applyTo(current))
    }

    @Test
    fun listsAreTrimmedAndDeduplicated() {
        val patch = ConfigPatch.parse(JSONObject("""{"cometManifestUrls":[" a ","a",""],"debridServices":[]}"""))
        assertEquals(listOf("a"), patch.cometManifestUrls)
        assertEquals(emptyList<String>(), patch.debridServices)
    }

    @Test
    fun valuesTheFormCouldNotSendAreRefused() {
        refused("""{"cacheMaxGb":0}""")
        refused("""{"cacheMaxGb":4097}""")
        refused("""{"cacheMaxGb":1.5}""")
        refused("""{"cacheMaxGb":"20"}""")
        refused("""{"streamQuality":"720p"}""")
        refused("""{"resultMode":""}""")
        refused("""{"autoNextEpisode":"true"}""")
        refused("""{"cometManifestUrls":"a"}""")
        refused("""{"debridServices":[1]}""")
        refused("""{"adminPin":"000000"}""")
        assertEquals(4096, ConfigPatch.parse(JSONObject("""{"cacheMaxGb":4096}""")).cacheMaxGb)
    }
}

class PanelRouterTest {
    private val panel = Panel()

    @Test
    fun everyApiRouteNeedsTheSession() {
        assertTrue(panel.router.apiRoutes.size >= 16)
        panel.router.apiRoutes.forEach { (path, methods) ->
            (methods + listOf("DELETE", "HEAD")).forEach { method ->
                val reply = panel.send(method, path, body = "{}", signedIn = false)
                assertEquals("$method $path", 401, reply.status)
                assertEquals("login required", JSONObject(reply.text).getString("error"))
            }
        }
        assertEquals(401, panel.send("GET", "/api/nothing", signedIn = false).status)
        assertEquals(401, panel.send("GET", "/logs.txt", signedIn = false).status)
        assertEquals(emptyList<String>(), panel.backend.calls)
    }

    @Test
    fun readsAnswerWithJson() {
        listOf("/api/state", "/api/library", "/api/config", "/api/log").forEach {
            val reply = panel.send("GET", it)
            assertEquals(it, 200, reply.status)
            assertTrue(reply.type.startsWith("application/json"))
            JSONObject(reply.text)
        }
        assertEquals(PanelFixtures.log.text, panel.send("GET", "/logs.txt").text)
    }

    @Test
    fun everyWriteRefusesAnotherOriginAndOtherContentTypes() {
        panel.router.apiRoutes.forEach { (path, methods) ->
            methods.filter { it != "GET" }.forEach { method ->
                assertEquals(path, 403, panel.send(method, path, "{}", origin = "http://evil.example").status)
                assertEquals(path, 403, panel.send(method, path, "{}", origin = "null").status)
                assertEquals(path, 415, panel.send(method, path, "{}", type = "text/plain").status)
                assertEquals(path, 415, panel.send(method, path, "{}", type = null).status)
            }
        }
        assertEquals(403, panel.send("POST", "/login", "pin=123456", origin = "http://evil.example").status)
        assertEquals(emptyList<String>(), panel.backend.calls)
    }

    @Test
    fun wrongMethodUnknownPathAndBadBodies() {
        val wrong = panel.send("GET", "/api/cache/delete")
        assertEquals(405, wrong.status)
        assertEquals("POST", wrong.headers["Allow"])
        assertEquals(405, panel.send("POST", "/api/state", "{}").status)
        assertEquals(405, panel.send("PUT", "/settings", "{}").status)
        assertEquals(404, panel.send("GET", "/api/nothing").status)
        assertEquals(404, panel.send("GET", "/api").status)
        assertEquals(400, panel.send("POST", "/api/files/delete", "not json").status)
        assertEquals(400, panel.send("POST", "/api/files/delete", """{"keys":[]}""").status)
        assertEquals(400, panel.send("POST", "/api/files/delete", """{"keys":"a"}""").status)
        assertEquals(400, panel.send("POST", "/api/storage/internal", "{}").status)
        assertEquals(400, panel.send("POST", "/api/seasons/pause", "{}").status)
        assertEquals(400, panel.send("PUT", "/api/config", """{"cacheMaxGb":0}""").status)
        assertEquals(400, panel.send("POST", "/api/cache/delete", "{}", extra = mapOf("transfer-encoding" to "chunked")).status)
        val big = """{"x":"${"a".repeat(PanelRouter.MAX_BODY.toInt())}"}"""
        assertEquals(413, panel.send("PUT", "/api/config", big).status)
        assertEquals(413, panel.send("POST", "/login", big).status)
        assertEquals(emptyList<String>(), panel.backend.calls)
    }

    @Test
    fun actionsReachTheBackend() {
        fun post(path: String, body: String) = panel.send("POST", path, body)
        listOf("pause", "resume", "retry", "cancel").forEach {
            assertEquals(200, post("/api/seasons/$it", """{"job":"tt1:1"}""").status)
        }
        assertEquals(404, post("/api/seasons/pause", """{"job":"tt2:1"}""").status)
        assertEquals(200, post("/api/follows/remove", """{"imdb":"tt1"}""").status)
        assertEquals(404, post("/api/follows/remove", """{"imdb":"tt2"}""").status)
        assertEquals(200, post("/api/files/resume", """{"keys":["a"]}""").status)
        assertEquals(200, post("/api/files/delete", """{"keys":["a","b"]}""").status)
        assertEquals(200, post("/api/cache/delete", "{}").status)
        assertEquals(200, post("/api/storage/usb", """{"path":"/storage/X"}""").status)
        assertEquals(200, post("/api/storage/internal", """{"enabled":false}""").status)
        assertEquals(200, post("/api/download/cancel", "{}").status)
        assertEquals(200, post("/api/log/clear", "{}").status)
        val saved = panel.send("PUT", "/api/config", """{"debugLog":true}""", type = "application/json; charset=utf-8")
        assertEquals("did config", JSONObject(saved.text).getString("message"))
        assertEquals(true, panel.backend.patch?.debugLog)
        assertEquals(
            listOf(
                "PAUSE tt1:1", "RESUME tt1:1", "RETRY tt1:1", "CANCEL tt1:1", "PAUSE tt2:1", "unfollow tt1",
                "unfollow tt2", "resume [a]", "delete [a, b]", "deleteCache", "usb /storage/X", "internal false",
                "cancel", "clearLog", "config",
            ),
            panel.backend.calls,
        )
    }

    @Test
    fun onlyTheListedFilesAreServed() {
        PanelRouter.ASSETS.forEach { (name, type) ->
            val reply = panel.send("GET", "/panel/$name", signedIn = false)
            assertEquals(name, 200, reply.status)
            assertEquals(type, reply.type)
            assertTrue(name, reply.body.isNotEmpty())
        }
        panel.asked.clear()
        listOf(
            "", "index.html", "login.html", "../index.html", "../../AndroidManifest.xml", "..%2Fstyle.css",
            "/style.css", "./style.css", "style.css/", "style.css/..", "STYLE.CSS", "nothing.js", "..\\style.css",
        ).forEach {
            val reply = panel.send("GET", "/panel/$it", signedIn = false)
            assertEquals(it, 404, reply.status)
        }
        assertEquals(emptyList<String>(), panel.asked)
        assertEquals(405, panel.send("POST", "/panel/app.js", "{}").status)
        // A file added to the folder has to be added to the list.
        val onDisk = ASSET_DIR.list().orEmpty().toSet() - setOf("index.html", "login.html")
        assertEquals(PanelRouter.ASSETS.keys, onDisk)
    }

    @Test
    fun stremiosRoutesAreLeftAlone() {
        listOf(
            "/manifest.json", "/health", "/stream/series/tt1.json", "/video/a", "/season/tt1/1.mp4",
            "/follow/tt1.mp4", "/test", "/status", "/cache", "/cancel", "/panel",
        ).forEach { assertTrue(it, !panel.router.handles(it)) }
        listOf("/settings", "/logs", "/logs.txt", "/login", "/api/state", "/panel/app.js")
            .forEach { assertTrue(it, panel.router.handles(it)) }
    }

    @Test
    fun pagesAskForThePinAndComeBack() {
        val refused = panel.send("GET", "/logs", signedIn = false)
        assertEquals(401, refused.status)
        assertTrue(refused.text.contains("""name="next" value="/logs""""))
        assertEquals(200, panel.send("GET", "/settings").status)
        assertTrue(panel.send("GET", "/settings").text.contains("/panel/app.js"))
        val odd = panel.send("GET", "/login", signedIn = false, query = mapOf("next" to "\"><script>"))
        assertTrue(odd.text.contains("""value="/settings""""))

        fun login(pin: String) = panel.send(
            "POST", "/login", "pin=$pin&next=%2Flogs", signedIn = false, type = "application/x-www-form-urlencoded",
        )
        val ok = login("123456")
        assertEquals(303, ok.status)
        assertEquals("/logs", ok.headers["Location"])
        assertTrue(ok.headers.getValue("Set-Cookie").endsWith("; Path=/; HttpOnly; SameSite=Strict"))
        repeat(4) { assertEquals(401, login("000000").status) }
        login("000000")
        val locked = login("123456")
        assertEquals(429, locked.status)
        assertTrue(locked.text.contains("Too many attempts. Wait 30 s."))
    }

    @Test
    fun responsesCarryTheSecurityHeaders() {
        listOf(panel.send("GET", "/settings"), panel.send("GET", "/api/state"), panel.send("GET", "/panel/app.js"))
            .forEach {
                val policy = it.headers.getValue("Content-Security-Policy")
                assertTrue(policy.contains("default-src 'self'"))
                assertTrue(policy.contains("img-src 'self' https:"))
                assertTrue(policy.contains("frame-ancestors 'none'"))
                assertTrue(!policy.contains("unsafe"))
                assertEquals("nosniff", it.headers["X-Content-Type-Options"])
                assertNull(it.headers["Access-Control-Allow-Origin"])
            }
    }

    /** The policy forbids inline code and styles, and text from outside is never parsed as HTML. */
    @Test
    fun pagesHaveNothingInlineAndScriptsNeverParseHtml() {
        listOf("index.html", "login.html").forEach {
            val page = File(ASSET_DIR, it).readText()
            assertTrue(it, !Regex("""<style|\sstyle=|\son\w+=""").containsMatchIn(page))
            assertTrue(it, !Regex("""<script(?![^>]*\ssrc=)""").containsMatchIn(page))
        }
        ASSET_DIR.listFiles().orEmpty().filter { it.name.endsWith(".js") }.forEach {
            val script = it.readText()
            listOf("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval(", "new Function")
                .forEach { bad -> assertTrue("${it.name} uses $bad", !script.contains(bad)) }
        }
    }

    /** Over a real socket: the body is read, and a refused one does not become the next request. */
    @Test
    fun worksBehindTheHttpServer() {
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response = panel.router.serveHttp(session)
        }
        server.start()
        try {
            val token = (panel.auth.login("123456", "123456") as AdminAuth.Login.Ok).token
            fun exchange(request: String): String = Socket("127.0.0.1", server.listeningPort).use { socket ->
                socket.soTimeout = 5_000
                socket.getOutputStream().write(request.toByteArray())
                socket.shutdownOutput()
                socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
            val body = """{"keys":["a"]}"""
            val head = "POST /api/files/delete HTTP/1.1\r\nHost: tv\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.length}\r\n"
            val done = exchange("${head}Cookie: session=$token\r\n\r\n$body")
            assertTrue(done, done.startsWith("HTTP/1.1 200 OK"))
            assertTrue(done.contains("did delete [a]"))
            val refused = exchange("${head}\r\n$body")
            assertTrue(refused, refused.startsWith("HTTP/1.1 401 Unauthorized"))
            assertTrue(refused, refused.contains("connection: close", ignoreCase = true))
            assertEquals(1, Regex("HTTP/1.1 ").findAll(refused).count())
        } finally {
            server.stop()
        }
    }
}
