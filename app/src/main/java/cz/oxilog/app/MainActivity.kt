package cz.oxilog.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()

    private lateinit var statusPill: TextView
    private lateinit var batteryView: TextView
    private var shownBattery = -2
    private lateinit var spo2Value: TextView
    private lateinit var pulseValue: TextView
    private lateinit var heart: View
    private lateinit var metricNote: TextView
    private lateinit var pleth: PlethBar
    private lateinit var trend: TrendChart
    private lateinit var tabs: List<TextView>
    private lateinit var details: Map<String, TextView>
    private lateinit var autoSwitch: Switch
    private lateinit var primary: TextView
    private lateinit var warnings: LinearLayout
    private lateinit var sessions: LinearLayout

    private val windows = listOf("1 min" to 60_000L, "5 min" to 5 * 60_000L, "30 min" to 30 * 60_000L, "2 h" to 2 * 3600_000L, "All" to 0L)
    private var windowIdx = 1
    private var shownVersion = -1
    private var lastTrendMs = 0L
    private var wasRecording: Boolean? = null
    private var pendingStart = false

    private val tick = object : Runnable {
        override fun run() { render(); ui.postDelayed(this, 250) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(16), dpi(8), dpi(16), dpi(24))
        }

        // header
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(text(26f, Ui.TEXT, Ui.medium, "OxiLog"), lp(0, -2, 1f))
        // oximeter battery, left of the status pill (the device reports 4 levels, shown as ~%)
        batteryView = text(14f, Ui.TEXT2, Ui.medium).apply { compoundDrawablePadding = dpi(7) }
        header.addView(batteryView, lp(-2, -2, end = dpi(12)))
        statusPill = pill(Ui.TEXT2, Ui.CARD)
        header.addView(statusPill, lp(-2, -2))
        col.addView(header, lp(top = dpi(8), bottom = dpi(16)))

        // big numbers
        val metrics = card(18)
        val row = LinearLayout(this)
        val (spo2Box, spo2V) = metric("SpO₂", Ui.SPO2, "%")
        val (pulseBox, pulseV) = metric("Pulse", Ui.PULSE, "bpm")
        spo2Value = spo2V; pulseValue = pulseV
        heart = View(this).apply { background = dot(Ui.PULSE, 10); alpha = 0.25f }
        (pulseBox.getChildAt(0) as LinearLayout).addView(heart, lp(dpi(10), dpi(10), start = dpi(8)))
        row.addView(spo2Box, lp(0, -2, 1f))
        row.addView(View(this).apply { setBackgroundColor(Ui.LINE) }, lp(dpi(1), -1, top = dpi(4), bottom = dpi(4)))
        row.addView(pulseBox, lp(0, -2, 1f, start = dpi(18)))
        pleth = PlethBar(this)
        row.addView(pleth, lp(dpi(14), -1, top = dpi(2), bottom = dpi(8)))
        metrics.addView(row)
        metricNote = text(13f, Ui.TEXT2).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END }
        metrics.addView(metricNote, lp(top = dpi(12)))
        col.addView(metrics, lp(bottom = dpi(12)))

        // trend
        val trendCard = card(16)
        val trendHead = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        trendHead.addView(label("Trend"), lp(0, -2, 1f))
        val seg = LinearLayout(this).apply { background = rounded(Ui.BG, dp(100)); setPadding(dpi(3), dpi(3), dpi(3), dpi(3)) }
        tabs = windows.mapIndexed { i, (name, _) ->
            text(12.5f, Ui.TEXT2, Ui.medium, name, Gravity.CENTER).apply {
                setPadding(dpi(10), dpi(6), dpi(10), dpi(6))
                setOnClickListener { windowIdx = i; shownVersion = -1; styleTabs(); renderTrend(true) }
            }.also { seg.addView(it) }
        }
        trendHead.addView(seg)
        trendCard.addView(trendHead)
        trend = TrendChart(this)
        trendCard.addView(trend, lp(-1, dpi(300), top = dpi(14)))
        col.addView(trendCard, lp(bottom = dpi(12)))
        styleTabs()

        // right below the trend, so that at the top of the page it is on screen (see fitFirstScreen)
        primary = button("Start recording", Color.BLACK, Ui.SPO2) { onPrimary() }
        col.addView(primary, lp(bottom = dpi(16)))

        // live details
        val detCard = card(16)
        detCard.addView(label("Live data"))
        val grid = GridLayout(this).apply { columnCount = 2 }
        val keys = listOf("Perfusion index", "Finger", "Oximeter battery", "Bluetooth signal", "Data rate", "Connected for",
            "Readings saved", "Pulse wave samples", "Reconnects", "Recording since")
        details = keys.associateWith { k ->
            val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dpi(12), dpi(8), 0) }
            cell.addView(text(12f, Ui.TEXT3, s = k))
            val v = text(16f, Ui.TEXT, Ui.medium, "–")
            cell.addView(v, lp(top = dpi(3)))
            grid.addView(cell, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply { width = 0 })
            v
        }
        detCard.addView(grid)
        col.addView(detCard, lp(bottom = dpi(12)))

        // auto-record
        val autoCard = card(16).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val autoText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        autoText.addView(text(16f, Ui.TEXT, Ui.medium, "Auto-record"))
        autoText.addView(text(13f, Ui.TEXT2, s = "Start recording as soon as the oximeter connects, even with the app closed"), lp(top = dpi(3)))
        autoCard.addView(autoText, lp(0, -2, 1f))
        autoSwitch = Switch(this).apply {
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(Ui.SPO2, Ui.TEXT2))
            trackTintList = ColorStateList(states, intArrayOf(Ui.withAlpha(Ui.SPO2, 110), Ui.LINE))
            setOnCheckedChangeListener { _, on -> if (on != RecordingService.autoRecord(this@MainActivity)) RecordingService.setAutoRecord(this@MainActivity, on) }
        }
        autoCard.addView(autoSwitch, lp(-2, -2, start = dpi(12)))
        col.addView(autoCard, lp(bottom = dpi(12)))

        warnings = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(warnings)

        val recHead = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        recHead.addView(label("Recordings"), lp(0, -2, 1f))
        recHead.addView(text(12f, Ui.TEXT3, s = "long-press to delete"))
        col.addView(recHead, lp(top = dpi(14), bottom = dpi(10), start = dpi(4), end = dpi(4)))
        sessions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(sessions)

        val scroll = ScrollView(this).apply { setBackgroundColor(Ui.BG); addView(col); isVerticalScrollBarEnabled = false }
        // targetSdk 36 draws edge to edge: keep content clear of the status and navigation bars
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        setContentView(scroll)
        scroll.viewTreeObserver.addOnGlobalLayoutListener { fitFirstScreen(scroll, col) }
    }

    /** Grow or shrink the trend chart so header, numbers, trend and the start/stop button exactly fill the first screen. */
    private fun fitFirstScreen(scroll: ScrollView, col: LinearLayout) {
        val visible = scroll.height - scroll.paddingTop - scroll.paddingBottom
        if (visible <= 0 || primary.height == 0) return
        val buttonEnd = primary.bottom + (primary.layoutParams as LinearLayout.LayoutParams).bottomMargin
        val delta = visible - buttonEnd
        if (kotlin.math.abs(delta) <= 2) return
        val h = (trend.height + delta).coerceIn(dpi(180), dpi(560))
        if (h != trend.layoutParams.height) { trend.layoutParams.height = h; trend.requestLayout() }
    }

    private fun metric(name: String, color: Int, unit: String): Pair<LinearLayout, TextView> {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(label(name, color))
        box.addView(head)
        val valueRow = LinearLayout(this).apply { gravity = Gravity.BOTTOM }
        val v = text(64f, Ui.TEXT, Ui.light, "—")
        valueRow.addView(v)
        valueRow.addView(text(17f, Ui.TEXT2, Ui.regular, unit), lp(-2, -2, start = dpi(6), bottom = dpi(12)))
        box.addView(valueRow, lp(top = dpi(4)))
        return box to v
    }

    private fun styleTabs() {
        tabs.forEachIndexed { i, t ->
            t.background = if (i == windowIdx) rounded(Ui.CARD_HI, dp(100)) else null
            t.setTextColor(if (i == windowIdx) Ui.TEXT else Ui.TEXT3)
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasBtPermission()) RecordingService.send(this, RecordingService.ACTION_WATCH)
        else { pendingStart = false; requestPermissions(requiredPermissions().toTypedArray(), 1) }
        autoSwitch.isChecked = RecordingService.autoRecord(this)
        refreshWarnings()
        refreshSessions()
        pleth.running = true
        shownVersion = -1
        ui.post(tick)
    }

    override fun onPause() {
        ui.removeCallbacks(tick)
        pleth.running = false
        if (hasBtPermission()) RecordingService.send(this, RecordingService.ACTION_UNWATCH)
        super.onPause()
    }

    override fun onDestroy() { bg.shutdown(); super.onDestroy() }

    // --- actions ------------------------------------------------------------------------

    private fun onPrimary() {
        if (RecordingService.recording) { RecordingService.send(this, RecordingService.ACTION_STOP); return }
        if (!hasBtPermission()) { pendingStart = true; requestPermissions(requiredPermissions().toTypedArray(), 1); return }
        RecordingService.send(this, RecordingService.ACTION_START)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasBtPermission()) {
            RecordingService.send(this, RecordingService.ACTION_WATCH)
            if (pendingStart) RecordingService.send(this, RecordingService.ACTION_START)
        } else Toast.makeText(this, "OxiLog needs the Bluetooth permission to talk to the oximeter", Toast.LENGTH_LONG).show()
        pendingStart = false
        refreshWarnings()
    }

    private fun requiredPermissions() = buildList {
        add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun hasBtPermission() = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        .all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @SuppressLint("BatteryLife")
    private fun refreshWarnings() {
        warnings.removeAllViews()
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
            warning("Battery optimisation is on", "Android may pause OxiLog during long recordings. Tap to allow it to run.") {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
        if (!Environment.isExternalStorageManager())
            warning("Saving inside the app folder", "Tap to allow all-files access, so recordings go to /storage/emulated/0/OxiLog.") {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            }
    }

    private fun warning(title: String, body: String, action: () -> Unit) {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Ui.withAlpha(Ui.WARN, 28), dp(18), Ui.withAlpha(Ui.WARN, 90), dpi(1))
            setPadding(dpi(16), dpi(12), dpi(16), dpi(12))
            setOnClickListener { action() }
        }
        c.addView(text(15f, Ui.WARN, Ui.medium, title))
        c.addView(text(13f, Ui.TEXT2, s = body), lp(top = dpi(3)))
        c.clickRipple()
        warnings.addView(c, lp(bottom = dpi(10)))
    }

    // --- recordings list ------------------------------------------------------------------

    private fun refreshSessions() {
        val dirs = Storage.sessions(this).take(60)
        sessions.removeAllViews()
        if (dirs.isEmpty()) {
            sessions.addView(text(14f, Ui.TEXT3, s = "No recordings yet. Put the oximeter on and it starts by itself.").apply {
                setPadding(dpi(4), 0, 0, 0)
            })
            return
        }
        val active = RecordingService.sessionDir?.absolutePath ?: RecordingService.activeDir(this)
        for (dir in dirs) {
            val isActive = dir.absolutePath == active
            val c = card(16).apply {
                setOnClickListener { open(dir) }
                setOnLongClickListener { confirmDelete(dir) { refreshSessions() }; true }
            }
            val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val title = text(16f, Ui.TEXT, Ui.medium, sessionTitle(dir.name))
            top.addView(title, lp(0, -2, 1f))
            val chip = pill(if (isActive) Ui.REC else Ui.TEXT2, if (isActive) Ui.withAlpha(Ui.REC, 40) else Ui.CARD_HI).apply {
                textSize = 12f; setPadding(dpi(10), dpi(4), dpi(10), dpi(4))
                text = if (isActive) "Recording" else "…"
                if (isActive) setCompoundDrawablesRelativeWithIntrinsicBounds(dot(Ui.REC, 7), null, null, null)
            }
            top.addView(chip)
            c.addView(top)
            val sub = text(13.5f, Ui.TEXT2, s = " ")
            c.addView(sub, lp(top = dpi(6)))
            c.clickRipple()
            sessions.addView(c, lp(bottom = dpi(10)))
            if (!isActive) bg.execute {
                val s = try { SessionSummary.get(dir) } catch (_: Exception) { null }
                runOnUiThread { fillRow(title, chip, sub, dir, s) }
            } else { title.text = "${sessionTitle(dir.name)} – now"; sub.text = "Live — tap to view" }
        }
    }

    /** Title: date, start (when the recording began) and stop (last data); below it only the readings. */
    private fun fillRow(title: TextView, chip: TextView, sub: TextView, dir: File, s: Stats?) {
        if (s == null || s.durationMs <= 0) { chip.text = "empty"; sub.text = "No data"; return }
        chip.text = dur(s.durationMs)
        val end = Instant.ofEpochMilli(s.end).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("H:mm"))
        title.text = "${sessionTitle(dir.name)} – $end"
        sub.text = if (s.hasReadings) "SpO₂ %.0f %% avg, %d %% low   ·   %.0f bpm".format(s.spo2Mean, s.spo2Min, s.pulseMean)
        else "No valid readings"
    }

    private fun sessionTitle(name: String): String = try {
        val t = java.time.LocalDateTime.parse(name, DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        t.format(DateTimeFormatter.ofPattern("EEE d MMM  ·  H:mm", Locale.getDefault()))
    } catch (_: Exception) { name }

    private fun open(dir: File) = startActivity(Intent(this, SessionActivity::class.java).putExtra(SessionActivity.EXTRA_DIR, dir.absolutePath))

    // --- live rendering -------------------------------------------------------------------

    private fun render() {
        val now = SystemClock.elapsedRealtime()
        val rec = RecordingService.recording
        if (rec != wasRecording) { wasRecording = rec; refreshSessions() }
        val live = now - Status.lastValidMs < 4000
        val connected = Status.link == Link.CONNECTED

        // status pill
        val (pText, pColor) = when {
            Status.writeError != null -> "Saving failed" to Ui.BAD
            rec -> "Recording  " + clock(System.currentTimeMillis() - RecordingService.sessionStartEpoch) to Ui.REC
            connected -> "Connected" to Ui.GOOD
            Status.link == Link.CONNECTING -> "Connecting…" to Ui.WARN
            Status.link == Link.BLUETOOTH_OFF -> "Bluetooth off" to Ui.BAD
            Status.link == Link.SEARCHING -> "Searching…" to Ui.WARN
            else -> "Idle" to Ui.TEXT3
        }
        statusPill.text = pText
        statusPill.setTextColor(if (rec) Ui.TEXT else pColor)
        statusPill.background = rounded(Ui.withAlpha(pColor, if (rec) 70 else 34), dp(100))
        val blink = !rec || (now / 600) % 2 == 0L
        statusPill.setCompoundDrawablesRelativeWithIntrinsicBounds(dot(if (blink) pColor else Ui.withAlpha(pColor, 60)), null, null, null)

        val bat = if (connected) Status.battery else -1
        if (bat != shownBattery) {
            shownBattery = bat
            if (bat >= 0) {
                batteryView.text = batteryPercent(bat)
                batteryView.setTextColor(if (bat <= 1) Ui.WARN else Ui.TEXT2)
                batteryView.setCompoundDrawablesRelativeWithIntrinsicBounds(BatteryIcon(this, bat), null, null, null)
                batteryView.visibility = View.VISIBLE
            } else batteryView.visibility = View.GONE
        }

        // numbers
        spo2Value.text = if (live) "${Status.spo2}" else "—"
        pulseValue.text = if (live) "${Status.pulse}" else "—"
        spo2Value.setTextColor(if (!live) Ui.TEXT3 else if (Status.spo2 < 90) Ui.BAD else if (Status.spo2 < 94) Ui.WARN else Ui.TEXT)
        pulseValue.setTextColor(if (live) Ui.TEXT else Ui.TEXT3)
        val sinceBeat = now - Status.lastBeatMs
        heart.alpha = if (live && sinceBeat < 600) 1f - sinceBeat / 600f * 0.75f else 0.25f
        heart.scaleX = if (live && sinceBeat < 150) 1.35f else 1f; heart.scaleY = heart.scaleX
        metricNote.text = when {
            !connected && Status.error != null && Status.link != Link.CONNECTING -> Status.error
            !connected && rec -> "Not connected — still recording, reconnects by itself"
            !connected -> "Switch the oximeter on and put a finger in"
            Status.probeOff -> "No finger in the oximeter"
            Status.searching -> "Searching for a pulse…"
            !live -> "Waiting for readings…"
            else -> "Perfusion index %.1f %%".format(Status.pi / 10.0)
        }
        metricNote.setTextColor(if (connected && live) Ui.TEXT2 else Ui.WARN)

        // details
        fun set(k: String, v: String, color: Int = Ui.TEXT) { details[k]?.apply { text = v; setTextColor(color) } }
        set("Perfusion index", if (live) "%.1f %%".format(Status.pi / 10.0) else "–", Ui.PI)
        set("Finger", when { !connected -> "–"; Status.probeOff -> "out"; Status.searching -> "searching"; live -> "in, reading"; else -> "–" },
            if (connected && live) Ui.GOOD else Ui.TEXT)
        val batOk = connected && Status.battery >= 0
        set("Oximeter battery", if (batOk) batteryWord(Status.battery) else "–", if (batOk && Status.battery <= 1) Ui.WARN else Ui.TEXT)
        details["Oximeter battery"]?.apply {
            if (batOk) {
                val icon = BatteryIcon(this@MainActivity, Status.battery)
                setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null); compoundDrawablePadding = dpi(8)
            } else setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, null, null)
        }
        set("Bluetooth signal", if (connected && Status.rssi != 0) "${Status.rssi} dBm" else "–")
        set("Data rate", if (connected) "%.0f frames/s".format(Status.frameRate) else "–")
        set("Connected for", if (connected && Status.connectedSinceMs > 0) clock(now - Status.connectedSinceMs) else "–")
        set("Readings saved", if (rec) "%,d".format(Status.validRows) else "–")
        set("Pulse wave samples", if (rec) "%,d".format(Status.waveSamples) else "–")
        set("Reconnects", if (rec) "${Status.reconnects}" else "–")
        set("Recording since", if (rec) Instant.ofEpochMilli(RecordingService.sessionStartEpoch).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("H:mm")) else "–")

        // button
        primary.text = if (rec) "Stop recording" else "Start recording"
        primary.background = rounded(if (rec) Ui.withAlpha(Ui.REC, 50) else Ui.SPO2, dp(18), if (rec) Ui.REC else 0, if (rec) dpi(1) else 0)
        primary.setTextColor(if (rec) Ui.TEXT else Color.BLACK)

        renderTrend(false)
    }

    private fun renderTrend(force: Boolean) {
        val now = System.currentTimeMillis()
        val v = History.version
        if (!force && v == shownVersion && now - lastTrendMs < 1000) return
        shownVersion = v; lastTrendMs = now
        val w = windows[windowIdx].second
        trend.windowMs = w
        trend.data = History.snapshot(if (w > 0) now - w - 10_000 else 0)
    }

    private fun batteryPercent(l: Int) = when (l) { 3 -> "100 %"; 2 -> "67 %"; 1 -> "33 %"; else -> "~0 %" }
    private fun batteryWord(l: Int) = when (l) { 3 -> "Full"; 2 -> "Good"; 1 -> "Low"; else -> "Empty" }

    private fun clock(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
}
