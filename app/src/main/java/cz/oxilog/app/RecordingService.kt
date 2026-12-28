package cz.oxilog.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.File

/**
 * Owns the oximeter link and the recording.
 *
 * Runs while the app is on screen, while recording, and - with auto-record on - all the time, waiting
 * for the oximeter. With auto-record a recording starts as soon as the oximeter connects and ends
 * after [END_MS] without a valid reading (finger out, oximeter off or flat); STOP also ends it, and then
 * no new recording starts until the oximeter has disconnected.
 *
 * The active session folder is kept in preferences, so after the process is killed the same recording
 * continues (new chunk files) when the service comes back.
 */
class RecordingService : Service(), OximeterLink.Listener {
    companion object {
        const val ACTION_WATCH = "cz.oxilog.app.WATCH"       // app came to the screen
        const val ACTION_UNWATCH = "cz.oxilog.app.UNWATCH"   // app left the screen
        const val ACTION_START = "cz.oxilog.app.START"
        const val ACTION_STOP = "cz.oxilog.app.STOP"
        const val ACTION_RESUME = "cz.oxilog.app.RESUME"
        const val ACTION_AUTO_OFF = "cz.oxilog.app.AUTO_OFF"
        private const val CHANNEL = "status"
        private const val NOTIF_ID = 1
        private const val PREFS = "service"
        private const val KEY_ACTIVE = "active_dir"
        private const val KEY_AUTO = "auto_record"
        /** A recording ends after this long without a valid reading. */
        const val END_MS = 30 * 60_000L

        @Volatile var instance: RecordingService? = null
            private set
        @Volatile var sessionDir: File? = null
            private set
        @Volatile var sessionStartEpoch = 0L
            private set
        val recording get() = sessionDir != null

        fun autoRecord(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO, true)
        fun setAutoRecord(ctx: Context, on: Boolean) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO, on).apply()
            send(ctx, if (on) ACTION_RESUME else ACTION_AUTO_OFF)
        }
        fun activeDir(ctx: Context): String? = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ACTIVE, null)

        fun send(ctx: Context, action: String) {
            try {
                ctx.startForegroundService(Intent(ctx, RecordingService::class.java).setAction(action))
            } catch (e: Exception) {
                android.util.Log.w("OxiLog", "cannot start service for $action: $e")
            }
        }
    }

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var link: OximeterLink? = null
    private var writer: SessionWriter? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var watched = false
    private var suppressAuto = false     // after STOP: no auto-start until the oximeter disconnects
    private var sessionStartMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Oximeter status", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            android.util.Log.e("OxiLog", "startForeground failed", e)
            stopSelf(); return START_NOT_STICKY
        }
        val l = link ?: OximeterLink(this, this).also { link = it; it.start() }
        // first start of this process: continue a recording that was interrupted by the process dying
        if (writer == null) prefs.getString(KEY_ACTIVE, null)?.let { resume(File(it)) }

        when (intent?.action) {
            ACTION_WATCH -> watched = true
            ACTION_UNWATCH -> watched = false
            ACTION_START -> { suppressAuto = false; if (writer == null) startSession(null, "start pressed") }
            ACTION_STOP -> { endSession("stop pressed"); suppressAuto = Status.link == Link.CONNECTED }
            ACTION_AUTO_OFF -> {}
            ACTION_RESUME, null -> {}
        }
        l.eager = watched || recording
        updateWakeLock()
        main.removeCallbacks(watchdog); main.post(watchdog)
        if (!watched && !recording && !autoRecord(this)) { shutdown(); return START_NOT_STICKY }
        return START_STICKY
    }

    // --- recording ----------------------------------------------------------------------

    private fun resume(dir: File) {
        val newest = File(dir, "oximeter").listFiles()?.maxOfOrNull { it.lastModified() } ?: dir.lastModified()
        if (System.currentTimeMillis() - newest > END_MS) {
            prefs.edit().remove(KEY_ACTIVE).commit() // too old to continue: it has simply ended
            return
        }
        startSession(dir, "resumed after the app was restarted")
    }

    private fun startSession(resumeDir: File?, why: String) {
        val dir = try {
            resumeDir?.also { File(it, "oximeter").mkdirs() } ?: Storage.newSessionDir(this)
        } catch (e: Exception) {
            Status.writeError = "cannot create folder: ${e.message}"; return
        }
        prefs.edit().putString(KEY_ACTIVE, dir.absolutePath).commit()
        val w = SessionWriter(dir)
        synchronized(lock) {
            Status.resetCounters()
            if (resumeDir == null) { History.clear(); sessionStartEpoch = System.currentTimeMillis() }
            else sessionStartEpoch = dir.name.let { parseSessionStart(it) } ?: System.currentTimeMillis()
            writer = w
            sessionDir = dir
        }
        if (resumeDir != null) Thread {
            try {
                val d = SessionData.load(dir)
                History.load(d)
                // counters cover the whole session, not just this process
                Status.paramRows += d.size; Status.validRows += d.valid.count { it }
            } catch (_: Exception) {}
        }.start()
        sessionStartMs = SystemClock.elapsedRealtime()
        w.log.log("service", "recording ($why): $dir")
        w.log.log("service", "oximeter: ${Status.link}${Status.deviceName?.let { " $it" } ?: ""}")
        link?.eager = true
        updateWakeLock()
        main.post { refreshNotification() }
    }

    private fun endSession(why: String) {
        val w = synchronized(lock) { writer.also { writer = null; sessionDir = null } } ?: return
        w.log.log("service", "recording ended: $why; ${Status.paramRows} rows (${Status.validRows} valid), ${Status.waveSamples} wave samples")
        w.close()
        prefs.edit().remove(KEY_ACTIVE).commit()
        Thread { try { SessionSummary.compute(w.dir) } catch (_: Exception) {} }.start()
        link?.eager = watched
        updateWakeLock()
        refreshNotification()
        if (!watched && !autoRecord(this)) shutdown()
    }

    private fun parseSessionStart(name: String): Long? = try {
        java.time.LocalDateTime.parse(name, java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    } catch (_: Exception) { null }

    // --- link events (BLE thread) ---------------------------------------------------------

    override fun onLinkUp(name: String) {
        synchronized(lock) {
            writer?.log?.log("oximeter", "connected to $name")
            if (writer == null) History.clear()
        }
        main.post {
            if (writer == null && autoRecord(this) && !suppressAuto) startSession(null, "oximeter connected")
            updateWakeLock(); refreshNotification()
        }
    }

    override fun onLinkDown(reason: String) {
        synchronized(lock) {
            writer?.let { it.log.log("oximeter", "link lost ($reason)"); Status.reconnects++ }
        }
        Status.spo2 = 0; Status.pulse = 0; Status.pi = 0
        main.post { suppressAuto = false; updateWakeLock(); refreshNotification() }
    }

    override fun onParam(p: Pc60Param, raw: ByteArray) {
        val now = System.currentTimeMillis()
        val t = SystemClock.elapsedRealtime()
        Status.battery = p.batteryLevel
        Status.probeOff = p.probeOff; Status.searching = p.searching
        if (p.valid) {
            Status.lastValidMs = t
            Status.spo2 = p.spo2; Status.pulse = p.pulse; Status.pi = p.pi
        } else { Status.spo2 = 0; Status.pulse = 0; Status.pi = 0 }
        History.add(now, p.spo2, p.pulse, p.pi, p.valid && !p.searching)
        synchronized(lock) { writer?.param(p, raw, now) }
    }

    override fun onWave(raw: IntArray) {
        for (v in raw) {
            val beat = v and 0x80 != 0
            if (beat) Status.lastBeatMs = SystemClock.elapsedRealtime()
            Wave.push((v and 127) or (if (beat) 0x100 else 0))
        }
        synchronized(lock) { writer?.wave(raw, System.currentTimeMillis()) }
    }

    override fun log(msg: String) {
        synchronized(lock) { (writer?.log ?: SessionLog.NONE).log("oximeter", msg) }
    }

    // --- housekeeping ---------------------------------------------------------------------

    /** Every 5 s: end a recording without readings for [END_MS], refresh the notification. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (instance == null) return
            if (writer != null) {
                val lastGood = maxOf(Status.lastValidMs, sessionStartMs)
                if (SystemClock.elapsedRealtime() - lastGood > END_MS) {
                    endSession("no valid reading for ${END_MS / 60_000} min")
                    suppressAuto = Status.link == Link.CONNECTED
                }
            }
            refreshNotification()
            main.postDelayed(this, 5000)
        }
    }

    /** CPU stays awake while recording, connected or on screen; a waiting scan runs in the Bluetooth chip. */
    private fun updateWakeLock() {
        val need = recording || watched || Status.link == Link.CONNECTED || Status.link == Link.CONNECTING
        val wl = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "oxilog:link").also { it.setReferenceCounted(false); wakeLock = it }
        if (need && !wl.isHeld) wl.acquire() else if (!need && wl.isHeld) wl.release()
    }

    private fun shutdown() {
        main.removeCallbacks(watchdog)
        link?.shutdown(); link = null
        wakeLock?.let { if (it.isHeld) it.release() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // Destroyed by the system while recording: close the files but keep KEY_ACTIVE so it resumes.
        synchronized(lock) {
            writer?.let { it.log.log("service", "service destroyed by the system, files closed"); it.close() }
            writer = null; sessionDir = null
        }
        main.removeCallbacks(watchdog)
        link?.shutdown(); link = null
        wakeLock?.let { if (it.isHeld) it.release() }
        instance = null
        super.onDestroy()
    }

    private fun refreshNotification() {
        if (instance == null) return
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
    }

    private fun notification(): Notification {
        val now = SystemClock.elapsedRealtime()
        val live = now - Status.lastValidMs < 5000
        val (title, body) = when {
            Status.writeError != null -> "Saving failed" to (Status.writeError ?: "")
            recording && live -> "Recording · SpO₂ ${Status.spo2}% · ${Status.pulse} bpm" to "${Status.validRows} readings saved"
            recording -> "Recording · ${linkText()}" to "${Status.validRows} readings saved · reconnects automatically"
            Status.link == Link.CONNECTED -> "Connected" to (if (live) "SpO₂ ${Status.spo2}% · ${Status.pulse} bpm" else "not recording")
            autoRecord(this) -> "Waiting for the oximeter" to "Recording starts when it connects"
            else -> "OxiLog" to linkText()
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(body)
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setContentIntent(open)
        if (recording) b.addAction(0, "Stop recording", pending(ACTION_STOP, 1))
        else if (autoRecord(this)) b.addAction(0, "Turn off auto-record", pending(ACTION_AUTO_OFF_PREF, 2))
        return b.build()
    }

    private fun pending(action: String, code: Int) = PendingIntent.getBroadcast(
        this, code, Intent(this, ActionReceiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE
    )

    private fun linkText() = when (Status.link) {
        Link.OFF -> "idle"
        Link.BLUETOOTH_OFF -> "Bluetooth is off"
        Link.SEARCHING -> "searching for the oximeter"
        Link.CONNECTING -> "connecting"
        Link.CONNECTED -> "connected"
    }
}

const val ACTION_AUTO_OFF_PREF = "cz.oxilog.app.AUTO_OFF_PREF"

/** Notification buttons, and re-arming after a reboot. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            RecordingService.ACTION_STOP -> RecordingService.send(ctx, RecordingService.ACTION_STOP)
            ACTION_AUTO_OFF_PREF -> RecordingService.setAutoRecord(ctx, false)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                if (RecordingService.autoRecord(ctx) || RecordingService.activeDir(ctx) != null)
                    RecordingService.send(ctx, RecordingService.ACTION_RESUME)
        }
    }
}
