package cz.oxilog.app

import java.io.File

/** Parameter rows of one session, read back from its CSV chunks (about one row per second). */
class SessionData(
    val t: LongArray,      // epoch ms
    val spo2: IntArray,
    val pulse: IntArray,
    val pi: IntArray,
    val valid: BooleanArray,
) {
    val size get() = t.size

    companion object {
        private val PARAM = Regex("oximeter_\\d{3}_\\d{6}\\.csv")

        fun load(sessionDir: File): SessionData {
            val files = (File(sessionDir, "oximeter").listFiles { f -> PARAM.matches(f.name) } ?: emptyArray())
                .sortedBy { it.name }
            val t = ArrayList<Long>(32768); val s = ArrayList<Int>(32768); val p = ArrayList<Int>(32768)
            val pi = ArrayList<Int>(32768); val v = ArrayList<Boolean>(32768)
            for (f in files) {
                f.useLines { lines ->
                    for (line in lines) {
                        // epoch_ms,time,spo2,pulse_bpm,pi,battery,battery_state,state,...
                        val c = line.split(',')
                        if (c.size < 8) continue
                        val ms = c[0].toLongOrNull() ?: continue // header or a torn last line
                        val sp = c[2].toIntOrNull() ?: continue
                        val pu = c[3].toIntOrNull() ?: continue
                        val st = c[7].toIntOrNull() ?: 0
                        t += ms; s += sp; p += pu; pi += (c[4].toIntOrNull() ?: 0)
                        v += sp in 1..100 && pu in 1..300 && st and 6 == 0 // not probe-off, not searching
                    }
                }
            }
            // chunks are in order, but sort to be safe after a resume
            val idx = t.indices.sortedBy { t[it] }
            return SessionData(
                LongArray(idx.size) { t[idx[it]] }, IntArray(idx.size) { s[idx[it]] },
                IntArray(idx.size) { p[idx[it]] }, IntArray(idx.size) { pi[idx[it]] },
                BooleanArray(idx.size) { v[idx[it]] },
            )
        }
    }

    /** Recording statistics. */
    fun stats(): Stats {
        if (size == 0) return Stats()
        var validMs = 0L
        var gapCount = 0; var gapMs = 0L
        var t90 = 0L; var t94 = 0L
        var sSum = 0.0; var sN = 0; var sMin = 0
        var pSum = 0.0; var pMin = 0; var pMax = 0
        var piSum = 0.0
        var lastValid = -1L
        for (i in 0 until size) {
            if (!valid[i]) continue
            if (lastValid >= 0) {
                val dt = t[i] - lastValid
                if (dt <= 5000) {
                    validMs += dt
                    if (spo2[i] < 90) t90 += dt
                    if (spo2[i] < 94) t94 += dt
                } else if (dt > 30_000) { gapCount++; gapMs += dt }
            }
            lastValid = t[i]
            if (sN == 0) { sMin = spo2[i]; pMin = pulse[i]; pMax = pulse[i] }
            sSum += spo2[i]; sN++; sMin = minOf(sMin, spo2[i])
            pSum += pulse[i]; pMin = minOf(pMin, pulse[i]); pMax = maxOf(pMax, pulse[i])
            piSum += pi[i]
        }
        if (sN == 0) return Stats(t.first(), t.last())
        return Stats(
            t.first(), t.last(), validMs, sSum / sN, sMin, t94, t90, odi3(),
            pSum / sN, pMin, pMax, piSum / sN / 10.0, gapCount, gapMs,
        )
    }

    /**
     * Desaturations: SpO2 at least 3 points below the highest value of the previous 2 minutes,
     * held for at least 10 s. Counted once until SpO2 recovers to within 1 point of that reference.
     */
    private fun odi3(): Int {
        var count = 0
        var inEvent = false
        var belowSince = -1L
        val win = ArrayDeque<Int>() // indices of valid rows in the last 120 s, for the reference max
        for (i in 0 until size) {
            if (!valid[i]) continue
            if (!inEvent) while (win.isNotEmpty() && t[i] - t[win.first()] > 120_000) win.removeFirst()
            val ref = win.maxOfOrNull { spo2[it] } ?: spo2[i]
            if (!inEvent) {
                if (ref - spo2[i] >= 3) {
                    if (belowSince < 0) belowSince = t[i]
                    if (t[i] - belowSince >= 10_000) { count++; inEvent = true }
                } else belowSince = -1
                win.addLast(i)
            } else if (spo2[i] >= ref - 1 || win.isEmpty()) {
                inEvent = false; belowSince = -1
                win.clear(); win.addLast(i)
            }
            // during an event the window is frozen, so the reference stays the pre-drop level
        }
        return count
    }
}

fun dur(ms: Long): String {
    val m = ms / 60_000
    return if (m >= 60) "%d h %02d min".format(m / 60, m % 60) else if (ms >= 60_000) "$m min" else "${ms / 1000} s"
}

data class Stats(
    val start: Long = 0, val end: Long = 0, val validMs: Long = 0,
    val spo2Mean: Double = 0.0, val spo2Min: Int = 0, val t94: Long = 0, val t90: Long = 0, val odi: Int = 0,
    val pulseMean: Double = 0.0, val pulseMin: Int = 0, val pulseMax: Int = 0, val piMean: Double = 0.0,
    val gaps: Int = 0, val gapMs: Long = 0,
) {
    val durationMs get() = end - start
    val hasReadings get() = validMs > 0 || spo2Mean > 0
    val odiPerHour get() = if (validMs > 600_000) odi * 3_600_000.0 / validMs else Double.NaN

    fun encode() = listOf(start, end, validMs, spo2Mean, spo2Min, t94, t90, odi, pulseMean, pulseMin, pulseMax, piMean, gaps, gapMs)
        .joinToString(",")

    companion object {
        fun decode(s: String): Stats? = try {
            val c = s.trim().split(',')
            Stats(c[0].toLong(), c[1].toLong(), c[2].toLong(), c[3].toDouble(), c[4].toInt(), c[5].toLong(), c[6].toLong(),
                c[7].toInt(), c[8].toDouble(), c[9].toInt(), c[10].toInt(), c[11].toDouble(), c[12].toInt(), c[13].toLong())
        } catch (_: Exception) { null }
    }
}

/** Stats of finished recordings, cached in `<session>/summary.csv` so the list opens instantly. */
object SessionSummary {
    private const val FILE = "summary.csv"

    fun cached(dir: File): Stats? {
        val f = File(dir, FILE)
        if (!f.exists()) return null
        val newest = File(dir, "oximeter").listFiles()?.maxOfOrNull { it.lastModified() } ?: 0
        if (newest > f.lastModified()) return null // data changed (e.g. resumed) since it was computed
        return try { Stats.decode(f.readText()) } catch (_: Exception) { null }
    }

    fun compute(dir: File): Stats {
        val s = SessionData.load(dir).stats()
        try { File(dir, FILE).writeText(s.encode()) } catch (_: Exception) {}
        return s
    }

    fun get(dir: File) = cached(dir) ?: compute(dir)
}
