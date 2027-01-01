package app.offseason

import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import app.offseason.config.AddonConfig
import app.offseason.model.UsbVolume
import app.offseason.net.LanAddress
import app.offseason.net.LanReachability
import app.offseason.panel.AndroidBackend
import app.offseason.server.RequestLog
import app.offseason.server.ServerManager
import app.offseason.storage.DiskQuota
import app.offseason.storage.DownloadEngine
import app.offseason.storage.Follows
import app.offseason.storage.SeasonQueue
import app.offseason.storage.StorageMode
import app.offseason.storage.UsbDriveDetector
import app.offseason.torrent.TorrentEngine
import app.offseason.tv.PosterCache
import app.offseason.tv.QrCode
import app.offseason.tv.ServerPhase
import app.offseason.tv.TvForm
import app.offseason.tv.TvInput
import app.offseason.tv.TvState
import app.offseason.tv.showForm
import app.offseason.tv.showChoices
import app.offseason.tv.showOnTv
import app.offseason.tv.showReport
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The TV screen. What it shows is worked out in [TvState]; this binds it and runs the actions. */
class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val offseason get() = application as OffseasonApp
    private val backend by lazy { AndroidBackend(applicationContext, offseason.seriesCatalog) }
    private val posters by lazy { PosterCache(File(cacheDir, "posters"), offseason.httpClient) }

    /** Asks the refresh loop not to wait for its next turn. */
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var refreshJob: Job? = null
    private var noticeJob: Job? = null
    private var shown: TvState? = null
    private var qrFor: String? = null
    private var posterFor: String? = null
    private var posterFailedAt = 0L
    private var choosingStorage = false

    private lateinit var btnServer: Button
    private lateinit var btnHealth: Button
    private lateinit var btnStorage: Button
    private lateinit var btnConfig: Button
    private lateinit var btnRefreshIp: Button
    private lateinit var btnCancel: Button
    private lateinit var btnDelete: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnServer = findViewById(R.id.btnServer)
        btnHealth = findViewById(R.id.btnHealthCheck)
        btnStorage = findViewById(R.id.btnPickUsb)
        btnConfig = findViewById(R.id.btnEditConfig)
        btnRefreshIp = findViewById(R.id.btnRefreshIp)
        btnCancel = findViewById(R.id.btnCancelDownload)
        btnDelete = findViewById(R.id.btnDeleteCache)
        roundLogo()
        text(R.id.creditsText).text = getString(R.string.tv_credits, BuildConfig.VERSION_NAME)

        btnServer.setOnClickListener { toggleServer() }
        btnHealth.setOnClickListener { runHealthCheck() }
        btnStorage.setOnClickListener { promptStorage(force = true) }
        btnConfig.setOnClickListener { promptEditConfig() }
        btnRefreshIp.setOnClickListener { refreshLanIp(showDialogIfMultiple = true) }
        btnCancel.setOnClickListener { promptCancelDownload() }
        btnDelete.setOnClickListener { promptDeleteCache() }
        wireFocus(canCancel = false)

        // Reopening the app after it was killed picks the season download back up.
        if (!isServerUp() && !Prefs.stoppedByUser(this) &&
            (SeasonQueue.hasPendingWork() || Follows.all().isNotEmpty()) &&
            StorageMode.isReady(this)
        ) {
            startServer()
        }
        (if (isServerUp()) btnHealth else btnServer).requestFocus()
        showServerButton(if (isServerUp()) offseason.serverControl.status().phase else ServerPhase.STOPPED)

        refreshLanIp(showDialogIfMultiple = Prefs.manualLanHost(this) == null)
        if (Prefs.cacheDirPath(this) == null) {
            promptStorage(force = false)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshJob?.cancel()
        refreshJob = scope.launch {
            while (true) {
                try {
                    render(withContext(Dispatchers.IO) { TvState.from(input()) })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "screen refresh failed", e)
                }
                withTimeoutOrNull(REFRESH_MS) { wake.receive() }
            }
        }
    }

    override fun onPause() {
        refreshJob?.cancel()
        refreshJob = null
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun roundLogo() {
        val logo = BitmapFactory.decodeResource(resources, R.drawable.ic_logo)
        findViewById<ImageView>(R.id.logoImage).setImageDrawable(
            RoundedBitmapDrawableFactory.create(resources, logo).apply { cornerRadius = logo.width / 4f },
        )
    }

    private fun refreshNow() {
        wake.trySend(Unit)
    }

    /** Reads the drive and the network, so not on the main thread. */
    private fun input(): TvInput {
        val addresses = Prefs.allDetected(this)
        val detected = Prefs.detectedLanHost(this)
        if (addresses.isNotEmpty() && addresses.none { it.address == detected }) {
            Prefs.refreshDetectedLanIp(this)
        }
        return TvInput(
            server = offseason.serverControl.status(),
            pin = Prefs.adminPin(this),
            lanHost = if (addresses.isEmpty()) null else Prefs.lanHost(this),
            port = Prefs.serverPort(this),
            hasSources = AddonConfig.load(this).hasAnyUpstream(),
            data = backend.state(),
        )
    }

    private fun text(id: Int): TextView = findViewById(id)

    private fun TextView.showIfPresent(value: String?) {
        text = value.orEmpty()
        visibility = if (value == null) View.GONE else View.VISIBLE
    }

    private fun render(state: TvState) {
        val previous = shown
        shown = state

        val tone = when (state.phase) {
            ServerPhase.RUNNING -> R.color.ok to R.color.ok_soft
            ServerPhase.STARTING -> R.color.warn to R.color.warn_soft
            ServerPhase.FAILED -> R.color.danger to R.color.danger_soft
            ServerPhase.STOPPED -> R.color.text_muted to R.color.surface_2
        }
        val color = ContextCompat.getColor(this, tone.first)
        findViewById<View>(R.id.serverPill).backgroundTintList = ContextCompat.getColorStateList(this, tone.second)
        findViewById<View>(R.id.serverDot).background.mutate().setTint(color)
        text(R.id.serverText).apply {
            text = state.serverText
            setTextColor(color)
        }
        showServerButton(state.phase)

        text(R.id.pinText).apply {
            text = state.pin
            contentDescription = state.pin.replace(" ", "").toList().joinToString(" ")
        }
        text(R.id.addressText).showIfPresent(state.address)
        text(R.id.addressHint).showIfPresent(state.addressHint)
        showQr(state.address)

        val now = state.now
        findViewById<View>(R.id.nowContent).visibility = if (now == null) View.GONE else View.VISIBLE
        findViewById<View>(R.id.idleContent).visibility = if (now == null) View.VISIBLE else View.GONE
        text(R.id.idleTitle).text = state.idleTitle
        text(R.id.idleText).text = state.idleText
        if (now != null) {
            text(R.id.nowTitle).text = now.title
            text(R.id.nowEpisode).showIfPresent(now.episodeTitle)
            text(R.id.nowDetail).text = now.detail
            text(R.id.posterTitle).text = now.title
            findViewById<ProgressBar>(R.id.nowProgress).progress = now.percent ?: 0
        }
        showPoster(now?.posterUrl)

        if (previous == null || previous.setup != state.setup || previous.comingUp != state.comingUp) {
            showLowerCard(state)
        }

        text(R.id.storageName).text = state.storageName
        text(R.id.storageUsage).apply {
            text = state.problem ?: state.usage
            setTextColor(
                ContextCompat.getColor(this@MainActivity, if (state.problem == null) R.color.text else R.color.warn),
            )
        }
        findViewById<ProgressBar>(R.id.storageMeter).apply {
            progress = state.usedPercent
            visibility = if (state.usage.isEmpty()) View.INVISIBLE else View.VISIBLE
        }

        // A disabled button drops the focus wherever Android likes, so move it first.
        if (!state.canCancel && btnCancel.isFocused) btnRefreshIp.requestFocus()
        btnCancel.isEnabled = state.canCancel
        wireFocus(state.canCancel)
    }

    private fun showServerButton(phase: ServerPhase) {
        val (label, icon) = when (phase) {
            ServerPhase.RUNNING -> R.string.tv_stop to R.drawable.ic_tv_stop
            ServerPhase.STARTING -> R.string.tv_starting to R.drawable.ic_tv_play
            else -> R.string.tv_start to R.drawable.ic_tv_play
        }
        btnServer.setText(label)
        btnServer.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
        btnServer.setBackgroundResource(
            if (phase == ServerPhase.STOPPED || phase == ServerPhase.FAILED) {
                R.drawable.tv_button_primary
            } else {
                R.drawable.tv_button
            },
        )
    }

    /** The D-pad order, spelled out so it does not depend on how the grid happens to measure. */
    private fun wireFocus(canCancel: Boolean) {
        fun View.order(left: View, right: View, up: View, down: View) {
            nextFocusLeftId = left.id
            nextFocusRightId = right.id
            nextFocusUpId = up.id
            nextFocusDownId = down.id
            nextFocusForwardId = View.NO_ID
        }
        val cancelOr = { other: View -> if (canCancel) btnCancel else other }
        btnServer.order(btnServer, btnHealth, btnServer, btnStorage)
        btnHealth.order(btnServer, btnHealth, btnHealth, btnConfig)
        btnStorage.order(btnStorage, btnConfig, btnServer, btnRefreshIp)
        btnConfig.order(btnStorage, btnConfig, btnHealth, cancelOr(btnDelete))
        btnRefreshIp.order(btnRefreshIp, cancelOr(btnRefreshIp), btnStorage, btnDelete)
        btnCancel.order(btnRefreshIp, btnCancel, btnConfig, btnDelete)
        btnDelete.order(btnDelete, btnDelete, btnRefreshIp, btnDelete)
    }

    private fun showQr(address: String?) {
        val view = findViewById<ImageView>(R.id.qrImage)
        view.visibility = if (address == null) View.GONE else View.VISIBLE
        if (address == qrFor) return
        qrFor = address
        view.setImageDrawable(null)
        if (address == null) return
        scope.launch {
            val bitmap = withContext(Dispatchers.Default) { qrBitmap(address) }
            if (qrFor != address) return@launch
            view.setImageDrawable(BitmapDrawable(resources, bitmap).apply { isFilterBitmap = false })
        }
    }

    private fun qrBitmap(address: String): Bitmap {
        val cells = QrCode.matrix(address)
        val pixels = IntArray(cells.width * cells.height) {
            if (cells.get(it % cells.width, it / cells.width)) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, cells.width, cells.height, Bitmap.Config.ARGB_8888)
    }

    /** The title stays behind the picture, so a missing one leaves a title card. */
    private fun showPoster(url: String?) {
        val view = findViewById<ImageView>(R.id.posterImage)
        val retry = posterFailedAt > 0 && System.currentTimeMillis() - posterFailedAt > POSTER_RETRY_MS
        if (url == posterFor && !retry) return
        posterFor = url
        posterFailedAt = 0
        view.setImageDrawable(null)
        if (url == null) return
        val width = dp(POSTER_WIDTH_DP)
        scope.launch {
            val bitmap = withContext(Dispatchers.IO) { posters.load(url, width, width * 3 / 2) }
            if (posterFor != url) return@launch
            if (bitmap == null) posterFailedAt = System.currentTimeMillis() else view.setImageBitmap(bitmap)
        }
    }

    /** Setup steps until storage and sources are there, what is coming up afterwards. */
    private fun showLowerCard(state: TvState) {
        val rows = findViewById<LinearLayout>(R.id.setupRows)
        rows.removeAllViews()
        val setup = state.setup.isNotEmpty()
        text(R.id.setupLabel).setText(if (setup) R.string.tv_setup_label else R.string.tv_coming_label)

        if (setup) {
            state.setup.forEachIndexed { index, step ->
                val number = cell(if (step.done) "✓" else "${index + 1}", R.color.text).apply {
                    gravity = android.view.Gravity.CENTER
                    setBackgroundResource(R.drawable.tv_step)
                }
                val words = cell(step.text, if (step.done) R.color.text_muted else R.color.text)
                rows.addView(
                    row(
                        number to LinearLayout.LayoutParams(dp(22), dp(22)),
                        words to LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(12) },
                    ),
                )
            }
        } else if (state.comingUp.isEmpty()) {
            rows.addView(row(cell(getString(R.string.tv_coming_empty), R.color.text_muted) to LinearLayout.LayoutParams(0, WRAP, 1f)))
        } else {
            state.comingUp.forEach { item ->
                val title = cell(item.title, R.color.text).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                rows.addView(
                    row(
                        title to LinearLayout.LayoutParams(0, WRAP, 1f),
                        cell(item.detail, R.color.text_muted) to
                            LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(12) },
                    ),
                )
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun cell(value: String, color: Int) = TextView(this).apply {
        text = value
        textSize = 16f
        setTextColor(ContextCompat.getColor(context, color))
    }

    private fun row(vararg cells: Pair<View, LinearLayout.LayoutParams>) = LinearLayout(this).apply {
        setPadding(0, dp(8), 0, 0)
        cells.forEach { (view, params) -> addView(view, params) }
    }

    private fun notice(message: String) {
        noticeJob?.cancel()
        text(R.id.noticeText).text = message.replace('\n', ' ')
        noticeJob = scope.launch {
            delay(NOTICE_MS)
            text(R.id.noticeText).text = ""
        }
    }

    private fun isServerUp(): Boolean = offseason.serverControl.status().phase.let {
        it == ServerPhase.RUNNING || it == ServerPhase.STARTING
    }

    private fun toggleServer() {
        when (offseason.serverControl.status().phase) {
            ServerPhase.STARTING -> notice("Still starting…")
            ServerPhase.RUNNING -> stopServer()
            else -> {
                refreshLanIp(showDialogIfMultiple = false)
                if (!StorageMode.isReady(this)) {
                    notice("Choose USB or internal storage first")
                    promptStorage(force = true)
                } else {
                    startServer()
                }
            }
        }
    }

    private fun startServer() {
        offseason.serverControl.start { note -> runOnUiThread { if (!isDestroyed) onServerStarted(note) } }
        showServerButton(ServerPhase.STARTING)
        refreshNow()
    }

    private fun onServerStarted(note: String?) {
        refreshNow()
        if (offseason.serverControl.status().phase != ServerPhase.RUNNING) {
            Toast.makeText(this, "Server did not start", Toast.LENGTH_LONG).show()
            return
        }
        notice(note ?: "Server running on port ${Prefs.serverPort(this)}")
        // Quiet LAN ping after bind (no dialog) — full report is Health check.
        scope.launch {
            delay(800)
            val lan = LanReachability.verify(this@MainActivity, port = Prefs.serverPort(this@MainActivity))
            if (!lan.ok) notice("Phones may not reach the TV: ${lan.message}")
        }
    }

    private fun stopServer() {
        Prefs.setStoppedByUser(this, true)
        CacheForegroundService.stop(this)
        ServerManager.stop()
        offseason.serverControl.stopped()
        notice("Server stopped")
        refreshNow()
    }

    private fun refreshLanIp(showDialogIfMultiple: Boolean) {
        scope.launch {
            val all = withContext(Dispatchers.IO) {
                Prefs.refreshDetectedLanIp(this@MainActivity)
                Prefs.allDetected(this@MainActivity)
            }
            if (showDialogIfMultiple && all.size > 1 && Prefs.manualLanHost(this@MainActivity) == null) {
                showIpPicker(all)
            }
            refreshNow()
        }
    }

    private fun runHealthCheck() {
        notice("Running health check…")
        scope.launch {
            val (report, message) = withContext(Dispatchers.IO) {
                val report = HealthCheck.run(applicationContext)
                report to HealthCheck.formatMessage(applicationContext, report) + "\n\n" + details()
            }
            notice(
                if (report.allOk) {
                    "Health: all checks passed"
                } else {
                    "Health: ${report.items.count { !it.ok }} issue(s)"
                },
            )
            if (isFinishing) return@launch
            AlertDialog.Builder(this@MainActivity)
                .setTitle(if (report.allOk) "Health check — OK" else "Health check — issues found")
                .showReport(this@MainActivity, message)
        }
    }

    /** What the screen has no room for, under the health report. */
    private fun details(): String = buildString {
        val source = when {
            Prefs.manualLanHost(this@MainActivity) != null -> "chosen by you"
            Prefs.detectedLanHost(this@MainActivity) != null ->
                "auto-detected" + Prefs.detectedInterface(this@MainActivity)?.let { " ($it)" }.orEmpty()
            else -> "not detected — check Wi-Fi/Ethernet"
        }
        appendLine("LAN address: ${Prefs.lanHost(this@MainActivity)}:${Prefs.serverPort(this@MainActivity)}, $source")
        appendLine("Add-on: ${Prefs.stremioInstallUrl(this@MainActivity)}")
        appendLine("Health page: ${Prefs.healthUrl(this@MainActivity)}")
        appendLine(AddonConfig.summaryLine(this@MainActivity))
        val cache = Prefs.cacheDirPath(this@MainActivity)
        if (cache == null) {
            appendLine("Storage: not selected")
        } else {
            if (StorageMode.isInternal(this@MainActivity)) {
                appendLine("Storage: internal (fallback). ${StorageMode.LIMITATIONS}")
            } else {
                appendLine("Storage: USB ${Prefs.usbLabel(this@MainActivity) ?: "?"}")
                Prefs.usbRootPath(this@MainActivity)?.let { appendLine("USB root: $it") }
            }
            appendLine("Movies save to: $cache")
            appendLine("Config file: ${AddonConfig.CONFIG_FILE_NAME} next to movies")
            appendLine("Space: ${DiskQuota.summary(this@MainActivity)}")
            if (!File(cache).isDirectory) appendLine("This folder no longer exists — use Choose storage")
        }
        TorrentEngine.nativeError()?.let { appendLine("Torrent engine: $it") }
        if (ServerManager.isRunning()) append(RequestLog.summary())
    }

    private fun promptEditConfig() {
        val current = AddonConfig.load(this)
        val form = TvForm(this)
        form.note(
            "It is easier from a phone on the same Wi-Fi: open ${Prefs.settingsUrl(this)}. " +
                "Here, paste one manifest URL per line.",
        )
        val torrentio = form.field("Torrentio manifests", current.torrentioManifestUrls.joinToString("\n"), lines = 2)
        val comet = form.field("Comet ElfHosted manifests", current.cometManifestUrls.joinToString("\n"), lines = 2)
        val localComet = form.field("Comet Local manifests", current.localCometManifestUrls.joinToString("\n"), lines = 2)
        val debrid = form.field("Debrid services (comma-separated)", current.debridServices.joinToString(", "), lines = 2)
        val quality = form.field("streamQuality: 1080p or 4k_sound", current.streamQuality)
        val resultMode = form.field("resultMode: fastest (default), fast, or complete", current.resultMode)
        val cacheGb = form.field("Cache limit in GB", current.cacheMaxGb.toString(), InputType.TYPE_CLASS_NUMBER)

        fun lines(value: String): List<String> =
            value.split('\n', '\r').map { it.trim() }.filter { it.isNotBlank() }

        AlertDialog.Builder(this)
            .setTitle("Edit config")
            .setView(form.view)
            .setPositiveButton("Save") { _, _ ->
                // A copy, so what this form does not show stays as it is.
                val snapshot = current.copy(
                    torrentioManifestUrls = lines(torrentio()),
                    cometManifestUrls = lines(comet()),
                    localCometManifestUrls = lines(localComet()),
                    debridServices = debrid().split(',').map { it.trim() }.filter { it.isNotBlank() },
                    streamQuality = quality().trim(),
                    cacheMaxGb = cacheGb().toIntOrNull() ?: Prefs.DEFAULT_CACHE_MAX_GB,
                    resultMode = resultMode().trim(),
                )
                inBackground({ AddonConfig.save(applicationContext, snapshot, writeUsb = true) }) { notice(it) }
            }
            .setNegativeButton("Cancel", null)
            .showForm(form)
    }

    private fun <T> inBackground(work: () -> T, done: (T) -> Unit) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { work() }
            if (!isFinishing) done(result)
            refreshNow()
        }
    }

    private fun promptCancelDownload() {
        val download = shown?.now
        if (download == null || !DownloadEngine.isBusy()) {
            notice("Nothing is downloading right now")
            refreshNow()
            return
        }

        fun cancel(deletePartial: Boolean) =
            inBackground({ DownloadEngine.cancelActive(deletePartial = deletePartial) }) { notice(it) }

        AlertDialog.Builder(this)
            .setTitle("Cancel this download?")
            .setMessage(
                "${download.title}\n${download.detail}\n\n" +
                    "If it belongs to a queued season, that season is paused.",
            )
            .setPositiveButton("Cancel and delete") { _, _ -> cancel(deletePartial = true) }
            .setNeutralButton("Stop but keep file") { _, _ -> cancel(deletePartial = false) }
            .setNegativeButton("Keep downloading", null)
            .showOnTv(danger = DialogInterface.BUTTON_POSITIVE)
    }

    private fun promptDeleteCache() {
        inBackground({ DiskQuota.usage(applicationContext) }) { usage ->
            if (usage.files == 0) {
                notice("Cache is already empty")
                return@inBackground
            }
            val files = if (usage.files == 1) "1 file" else "${usage.files} files"
            AlertDialog.Builder(this)
                .setTitle("Delete cache?")
                .setMessage(
                    "Removes every file in the current storage ($files, ${TvState.bytes(usage.bytes)}), " +
                        "season episodes included. Followed series and settings stay. This cannot be undone.",
                )
                .setPositiveButton("Delete cache") { _, _ ->
                    inBackground({ backend.deleteCache() }) { notice(it.message) }
                }
                .setNegativeButton("Keep them", null)
                .showOnTv(danger = DialogInterface.BUTTON_POSITIVE)
        }
    }

    private fun showIpPicker(addresses: List<LanAddress>) {
        if (isFinishing) return
        val labels = addresses.map {
            "${it.address} — ${it.type}${if (it.interfaceName.isNotBlank()) " (${it.interfaceName})" else ""}"
        }
        AlertDialog.Builder(this)
            .setTitle("Choose LAN IP for phone/PC")
            .setNegativeButton("Use auto") { _, _ ->
                Prefs.setManualLanHost(this, null)
                refreshNow()
            }
            .showChoices(this, "Pick the address of this TV on your network.", labels) { which ->
                Prefs.setManualLanHost(this, addresses[which].address)
                notice("Using LAN IP ${addresses[which].address}")
                refreshNow()
            }
    }

    private class Drive(val volume: UsbVolume, val cacheDir: File, val fsType: String?)

    private fun promptStorage(force: Boolean) {
        if (choosingStorage) return
        choosingStorage = true
        inBackground({
            UsbDriveDetector.scan(applicationContext).map {
                Drive(
                    it,
                    UsbDriveDetector.resolveWritableCacheDir(applicationContext, it.path),
                    UsbDriveDetector.mountInfo(it.path)?.fsType,
                )
            }
        }) { drives ->
            choosingStorage = false
            when {
                drives.isEmpty() -> {
                    notice("No USB drive detected")
                    if (force || Prefs.cacheDirPath(this) == null) offerInternal()
                }
                drives.size == 1 -> confirmSingleDrive(drives.first())
                else -> showDrivePicker(drives)
            }
        }
    }

    private fun offerInternal() {
        AlertDialog.Builder(this)
            .setTitle("Choose storage")
            .setMessage(
                "No USB found.\n\nUSB is recommended. Internal storage is a fallback.\n\n" +
                    StorageMode.LIMITATIONS,
            )
            .setPositiveButton("Use internal storage") { _, _ -> tryEnableInternal() }
            .setNegativeButton("Cancel", null)
            .showOnTv()
    }

    private fun tryEnableInternal() {
        inBackground({ StorageMode.enableInternal(applicationContext) }) { result ->
            notice(result.message)
            AlertDialog.Builder(this)
                .setTitle(if (result.ok) "Internal storage" else "Cannot use internal storage")
                .setMessage(result.message)
                .setPositiveButton("OK", null)
                .showOnTv(focus = DialogInterface.BUTTON_POSITIVE)
        }
    }

    /** What picking a USB drive costs when internal storage is in use. */
    private fun lossNote(): String =
        if (StorageMode.isInternal(this)) "\n\nFiles saved on internal storage will be deleted." else ""

    private fun confirmSingleDrive(drive: Drive) {
        AlertDialog.Builder(this)
            .setTitle("Use this USB drive?")
            .setMessage(
                "${drive.volume.label}\n${drive.volume.path}\nFilesystem: ${drive.fsType ?: "unknown"}\n\n" +
                    "Movies → ${drive.cacheDir.absolutePath}\n" +
                    "Config → ${AddonConfig.CONFIG_FILE_NAME} on the USB " +
                    "(USB root if your PC can write it; otherwise next to the movies folder)\n\n" +
                    "Or use internal storage (fallback — lower quality, TV may struggle)." + lossNote(),
            )
            .setPositiveButton("Yes — USB") { _, _ -> applyUsbChoice(drive) }
            .setNeutralButton("Use internal") { _, _ -> tryEnableInternal() }
            .setNegativeButton("Not now", null)
            .showOnTv()
    }

    private fun showDrivePicker(drives: List<Drive>) {
        AlertDialog.Builder(this)
            .setTitle("Choose USB drive")
            .setNeutralButton("Use internal") { _, _ -> tryEnableInternal() }
            .setNegativeButton("Cancel", null)
            .showChoices(
                this,
                lossNote().trim().ifEmpty { null },
                drives.map { "${it.volume.label} (${it.fsType ?: "?"})\n${it.volume.path}" },
            ) { which -> applyUsbChoice(drives[which]) }
    }

    private fun applyUsbChoice(drive: Drive) {
        inBackground({ UsbDriveDetector.checkCacheDir(drive.cacheDir) }) { check ->
            if (!check.writable) {
                val explanation = if (check.readOnlyMount) {
                    "The drive is mounted read-only. Eject safely from a computer, then replug."
                } else {
                    "Android refused the write.\n\n${check.rawError}"
                }
                AlertDialog.Builder(this)
                    .setTitle("Cannot write to USB")
                    .setMessage(
                        "${drive.cacheDir.absolutePath}\n\nFormat: ${check.fsType ?: "unknown"}\n\n$explanation",
                    )
                    .setPositiveButton("OK", null)
                    .showOnTv(focus = DialogInterface.BUTTON_POSITIVE)
            } else if (check.fileSizeTooSmall) {
                val fsLabel = check.fsType?.uppercase() ?: "FAT32"
                AlertDialog.Builder(this)
                    .setTitle("Large files will not fit on this drive")
                    .setMessage(
                        "This drive is $fsLabel: no file can be larger than " +
                            "${check.maxFileGb?.toInt() ?: 4} GB. Larger episodes and movies will fail.\n\n" +
                            "To remove the limit, back up the drive first, because both options erase it:\n\n" +
                            "1. In the TV settings, under storage, set the drive up as device storage. " +
                            "Android formats it and it then works only with this TV.\n" +
                            "2. Or format it as exFAT on a computer. Some TVs do not accept exFAT.",
                    )
                    .setPositiveButton("OK", null)
                    .setNeutralButton("Use anyway") { _, _ -> saveUsbChoice(drive) }
                    .showOnTv(focus = DialogInterface.BUTTON_POSITIVE)
            } else {
                saveUsbChoice(drive)
            }
        }
    }

    private fun saveUsbChoice(drive: Drive) {
        inBackground({ StorageMode.selectUsb(applicationContext, drive.volume.path) }) { result ->
            notice(result.message)
            if (!result.ok) {
                AlertDialog.Builder(this)
                    .setTitle("USB setup failed")
                    .setMessage(result.message)
                    .setPositiveButton("OK", null)
                    .showOnTv(focus = DialogInterface.BUTTON_POSITIVE)
            }
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val REFRESH_MS = 3_000L
        private const val NOTICE_MS = 10_000L
        private const val POSTER_WIDTH_DP = 64
        private const val POSTER_RETRY_MS = 60_000L
        private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
