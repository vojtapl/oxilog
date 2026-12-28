package cz.oxilog.app

/** Connection phase of the oximeter link, as shown in the UI. */
enum class Link { OFF, BLUETOOTH_OFF, SEARCHING, CONNECTING, CONNECTED }

/** Live state shared between the service and the UI. Times are SystemClock.elapsedRealtime() unless noted. */
object Status {
    @Volatile var link = Link.OFF
    @Volatile var error: String? = null
    @Volatile var deviceName: String? = null
    @Volatile var lastFrameMs = 0L        // last frame of any kind (link alive)
    @Volatile var lastValidMs = 0L        // last parameter frame with a real reading
    @Volatile var spo2 = 0
    @Volatile var pulse = 0
    @Volatile var pi = 0                  // perfusion index in 0.1 % units
    @Volatile var probeOff = false
    @Volatile var searching = false
    @Volatile var battery = -1            // device battery level 0..3, -1 unknown
    @Volatile var rssi = 0                // dBm, 0 unknown
    @Volatile var frameRate = 0f          // frames per second
    @Volatile var connectedSinceMs = 0L
    @Volatile var lastBeatMs = 0L         // last pulse beat marker in the waveform

    // recording
    @Volatile var paramRows = 0
    @Volatile var validRows = 0
    @Volatile var waveSamples = 0L
    @Volatile var reconnects = 0
    @Volatile var writeError: String? = null

    fun resetCounters() {
        paramRows = 0; validRows = 0; waveSamples = 0; reconnects = 0; writeError = null
    }
}

/** SpO2 / pulse / PI history of the current recording (or connection), about one point per second. */
object History {
    private var n = 0
    private var t = LongArray(4096)       // epoch ms
    private var spo2 = IntArray(4096)
    private var pulse = IntArray(4096)
    private var pi = IntArray(4096)
    private var valid = BooleanArray(4096)
    @Volatile var version = 0             // bumped on every change, so views redraw only when needed
        private set

    @Synchronized fun clear() { n = 0; version++ }

    @Synchronized fun add(epochMs: Long, s: Int, p: Int, perf: Int, ok: Boolean) {
        if (n == t.size) {
            val m = n * 2
            t = t.copyOf(m); spo2 = spo2.copyOf(m); pulse = pulse.copyOf(m); pi = pi.copyOf(m); valid = valid.copyOf(m)
        }
        t[n] = epochMs; spo2[n] = s; pulse[n] = p; pi[n] = perf; valid[n] = ok
        n++; version++
    }

    @Synchronized fun load(d: SessionData) {
        clear()
        for (i in 0 until d.size) add(d.t[i], d.spo2[i], d.pulse[i], d.pi[i], d.valid[i])
    }

    /** Copy of the points since [fromEpochMs] (all when 0). */
    @Synchronized fun snapshot(fromEpochMs: Long = 0): SessionData {
        var a = 0
        if (fromEpochMs > 0) { var lo = 0; var hi = n; while (lo < hi) { val m = (lo + hi) / 2; if (t[m] < fromEpochMs) lo = m + 1 else hi = m }; a = lo }
        return SessionData(t.copyOfRange(a, n), spo2.copyOfRange(a, n), pulse.copyOfRange(a, n), pi.copyOfRange(a, n), valid.copyOfRange(a, n))
    }
}

/** Pleth waveform samples (0..127, about 50 Hz) waiting to be drawn, with pulse-beat markers. */
object Wave {
    private val q = IntArray(1024)
    private var head = 0
    private var size = 0

    /** Sample value in the low 7 bits; bit 8 (0x100) set = beat marker. */
    @Synchronized fun push(v: Int) {
        q[(head + size) % q.size] = v
        if (size < q.size) size++ else head = (head + 1) % q.size
    }

    @Synchronized fun pending() = size

    @Synchronized fun pop(): Int {
        if (size == 0) return -1
        val v = q[head]; head = (head + 1) % q.size; size--
        return v
    }

}
