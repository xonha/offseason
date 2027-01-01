package app.offseason.panel

import fi.iki.elonen.NanoHTTPD
import java.io.DataInputStream

private val REASONS = mapOf(
    200 to "OK", 303 to "See Other", 401 to "Unauthorized", 400 to "Bad Request",
    403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed",
    413 to "Payload Too Large", 415 to "Unsupported Media Type", 429 to "Too Many Requests",
    500 to "Internal Server Error",
)

/** Puts [PanelRouter] behind NanoHTTPD. */
fun PanelRouter.serveHttp(
    session: NanoHTTPD.IHTTPSession,
    onError: (Exception) -> Unit = {},
): NanoHTTPD.Response {
    var read = 0
    val request = PanelRequest(
        method = session.method?.name ?: "GET",
        path = session.uri ?: "/",
        query = session.parameters.mapValues { it.value.firstOrNull().orEmpty() },
        headers = session.headers,
        body = { length ->
            val bytes = ByteArray(length)
            DataInputStream(session.inputStream).readFully(bytes)
            read = length
            bytes
        },
    )
    val reply = try {
        serve(request)
    } catch (e: Exception) {
        onError(e)
        error(500, e.message ?: e.javaClass.simpleName)
    }
    val status = object : NanoHTTPD.Response.IStatus {
        override fun getRequestStatus() = reply.status
        override fun getDescription() = "${reply.status} ${REASONS[reply.status].orEmpty()}"
    }
    val response = NanoHTTPD.newFixedLengthResponse(status, reply.type, reply.body.inputStream(), reply.body.size.toLong())
    reply.headers.forEach { (name, value) -> response.addHeader(name, value) }
    // A body that was not read would be taken for the next request on this connection.
    val unread = (session.headers["content-length"]?.toLongOrNull() ?: 0L) > read ||
        session.headers.containsKey("transfer-encoding")
    if (unread) response.closeConnection(true)
    return response
}
