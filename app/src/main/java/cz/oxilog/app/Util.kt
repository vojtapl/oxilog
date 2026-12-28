package cz.oxilog.app

import android.content.Context
import android.os.Environment
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Length of one CSV chunk file. Every line is flushed anyway; chunks only keep files a manageable size. */
const val CHUNK_MS = 15 * 60 * 1000L

/** How often written data is forced to the flash (fsync), on top of the per-line flush to the OS. */
const val SYNC_MS = 30_000L

private val ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")
private val FILE_TIME = DateTimeFormatter.ofPattern("HHmmss")
private val SESSION_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

fun isoTime(epochMs: Long): String = Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(ISO)
fun fileTime(epochMs: Long): String = Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(FILE_TIME)
fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

/**
 * Append-only text file, flushed on every line and fsynced every [SYNC_MS].
 * A crash, a killed process or a dead phone battery loses at most the last unsynced seconds.
 */
class DurableWriter(file: File, append: Boolean) {
    private val fos = FileOutputStream(file, append)
    private val w = OutputStreamWriter(fos, Charsets.UTF_8)
    private var lastSync = System.currentTimeMillis()

    fun line(s: String) {
        w.write(s); w.write("\n"); w.flush()
        val now = System.currentTimeMillis()
        if (now - lastSync >= SYNC_MS) { lastSync = now; fos.fd.sync() }
    }

    fun close() {
        try { w.flush(); fos.fd.sync() } catch (_: Exception) {}
        try { w.close() } catch (_: Exception) {}
    }
}

object Storage {
    /** /storage/emulated/0/OxiLog when "all files access" is granted, else the app's own external folder. */
    fun base(ctx: Context): File =
        if (Environment.isExternalStorageManager()) File(Environment.getExternalStorageDirectory(), "OxiLog")
        else File(ctx.getExternalFilesDir(null), "OxiLog")

    fun newSessionDir(ctx: Context): File {
        val dir = File(base(ctx), Instant.now().atZone(ZoneId.systemDefault()).format(SESSION_TIME))
        File(dir, "oximeter").mkdirs()
        check(File(dir, "oximeter").isDirectory) { "Cannot create $dir" }
        return dir
    }

    fun sessions(ctx: Context): List<File> =
        (base(ctx).listFiles { f -> f.isDirectory && File(f, "oximeter").isDirectory } ?: emptyArray())
            .sortedByDescending { it.name }
}

/** Append-only, flushed-per-line log (`<iso time> [tag] message`). Thread safe. */
class SessionLog(file: File?) {
    companion object { val NONE = SessionLog(null) } // logcat only

    private val writer = file?.let { try { DurableWriter(it, true) } catch (_: Exception) { null } }

    @Synchronized
    fun log(tag: String, msg: String) {
        try { writer?.line("${isoTime(System.currentTimeMillis())} [$tag] $msg") } catch (_: Exception) {}
        android.util.Log.i("OxiLog", "[$tag] $msg")
    }

    @Synchronized
    fun close() { writer?.close() }
}
