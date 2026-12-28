package cz.oxilog.app

import java.io.File

/**
 * One recording on disk: session.log plus parameter and waveform CSV chunks, written line by line
 * as frames arrive. The format is documented in docs/DATA_FORMAT.md.
 */
class SessionWriter(val dir: File) {
    val log = SessionLog(File(dir, "session.log"))
    private val oxDir = File(dir, "oximeter").apply { mkdirs() }
    private val paramCsv = ChunkedCsv(
        oxDir, "oximeter",
        "epoch_ms,time,spo2,pulse_bpm,pi,battery_pct,battery_state,state,motion_vector,steps,raw_frame_hex", log
    )
    private val waveCsv = ChunkedCsv(
        oxDir, "oximeter_wave", "epoch_ms,spo2,pulse_bpm,pi,battery_pct,state,n_samples,samples", log
    )
    private var last: Pc60Param? = null

    fun param(p: Pc60Param, raw: ByteArray, now: Long) {
        last = p
        paramCsv.write("$now,${isoTime(now)},${p.spo2},${p.pulse},${p.pi},${p.batteryLevel},0,${p.flags},0,0,${raw.hex()}", now)
        Status.paramRows++
        if (p.valid) Status.validRows++
    }

    fun wave(raw: IntArray, now: Long) {
        val p = last
        val s = raw.joinToString(" ") { (it and 127).toString() }
        waveCsv.write("$now,${p?.spo2 ?: 0},${p?.pulse ?: 0},${p?.pi ?: 0},${p?.batteryLevel ?: 0},${p?.flags ?: 0},${raw.size},$s", now)
        Status.waveSamples += raw.size
    }

    fun close() {
        paramCsv.close(); waveCsv.close()
        log.close()
    }
}

/**
 * CSV writer that starts a new numbered file every [CHUNK_MS], flushes every line and fsyncs regularly.
 * Numbering continues after files already in the folder, so a resumed session never overwrites data.
 */
class ChunkedCsv(private val dir: File, private val prefix: String, private val header: String, private val log: SessionLog) {
    private var w: DurableWriter? = null
    private var index = (dir.listFiles()?.count { Regex("${prefix}_\\d{3}_\\d{6}\\.csv").matches(it.name) }) ?: 0
    private var startMs = 0L
    private var failures = 0

    @Synchronized
    fun write(line: String, now: Long) {
        try {
            if (w == null || now - startMs >= CHUNK_MS) open(now)
            w!!.line(line)
            if (failures > 0) { log.log("storage", "$prefix writing again after $failures failure(s)"); failures = 0 }
            Status.writeError = null
        } catch (e: Exception) {
            if (failures++ < 5) log.log("storage", "$prefix write failed: $e")
            Status.writeError = e.toString()
            try { w?.close() } catch (_: Exception) {}
            w = null // retry with a fresh file on the next line
        }
    }

    private fun open(now: Long) {
        close()
        val f = File(dir, "%s_%03d_%s.csv".format(prefix, index++, fileTime(now)))
        w = DurableWriter(f, false).also { it.line(header) }
        startMs = now
        log.log("storage", "chunk -> ${f.name}")
    }

    @Synchronized
    fun close() {
        w?.close()
        w = null
    }
}
