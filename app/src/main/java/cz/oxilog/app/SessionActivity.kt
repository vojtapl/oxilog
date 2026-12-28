package cz.oxilog.app

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowInsets
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One recording: headline stats and a zoomable SpO2 / pulse chart. */
class SessionActivity : Activity() {
    companion object { const val EXTRA_DIR = "dir" }

    private lateinit var dir: File
    private lateinit var chart: TrendChart
    private lateinit var grid: GridLayout
    private lateinit var subtitle: TextView
    private lateinit var titleView: TextView
    private val ui = Handler(Looper.getMainLooper())
    private val isLive get() = RecordingService.sessionDir?.absolutePath == dir.absolutePath

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dir = File(intent.getStringExtra(EXTRA_DIR) ?: run { finish(); return })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(16), dpi(8), dpi(16), dpi(24)) }

        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val back = text(28f, Ui.TEXT, Ui.light, "‹", Gravity.CENTER).apply {
            background = rounded(Ui.CARD, dp(100)); setOnClickListener { finish() }
        }
        back.clickRipple()
        head.addView(back, lp(dpi(44), dpi(44), end = dpi(14)))
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleView = text(20f, Ui.TEXT, Ui.medium, niceName(dir.name))
        titles.addView(titleView)
        subtitle = text(13f, Ui.TEXT3, s = "Loading…")
        titles.addView(subtitle, lp(top = dpi(3)))
        head.addView(titles, lp(0, -2, 1f))
        val del = text(14f, Ui.BAD, Ui.medium, "Delete", Gravity.CENTER).apply {
            background = rounded(Ui.withAlpha(Ui.BAD, 30), dp(100))
            setPadding(dpi(16), dpi(10), dpi(16), dpi(10))
            setOnClickListener { confirmDelete(dir) { finish() } }
        }
        del.clickRipple()
        head.addView(del, lp(-2, -2, start = dpi(10)))
        col.addView(head, lp(top = dpi(8), bottom = dpi(16)))

        grid = GridLayout(this).apply { columnCount = 2 }
        col.addView(grid, lp(bottom = dpi(4)))

        val chartCard = card(16)
        val ch = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        ch.addView(label("Whole recording"), lp(0, -2, 1f))
        ch.addView(text(12f, Ui.TEXT3, s = "pinch to zoom · drag to read").apply { setOnClickListener { chart.resetZoom() } })
        chartCard.addView(ch)
        chart = TrendChart(this).apply { live = false; zoomable = true; windowMs = 0 }
        chartCard.addView(chart, lp(-1, dpi(420), top = dpi(14)))
        col.addView(chartCard, lp(top = dpi(8), bottom = dpi(12)))

        col.addView(text(12f, Ui.TEXT3, s = dir.absolutePath), lp(start = dpi(4)))
        col.addView(text(12f, Ui.TEXT3, s = "Drops ≥ 3 pts is an approximate ODI: a 3-point SpO₂ drop held for at least 10 s."),
            lp(top = dpi(6), start = dpi(4)))

        val scroll = ScrollView(this).apply { setBackgroundColor(Ui.BG); addView(col) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars()); v.setPadding(b.left, b.top, b.right, b.bottom); insets
        }
        setContentView(scroll)
        load()
    }

    private fun load() {
        Thread {
            val d = try { if (isLive) History.snapshot() else SessionData.load(dir) } catch (_: Exception) { null }
            val s = d?.stats()
            runOnUiThread { show(d, s) }
        }.start()
    }

    private val refresh = Runnable { load() }

    private fun show(d: SessionData?, s: Stats?) {
        if (isFinishing || isDestroyed) return
        chart.data = d
        grid.removeAllViews()
        if (s == null || d == null || d.size == 0) { subtitle.text = "No data in this recording"; return }
        val hm = DateTimeFormatter.ofPattern("H:mm")
        val z = java.time.ZoneId.systemDefault()
        val end = if (isLive) "now" else java.time.Instant.ofEpochMilli(s.end).atZone(z).format(hm)
        titleView.text = "${niceName(dir.name)} – $end"
        subtitle.text = dur(s.durationMs) + if (isLive) "   ·   recording" else ""
        if (!s.hasReadings) { tile("Readings", "none", "finger out / no signal", Ui.TEXT); return }
        val pct = if (s.durationMs > 0) 100.0 * s.validMs / s.durationMs else 0.0
        tile("SpO₂ average", "%.1f".format(s.spo2Mean), "%", Ui.SPO2)
        tile("SpO₂ lowest", "${s.spo2Min}", "%", if (s.spo2Min < 90) Ui.BAD else if (s.spo2Min < 94) Ui.WARN else Ui.SPO2)
        tile("Below 94 %", dur(s.t94), "", if (s.t94 > 300_000) Ui.WARN else Ui.TEXT)
        tile("Below 90 %", dur(s.t90), "", if (s.t90 > 60_000) Ui.BAD else Ui.TEXT)
        tile("Drops ≥ 3 pts", "${s.odi}", if (s.odiPerHour.isNaN()) "" else "%.1f / h".format(s.odiPerHour), Ui.TEXT)
        tile("Pulse", "%.0f".format(s.pulseMean), "bpm  (${s.pulseMin}–${s.pulseMax})", Ui.PULSE)
        tile("Perfusion index", "%.1f".format(s.piMean), "% avg", Ui.PI)
        tile("Valid readings", dur(s.validMs), "%.0f %% of time".format(pct), Ui.TEXT)
        tile("Gaps > 30 s", "${s.gaps}", if (s.gaps > 0) dur(s.gapMs) + " total" else "", Ui.TEXT)
        tile("Length", dur(s.durationMs), "", Ui.TEXT)
        if (isLive) { ui.removeCallbacks(refresh); ui.postDelayed(refresh, 10_000) }
    }

    private fun tile(name: String, value: String, unit: String, color: Int) {
        val c = card(14)
        c.addView(text(12f, Ui.TEXT3, s = name))
        val row = LinearLayout(this).apply { gravity = Gravity.BOTTOM }
        row.addView(text(24f, color, Ui.regular, value))
        if (unit.isNotEmpty()) row.addView(text(12.5f, Ui.TEXT2, s = unit), lp(-2, -2, start = dpi(6), bottom = dpi(3)))
        c.addView(row, lp(top = dpi(6)))
        val i = grid.childCount
        grid.addView(c, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
            width = 0
            setMargins(if (i % 2 == 0) 0 else dpi(5), 0, if (i % 2 == 0) dpi(5) else 0, dpi(10))
        })
    }

    override fun onDestroy() { ui.removeCallbacks(refresh); super.onDestroy() }

    private fun title(name: String) = try {
        LocalDateTime.parse(name, DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
            .format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.getDefault()))
    } catch (_: Exception) { name }
}
