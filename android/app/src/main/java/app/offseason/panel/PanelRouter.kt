package app.offseason.panel

import app.offseason.server.AdminAuth
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URLDecoder

class PanelRequest(
    val method: String,
    /** Decoded, without the query. */
    val path: String,
    val query: Map<String, String> = emptyMap(),
    /** Names in lower case. */
    val headers: Map<String, String> = emptyMap(),
    /** Reads exactly that many bytes of the body. */
    val body: (length: Int) -> ByteArray = { ByteArray(0) },
)

class PanelResponse(
    val status: Int,
    val type: String,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap(),
) {
    val text: String get() = body.toString(Charsets.UTF_8)
}

/**
 * Everything the web panel is served from: its page, its files, the login and the JSON API.
 * No Android here. Stremio's routes are not its business.
 */
class PanelRouter(
    private val auth: AdminAuth,
    private val pin: () -> String,
    private val cookieName: String,
    /** Only ever asked for a name out of [ASSETS]. */
    private val asset: (name: String) -> ByteArray,
    private val backend: PanelBackend,
) {
    private class Route(val get: (() -> JSONObject)? = null, val write: Pair<String, (JSONObject) -> JSONObject>? = null) {
        val methods: List<String> = listOfNotNull(get?.let { "GET" }, write?.first)
    }

    private val routes: Map<String, Route> = mapOf(
        "/api/state" to Route(get = { PanelJson.state(backend.state()) }),
        "/api/library" to Route(get = { PanelJson.library(backend.library()) }),
        "/api/config" to Route(
            get = { PanelJson.config(backend.config()) },
            write = "PUT" to { body -> result(backend.updateConfig(ConfigPatch.parse(body))) },
        ),
        "/api/log" to Route(get = { PanelJson.log(backend.log()) }),
        "/api/log/clear" to post {
            backend.clearLog()
            result(ActionResult(true, "Log cleared"))
        },
        "/api/seasons/pause" to post { season(SeasonAction.PAUSE, it) },
        "/api/seasons/resume" to post { season(SeasonAction.RESUME, it) },
        "/api/seasons/retry" to post { season(SeasonAction.RETRY, it) },
        "/api/seasons/cancel" to post { season(SeasonAction.CANCEL, it) },
        "/api/follows/remove" to post {
            if (!backend.unfollow(text(it, "imdb"))) throw NotFound("that series is not followed")
            result(ActionResult(true, "No longer following"))
        },
        "/api/files/resume" to post { result(backend.resumeFiles(keys(it))) },
        "/api/files/delete" to post { result(backend.deleteFiles(keys(it))) },
        "/api/cache/delete" to post { result(backend.deleteCache()) },
        "/api/storage/usb" to post { result(backend.selectUsb(text(it, "path"))) },
        "/api/storage/internal" to post {
            val enabled = it.opt("enabled") as? Boolean ?: throw BadRequest("enabled must be true or false")
            result(backend.setInternal(enabled))
        },
        "/api/download/cancel" to post { result(backend.cancelDownload()) },
    )

    /** Path to the methods it takes. */
    val apiRoutes: Map<String, List<String>> get() = routes.mapValues { it.value.methods }

    private fun post(handler: (JSONObject) -> JSONObject) = Route(write = "POST" to handler)

    private fun season(action: SeasonAction, body: JSONObject): JSONObject {
        if (!backend.season(action, text(body, "job"))) throw NotFound("that season is not in the queue")
        return result(ActionResult(true, ""))
    }

    private fun result(r: ActionResult): JSONObject = JSONObject().put("ok", r.ok).put("message", r.message)

    private fun text(body: JSONObject, name: String): String =
        (body.opt(name) as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: throw BadRequest("$name is required")

    private fun keys(body: JSONObject): List<String> {
        val array = body.opt("keys") as? JSONArray ?: throw BadRequest("keys must be a list")
        val keys = (0 until array.length()).map { array.get(it) as? String ?: throw BadRequest("keys must hold text") }
        return keys.filter { it.isNotBlank() }.distinct().ifEmpty { throw BadRequest("nothing selected") }
    }

    fun handles(path: String): Boolean =
        path in PAGES || path == "/login" || path == "/logs.txt" || path == "/api" ||
            path.startsWith("/api/") || path.startsWith("/panel/")

    fun serve(request: PanelRequest): PanelResponse = try {
        dispatch(request)
    } catch (e: BadRequest) {
        error(400, e.message.orEmpty())
    } catch (e: NotFound) {
        error(404, e.message.orEmpty())
    }

    private fun dispatch(request: PanelRequest): PanelResponse {
        val path = request.path
        val reading = request.method == "GET" || request.method == "HEAD"

        if (path.startsWith("/panel/")) {
            // An exact name from a fixed list: nothing from the request reaches the loader.
            val name = path.removePrefix("/panel/")
            val type = ASSETS[name] ?: return error(404, "not found")
            if (!reading) return notAllowed(listOf("GET"))
            val cache = if (name.endsWith(".woff2")) "public, max-age=604800" else "no-store"
            return response(200, type, asset(name), mapOf("Cache-Control" to cache))
        }
        if (!reading && !AdminAuth.originAllowed(request.headers["origin"], request.headers["host"])) {
            return error(403, "cross-origin request refused")
        }
        if (path == "/login") return login(request)

        if (!auth.isValid(AdminAuth.cookie(request.headers["cookie"], cookieName))) {
            return if (reading && path in PAGES) {
                loginPage(401, AdminAuth.landing(path.removeSuffix("/")))
            } else {
                error(401, "login required")
            }
        }

        if (path in PAGES) {
            if (!reading) return notAllowed(listOf("GET"))
            return response(200, HTML, asset("index.html"))
        }
        if (path == "/logs.txt") {
            if (!reading) return notAllowed(listOf("GET"))
            return response(200, "text/plain; charset=utf-8", backend.logText().toByteArray())
        }
        return api(request, reading)
    }

    private fun api(request: PanelRequest, reading: Boolean): PanelResponse {
        val route = routes[request.path] ?: return error(404, "not found")
        if (reading) {
            return route.get?.let { json(200, it()) } ?: notAllowed(route.methods)
        }
        val write = route.write?.takeIf { it.first == request.method } ?: return notAllowed(route.methods)
        val type = request.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase()
        if (type != "application/json") return error(415, "send application/json")
        val text = readBody(request) ?: return error(413, "request too large")
        val body = try {
            JSONObject(text)
        } catch (_: JSONException) {
            throw BadRequest("the body is not a JSON object")
        }
        return json(200, write.second(body))
    }

    /** Null when it is over the limit. */
    private fun readBody(request: PanelRequest): String? {
        if (request.headers.containsKey("transfer-encoding")) throw BadRequest("send a Content-Length")
        val header = request.headers["content-length"] ?: return ""
        val length = header.trim().toLongOrNull()?.takeIf { it >= 0 } ?: throw BadRequest("bad Content-Length")
        if (length > MAX_BODY) return null
        return request.body(length.toInt()).toString(Charsets.UTF_8)
    }

    private fun login(request: PanelRequest): PanelResponse {
        if (request.method == "GET" || request.method == "HEAD") {
            return loginPage(200, AdminAuth.landing(request.query["next"]))
        }
        if (request.method != "POST") return notAllowed(listOf("GET", "POST"))
        val form = form(readBody(request) ?: return error(413, "request too large"))
        val next = AdminAuth.landing(form["next"] ?: request.query["next"])
        return when (val result = auth.login(form["pin"]?.trim().orEmpty(), pin())) {
            is AdminAuth.Login.Ok -> response(
                303,
                "text/plain",
                ByteArray(0),
                mapOf(
                    "Location" to next,
                    "Set-Cookie" to "$cookieName=${result.token}; Path=/; HttpOnly; SameSite=Strict",
                ),
            )
            AdminAuth.Login.Wrong -> loginPage(401, next, "Wrong PIN.")
            is AdminAuth.Login.Locked ->
                loginPage(429, next, "Too many attempts. Wait ${(result.retryInMs + 999) / 1000} s.")
        }
    }

    private fun form(body: String): Map<String, String> = body.split('&').filter { '=' in it }.associate {
        val (name, value) = it.split('=', limit = 2)
        decode(name) to decode(value)
    }

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault("")

    /** [next] has been through [AdminAuth.landing] and [message] is one of ours. */
    private fun loginPage(status: Int, next: String, message: String? = null): PanelResponse {
        val page = asset("login.html").toString(Charsets.UTF_8)
            .replace("{{next}}", next)
            .replace("{{message}}", message.orEmpty())
        return response(status, HTML, page.toByteArray())
    }

    private fun notAllowed(allowed: List<String>): PanelResponse =
        error(405, "method not allowed", mapOf("Allow" to allowed.joinToString(", ")))

    private fun json(status: Int, body: JSONObject, headers: Map<String, String> = emptyMap()): PanelResponse =
        response(status, "application/json; charset=utf-8", body.toString().toByteArray(), headers)

    fun error(status: Int, message: String, headers: Map<String, String> = emptyMap()): PanelResponse =
        json(status, JSONObject().put("error", message), headers)

    private fun response(
        status: Int,
        type: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
    ): PanelResponse = PanelResponse(status, type, body, SECURITY_HEADERS + headers)

    companion object {
        const val MAX_BODY = 64 * 1024L
        private const val HTML = "text/html; charset=utf-8"
        private const val SCRIPT = "text/javascript; charset=utf-8"
        private val PAGES = setOf("/settings", "/settings/", "/logs", "/logs/")

        /** Every file the panel is made of. login.html is only sent as the login page. */
        val ASSETS: Map<String, String> = mapOf(
            "style.css" to "text/css; charset=utf-8",
            "app.js" to SCRIPT,
            "dom.js" to SCRIPT,
            "api.js" to SCRIPT,
            "icons.js" to SCRIPT,
            "downloads.js" to SCRIPT,
            "library.js" to SCRIPT,
            "sources.js" to SCRIPT,
            "settings.js" to SCRIPT,
            "log.js" to SCRIPT,
            "logo.png" to "image/png",
            "jakarta-latin.woff2" to "font/woff2",
            "jakarta-latin-ext.woff2" to "font/woff2",
            "OFL.txt" to "text/plain; charset=utf-8",
        )

        val SECURITY_HEADERS: Map<String, String> = mapOf(
            "Content-Security-Policy" to
                "default-src 'self'; img-src 'self' https:; object-src 'none'; base-uri 'none'; " +
                "form-action 'self'; frame-ancestors 'none'",
            "X-Content-Type-Options" to "nosniff",
            "X-Frame-Options" to "DENY",
            // Not no-referrer: a browser then sends "Origin: null" on the panel's own forms.
            "Referrer-Policy" to "same-origin",
            "Cache-Control" to "no-store",
        )
    }
}
