package app.offseason.tv

import java.util.concurrent.Executor

/**
 * Starts the server off the main thread and remembers how that went. Held by the application,
 * so a screen that is closed meanwhile does not leave the start half done. No Android here.
 */
class ServerControl(
    /** Returns something worth telling the viewer, such as a port other than the usual one. */
    private val startServer: () -> String?,
    private val isRunning: () -> Boolean,
    private val executor: Executor,
) {
    @Volatile
    private var starting = false

    @Volatile
    private var failure: String? = null

    /** Does not call [isRunning] while starting: that would block until the start is over. */
    fun status(): ServerStatus = when {
        starting -> ServerStatus(ServerPhase.STARTING)
        isRunning() -> ServerStatus(ServerPhase.RUNNING)
        failure != null -> ServerStatus(ServerPhase.FAILED, failure)
        else -> ServerStatus(ServerPhase.STOPPED)
    }

    /** [done] runs on the executor's thread. Does nothing while a start is already under way. */
    @Synchronized
    fun start(done: (note: String?) -> Unit = {}) {
        if (starting) return
        starting = true
        failure = null
        executor.execute {
            var note: String? = null
            try {
                note = startServer()
            } catch (e: Exception) {
                failure = e.message ?: e.javaClass.simpleName
            } finally {
                starting = false
            }
            done(note)
        }
    }

    /** The viewer stopped the server, so an earlier failure is old news. */
    fun stopped() {
        failure = null
    }
}
