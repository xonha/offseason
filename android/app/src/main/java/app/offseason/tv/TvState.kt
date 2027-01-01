package app.offseason.tv

import app.offseason.panel.DownloadData
import app.offseason.panel.PanelJson
import app.offseason.panel.StateData
import app.offseason.panel.StorageData
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/* What the TV screen shows, worked out from plain data so it can be tested without Android. */

enum class ServerPhase { STOPPED, STARTING, RUNNING, FAILED }

data class ServerStatus(val phase: ServerPhase, val reason: String? = null)

data class TvInput(
    val server: ServerStatus,
    val pin: String,
    /** Null when the TV has no address on the local network. */
    val lanHost: String?,
    val port: Int,
    val hasSources: Boolean,
    val data: StateData,
)

data class NowCard(
    val title: String,
    /** Season, episode, percent and speed. */
    val detail: String,
    val episodeTitle: String?,
    val percent: Int?,
    val posterUrl: String?,
)

data class SetupStep(val text: String, val done: Boolean)

data class ComingUp(val title: String, val detail: String)

data class TvState(
    val phase: ServerPhase,
    val serverText: String,
    val pin: String,
    /** The panel's address, also the whole content of the QR code. Null without a network. */
    val address: String?,
    val addressHint: String?,
    val now: NowCard?,
    val idleTitle: String,
    val idleText: String,
    /** Empty once storage and sources are set up; [comingUp] is shown then. */
    val setup: List<SetupStep>,
    val comingUp: List<ComingUp>,
    val canCancel: Boolean,
    val storageName: String,
    val usage: String,
    val usedPercent: Int,
    val problem: String?,
) {
    companion object {
        const val COMING_UP_LINES = 3

        fun from(input: TvInput): TvState {
            val data = input.data
            val running = input.server.phase == ServerPhase.RUNNING
            val address = input.lanHost?.let { "http://$it:${input.port}/settings" }
            val next = comingUp(data)
            val now = data.download?.let { now(it, data) }
            val stopped = input.server.phase == ServerPhase.STOPPED || input.server.phase == ServerPhase.FAILED
            return TvState(
                phase = input.server.phase,
                serverText = when (input.server.phase) {
                    ServerPhase.STOPPED -> "Server stopped"
                    ServerPhase.STARTING -> "Starting server…"
                    ServerPhase.RUNNING -> "Server running"
                    ServerPhase.FAILED -> "Server failed" + input.server.reason?.let { ": $it" }.orEmpty()
                },
                pin = input.pin.chunked(3).joinToString(" "),
                address = address,
                addressHint = when {
                    address == null -> "No network. Connect the TV to Wi-Fi or Ethernet."
                    !running -> "The panel opens once the server is running."
                    else -> null
                },
                now = now,
                idleTitle = if (stopped) "Server stopped" else "Idle, ready for Stremio",
                idleText = when {
                    stopped -> "Start the server to use Stremio."
                    next.isEmpty() -> "Nothing downloading"
                    else -> "Next: ${next.first().title}, ${next.first().detail}"
                },
                setup = setup(input),
                comingUp = next.take(COMING_UP_LINES),
                canCancel = data.download != null,
                storageName = storageName(data.storage),
                usage = usage(data.storage),
                usedPercent = usedPercent(data.storage),
                problem = data.storage.problem?.let { "Storage problem: $it" },
            )
        }

        private fun now(download: DownloadData, data: StateData): NowCard {
            val imdb = PanelJson.seriesOf(download.type, download.id)
            val info = imdb?.let { data.series[it] }
            val parts = download.id.orEmpty().split(':')
            val season = parts.getOrNull(1)?.toIntOrNull().takeIf { imdb != null }
            val episode = parts.getOrNull(2)?.toIntOrNull().takeIf { imdb != null }
            val have = maxOf(download.readyBytes, download.verifiedBytes)
            val percent = if (download.totalBytes > 0) {
                (have * 100 / download.totalBytes).toInt().coerceIn(0, 100)
            } else {
                null
            }
            return NowCard(
                title = info?.name ?: download.release,
                detail = listOfNotNull(
                    if (season != null && episode != null) "S$season E$episode" else null,
                    percent?.let { "$it%" } ?: "…",
                    speed(download.bytesPerSec),
                ).joinToString(" · "),
                episodeTitle = if (season != null && episode != null) info?.episodeName(season, episode) else null,
                percent = percent,
                posterUrl = info?.poster,
            )
        }

        /** Seasons in the queue first, then followed series, the nearest date first. */
        private fun comingUp(data: StateData): List<ComingUp> {
            val seasons = data.jobs.mapNotNull { job ->
                val state = PanelJson.seasonState(job).first
                if (state == "finished" || state == "downloading") return@mapNotNull null
                val title = data.series[job.imdb]?.name ?: job.title.ifBlank { job.imdb }
                val label = state.replaceFirstChar { it.uppercase() }
                ComingUp("$title · Season ${job.season}", "$label, ${job.done} of ${job.episodes.size}")
            }
            val follows = data.follows.sortedBy { it.next?.atMs ?: Long.MAX_VALUE }.map { follow ->
                ComingUp(
                    data.series[follow.imdb]?.name ?: follow.title.ifBlank { follow.imdb },
                    follow.next?.let { "S${it.no.season} E${it.no.episode}, ${day(it.atMs)}" } ?: "Not announced",
                )
            }
            return seasons + follows
        }

        private fun setup(input: TvInput): List<SetupStep> {
            val hasStorage = input.data.storage.mode != "none"
            if (hasStorage && input.hasSources) return emptyList()
            return listOf(
                SetupStep("Choose storage. USB is best.", hasStorage),
                SetupStep("Add sources in the panel, on your phone.", input.hasSources),
                SetupStep("In Stremio, add 127.0.0.1:${input.port}/manifest.json", false),
            )
        }

        private fun storageName(storage: StorageData): String = when (storage.mode) {
            "none" -> "No storage selected"
            "internal" -> "Internal storage"
            else -> storage.label ?: "USB drive"
        }

        private fun usage(storage: StorageData): String {
            if (storage.mode == "none") return ""
            val files = if (storage.files == 1) "1 file" else "${storage.files} files"
            return "${bytes(storage.usedBytes)} of ${bytes(storage.limitBytes)} · $files"
        }

        private fun usedPercent(storage: StorageData): Int {
            if (storage.mode == "none" || storage.limitBytes <= 0 || storage.usedBytes <= 0) return 0
            return (storage.usedBytes * 100 / storage.limitBytes).toInt().coerceIn(1, 100)
        }

        fun speed(bytesPerSec: Long): String =
            if (bytesPerSec > 0) "%.1f MB/s".format(Locale.US, bytesPerSec / (1024.0 * 1024.0)) else "Waiting"

        /** Rounded the way the panel rounds. */
        fun bytes(count: Long): String {
            if (count <= 0) return "0 MB"
            val gb = count / (1024.0 * 1024.0 * 1024.0)
            return when {
                gb >= 100 -> "${Math.round(gb)} GB"
                gb >= 1 -> "%.1f GB".format(Locale.US, gb)
                else -> "${maxOf(1, Math.round(count / (1024.0 * 1024.0)))} MB"
            }
        }

        private fun day(ms: Long): String = SimpleDateFormat("EEE, MMM d", Locale.US).format(Date(ms))
    }
}
