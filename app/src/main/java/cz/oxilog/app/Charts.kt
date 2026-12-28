package cz.oxilog.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * SpO2 and pulse over time, two stacked panels sharing a time axis.
 * Each pixel bucket shows the mean as a line over a faint min-max band, with a gradient area below.
 * Touch and drag to read values; pinch to zoom when [zoomable].
 */
class TrendChart(ctx: Context) : View(ctx) {
    var data: SessionData? = null
        set(v) { field = v; invalidate() }
    /** Visible window; when [live], the end follows the newest point. */
    var windowMs = 5 * 60_000L
    var live = true
    var zoomable = false

    private val d = ctx.resources.displayMetrics.density
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.LINE; strokeWidth = d; style = Paint.Style.STROKE; pathEffect = DashPathEffect(floatArrayOf(3 * d, 4 * d), 0f)
    }
    private val separator = Paint().apply { color = Ui.LINE; strokeWidth = 1.5f * d }
    private val axisText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.TEXT3; textSize = 10.5f * d; typeface = Ui.regular }
    private val titleText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * d; typeface = Ui.medium; letterSpacing = 0.1f }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * d; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val band = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val area = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.TEXT2; strokeWidth = d }
    private val tipBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.CARD_HI }
    private val tipText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.TEXT; textSize = 12.5f * d; typeface = Ui.medium }
    private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.TEXT3; textSize = 13f * d; textAlign = Paint.Align.CENTER }

    // zoom state for static charts: visible range as fractions of the full range
    private var zFrom = 0.0
    private var zTo = 1.0
    private var scrubX = -1f

    private val scale = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean {
            val span = zTo - zFrom
            val focus = zFrom + span * (det.focusX / width)
            val newSpan = (span / det.scaleFactor).coerceIn(0.002, 1.0)
            zFrom = focus - newSpan * (det.focusX / width)
            zTo = zFrom + newSpan
            if (zFrom < 0) { zTo -= zFrom; zFrom = 0.0 }
            if (zTo > 1) { zFrom -= zTo - 1; zTo = 1.0; zFrom = max(0.0, zFrom) }
            scrubX = -1f
            invalidate()
            return true
        }
    })
    private var downX = 0f; private var downY = 0f; private var decided = false; private var lastPanX = 0f

    fun resetZoom() { zFrom = 0.0; zTo = 1.0; invalidate() }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (zoomable) scale.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; lastPanX = e.x; decided = false }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount > 1) {
                    parent.requestDisallowInterceptTouchEvent(true)
                    // two fingers: pan
                    val span = zTo - zFrom
                    val dx = (e.getX(0) - lastPanX) / width * span
                    lastPanX = e.getX(0)
                    if (!scale.isInProgress && span < 1) { zFrom = (zFrom - dx).coerceIn(0.0, 1 - span); zTo = zFrom + span; invalidate() }
                    return true
                }
                lastPanX = e.x
                if (!decided) {
                    val dx = abs(e.x - downX); val dy = abs(e.y - downY)
                    if (dx < 8 * d && dy < 8 * d) return true
                    decided = true
                    if (dy > dx) { scrubX = -1f; invalidate(); return false } // vertical: let the page scroll
                    parent.requestDisallowInterceptTouchEvent(true)
                }
                scrubX = e.x; invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> lastPanX = e.getX(0)
            MotionEvent.ACTION_UP -> { if (!decided) { scrubX = if (scrubX < 0) e.x else -1f; invalidate() } }
            MotionEvent.ACTION_CANCEL -> { scrubX = -1f; invalidate() }
        }
        return true
    }

    private class Bucket(var n: Int = 0, var sum: Double = 0.0, var mn: Int = Int.MAX_VALUE, var mx: Int = Int.MIN_VALUE)

    override fun onDraw(c: Canvas) {
        val data = data
        val w = width.toFloat(); val h = height.toFloat()
        val padR = 34 * d
        val plotW = w - padR
        val timeH = 18 * d
        val titleH = 18 * d
        val gap = 40 * d
        val panelH = (h - timeH - 2 * titleH - gap) / 2
        val sTop = titleH; val pTop = titleH * 2 + panelH + gap

        if (data == null || data.size == 0) {
            c.drawText(if (live) "Waiting for readings…" else "No readings", w / 2, h / 2, empty)
            return
        }
        // visible time range
        val first = data.t.first(); val last = data.t.last()
        val t1: Long; val t0: Long
        if (live) {
            t1 = max(last, System.currentTimeMillis() - 1000)
            t0 = if (windowMs > 0) t1 - windowMs else min(first, t1 - 60_000)
        } else {
            val full = max(last - first, 60_000L)
            t0 = first + (full * zFrom).toLong(); t1 = first + (full * zTo).toLong()
        }
        val span = (t1 - t0).toFloat()
        fun x(t: Long) = (t - t0) / span * plotW

        // buckets of 2 px
        val step = 2 * d
        val nb = max(1, (plotW / step).toInt())
        val bS = Array(nb) { Bucket() }; val bP = Array(nb) { Bucket() }
        var pLo = Int.MAX_VALUE; var pHi = Int.MIN_VALUE; var sLo = 100
        var lastIdx = -1
        for (i in 0 until data.size) {
            if (!data.valid[i]) continue
            val tt = data.t[i]
            if (tt < t0 || tt > t1) continue
            val b = ((tt - t0) / span * nb).toInt().coerceIn(0, nb - 1)
            bS[b].add(data.spo2[i]); bP[b].add(data.pulse[i])
            pLo = min(pLo, data.pulse[i]); pHi = max(pHi, data.pulse[i]); sLo = min(sLo, data.spo2[i])
            lastIdx = i
        }
        // axis ranges: SpO2 at least 90-100, lower if needed; pulse padded to tens
        val sMin = min(90, (sLo - 2) / 5 * 5).coerceAtLeast(50).toFloat(); val sMax = 100f
        if (pHi == Int.MIN_VALUE) { pLo = 50; pHi = 90 }
        val pMin = ((pLo - 5) / 10 * 10).toFloat(); val pMax = ((pHi + 14) / 10 * 10).toFloat()

        // solid divider in the middle of the space between the two panels, so they read as two charts
        val sepY = sTop + panelH + gap / 2
        c.drawLine(0f, sepY, w, sepY, separator)
        drawPanel(c, "SpO₂ %", Ui.SPO2, sTop, panelH, plotW, w, sMin, sMax, if (sMax - sMin > 20) 10 else 5)
        drawPanel(c, "PULSE BPM", Ui.PULSE, pTop, panelH, plotW, w, pMin, pMax, niceStep(pMax - pMin))
        drawTime(c, t0, t1, plotW, h, sTop, panelH, pTop)

        val gapBuckets = max(1, (6000 / (span / nb)).toInt()) // up to 6 s without data is still continuous
        drawSeries(c, bS, nb, step, sTop, panelH, sMin, sMax, Ui.SPO2, gapBuckets)
        drawSeries(c, bP, nb, step, pTop, panelH, pMin, pMax, Ui.PULSE, gapBuckets)

        // newest point marker (live)
        if (live && lastIdx >= 0 && System.currentTimeMillis() - data.t[lastIdx] < 5000) {
            val lx = x(data.t[lastIdx])
            marker(c, lx, sTop + (sMax - data.spo2[lastIdx]) / (sMax - sMin) * panelH, Ui.SPO2)
            marker(c, lx, pTop + (pMax - data.pulse[lastIdx]) / (pMax - pMin) * panelH, Ui.PULSE)
        }

        // crosshair
        if (scrubX in 0f..plotW) {
            val tt = t0 + (scrubX / plotW * span).toLong()
            var best = -1; var bestD = Long.MAX_VALUE
            // binary search the nearest valid point
            var lo = 0; var hi = data.size - 1
            while (lo < hi) { val m = (lo + hi) / 2; if (data.t[m] < tt) lo = m + 1 else hi = m }
            for (j in max(0, lo - 30)..min(data.size - 1, lo + 30)) {
                if (!data.valid[j]) continue
                val dd = abs(data.t[j] - tt); if (dd < bestD) { bestD = dd; best = j }
            }
            if (best >= 0 && bestD < max(10_000L, (span / plotW * 6 * d).toLong())) {
                val bx = x(data.t[best])
                c.drawLine(bx, sTop, bx, sTop + panelH, cross)
                c.drawLine(bx, pTop, bx, pTop + panelH, cross)
                marker(c, bx, sTop + (sMax - data.spo2[best]) / (sMax - sMin) * panelH, Ui.SPO2)
                marker(c, bx, pTop + (pMax - data.pulse[best]) / (pMax - pMin) * panelH, Ui.PULSE)
                val z = Instant.ofEpochMilli(data.t[best]).atZone(ZoneId.systemDefault())
                val s = "%02d:%02d:%02d   %d %%   %d bpm".format(z.hour, z.minute, z.second, data.spo2[best], data.pulse[best])
                val tw = tipText.measureText(s) + 20 * d
                val tx = (bx - tw / 2).coerceIn(0f, w - tw)
                val ty = sTop + panelH + 2 * d
                c.drawRoundRect(RectF(tx, ty, tx + tw, ty + 24 * d), 12 * d, 12 * d, tipBg)
                c.drawText(s, tx + 10 * d, ty + 16.5f * d, tipText)
            }
        }
    }

    private fun Bucket.add(v: Int) { n++; sum += v; mn = min(mn, v); mx = max(mx, v) }

    private fun niceStep(range: Float) = when { range > 120 -> 40; range > 60 -> 20; range >= 25 -> 10; else -> 5 }

    private fun drawPanel(c: Canvas, title: String, color: Int, top: Float, ph: Float, plotW: Float, w: Float, lo: Float, hi: Float, step: Int) {
        titleText.color = color
        c.drawText(title, 0f, top - 6 * d, titleText)
        var v = (lo / step).toInt() * step
        while (v <= hi) {
            if (v >= lo) {
                val y = top + (hi - v) / (hi - lo) * ph
                c.drawLine(0f, y, plotW, y, grid)
                c.drawText("$v", plotW + 6 * d, y + 4 * d, axisText)
            }
            v += step
        }
    }

    private fun drawTime(c: Canvas, t0: Long, t1: Long, plotW: Float, h: Float, sTop: Float, ph: Float, pTop: Float) {
        val pxPerMs = plotW / (t1 - t0)
        val tick = listOf(15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L, 900_000L, 1_800_000L, 3_600_000L, 7_200_000L)
            .firstOrNull { it * pxPerMs > 64 * d } ?: 7_200_000L
        val zone = ZoneId.systemDefault()
        val off = zone.rules.getOffset(Instant.ofEpochMilli(t0)).totalSeconds * 1000L
        var tt = ((t0 + off) / tick + 1) * tick - off
        while (tt < t1) {
            val xx = (tt - t0) * pxPerMs
            // each panel gets its own grid; nothing crosses the divider
            c.drawLine(xx, sTop, xx, sTop + ph, grid)
            c.drawLine(xx, pTop, xx, pTop + ph, grid)
            val z = Instant.ofEpochMilli(tt).atZone(zone)
            val s = if (tick < 60_000) "%d:%02d:%02d".format(z.hour, z.minute, z.second) else "%d:%02d".format(z.hour, z.minute)
            val tw = axisText.measureText(s)
            c.drawText(s, (xx - tw / 2).coerceIn(0f, plotW - tw), h - 3 * d, axisText)
            tt += tick
        }
    }

    private fun drawSeries(c: Canvas, b: Array<Bucket>, nb: Int, step: Float, top: Float, ph: Float, lo: Float, hi: Float, color: Int, gapBuckets: Int) {
        fun y(v: Double) = top + ((hi - v) / (hi - lo)).toFloat().coerceIn(0f, 1f) * ph
        band.color = Ui.withAlpha(color, 45)
        line.color = color
        area.shader = LinearGradient(0f, top, 0f, top + ph, Ui.withAlpha(color, 70), Ui.withAlpha(color, 0), Shader.TileMode.CLAMP)
        var i = 0
        while (i < nb) {
            if (b[i].n == 0) { i++; continue }
            // one continuous run: buckets with data, allowing small holes
            var j = i; var lastFilled = i
            while (j + 1 < nb && (b[j + 1].n > 0 || j + 1 - lastFilled <= gapBuckets)) { j++; if (b[j].n > 0) lastFilled = j }
            j = lastFilled
            val lp = Path(); val ap = Path(); val bp = Path(); val bpBack = ArrayList<Pair<Float, Float>>()
            var started = false
            var firstX = 0f; var lastX = 0f
            for (k in i..j) {
                val bk = b[k]; if (bk.n == 0) continue
                val xx = k * step + step / 2
                val yy = y(bk.sum / bk.n)
                if (!started) { lp.moveTo(xx, yy); ap.moveTo(xx, top + ph); ap.lineTo(xx, yy); bp.moveTo(xx, y(bk.mx.toDouble())); firstX = xx; started = true }
                else { lp.lineTo(xx, yy); ap.lineTo(xx, yy); bp.lineTo(xx, y(bk.mx.toDouble())) }
                bpBack += xx to y(bk.mn.toDouble())
                lastX = xx
            }
            for (k in bpBack.indices.reversed()) bp.lineTo(bpBack[k].first, bpBack[k].second)
            bp.close()
            ap.lineTo(lastX, top + ph); ap.close()
            c.drawPath(ap, area)
            c.drawPath(bp, band)
            if (firstX == lastX) c.drawCircle(firstX, y(b[i].sum / b[i].n), line.strokeWidth, line.apply { style = Paint.Style.FILL })
            line.style = Paint.Style.STROKE
            c.drawPath(lp, line)
            i = j + 1
        }
    }

    private fun marker(c: Canvas, x: Float, y: Float, color: Int) {
        dotPaint.color = Ui.withAlpha(color, 60); c.drawCircle(x, y, 7 * d, dotPaint)
        dotPaint.color = color; c.drawCircle(x, y, 3.5f * d, dotPaint)
    }
}

