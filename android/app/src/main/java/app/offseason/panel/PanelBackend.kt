package app.offseason.panel

/** A request the API cannot act on; the message goes back to the panel. */
class BadRequest(message: String) : Exception(message)

/** The thing an action named is not there. */
class NotFound(message: String) : Exception(message)

data class ActionResult(val ok: Boolean, val message: String)

enum class SeasonAction { PAUSE, RESUME, RETRY, CANCEL }

/** What the panel can see and do. [AndroidBackend] on the TV, a fake in the tests. */
interface PanelBackend {
    fun state(): StateData
    fun library(): LibraryData
    fun config(): ConfigData
    fun log(): LogData
    fun logText(): String

    fun updateConfig(patch: ConfigPatch): ActionResult
    /** False when there is no such job. */
    fun season(action: SeasonAction, jobId: String): Boolean
    /** False when the series is not followed. */
    fun unfollow(imdb: String): Boolean
    fun resumeFiles(keys: List<String>): ActionResult
    fun deleteFiles(keys: List<String>): ActionResult
    fun deleteCache(): ActionResult
    fun selectUsb(path: String): ActionResult
    fun setInternal(enabled: Boolean): ActionResult
    fun cancelDownload(): ActionResult
    fun clearLog()
}