/**
 * Vertical pleth bar, like on a fingertip oximeter: a continuous column that rises and falls with
 * the pulse wave. Samples are played out at a steady ~50 Hz from a small queue, so the bursty
 * Bluetooth delivery does not make it jump.
 */
class PlethBar(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private var level = 0f          // smoothed 0..1
    private var target = 0f
    private var lastNs = 0L
    private var carry = 0.0
    private var lastSampleMs = 0L
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.CARD_HI }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private var shaderH = -1f
    private val r = RectF()
    var running = false
        set(v) { field = v; if (v) { lastNs = 0; postInvalidateOnAnimation() } }

    override fun onDraw(c: Canvas) {
        val now = System.nanoTime()
        if (lastNs != 0L) {
            // 50 Hz, a little faster when the queue grows, slower when it runs dry
            val pending = Wave.pending()
            val rate = 50.0 * when { pending > 30 -> 1.25; pending > 15 -> 1.08; pending < 4 -> 0.9; else -> 1.0 }
            carry += (now - lastNs) / 1e9 * rate
            while (carry >= 1) {
                carry -= 1
                val v = Wave.pop()
                if (v < 0) { carry = 0.0; break }
                target = (v and 127) / 127f
                lastSampleMs = System.currentTimeMillis()
            }
            if (System.currentTimeMillis() - lastSampleMs > 3000) target = 0f
            val k = (1 - Math.exp(-(now - lastNs) / 1e9 * 30)).toFloat() // ~33 ms smoothing
            level += (target - level) * k
        }
        lastNs = now

        val w = width.toFloat(); val h = height.toFloat()
        val rad = w / 2
        r.set(0f, 0f, w, h)
        c.drawRoundRect(r, rad, rad, track)
        if (shaderH != h) {
            shaderH = h
            fill.shader = LinearGradient(0f, h, 0f, 0f, Ui.withAlpha(Ui.PULSE, 150), Ui.PULSE, Shader.TileMode.CLAMP)
        }
        val top = h - level.coerceIn(0f, 1f) * h
        if (h - top > 0.5f) {
            // never thinner than the corner radius, so the cap stays round
            r.set(0f, minOf(top, h - w), w, h)
            c.drawRoundRect(r, rad, rad, fill)
        }
        if (running) postInvalidateOnAnimation()
    }
}
