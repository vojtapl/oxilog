package cz.oxilog.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * BLE connection to a PF-10 (PC-60FW protocol over Nordic UART). Finds the oximeter, connects,
 * enables streaming, and hands every decoded frame to [listener]. Reconnects forever.
 *
 * Two search styles:
 *  - eager ([eager] = true, app open or recording): low-latency scan bursts with retries; needs the CPU awake.
 *  - waiting (armed in the background): one long, low-power scan filtered on the known oximeter's address,
 *    which the Bluetooth chip runs on its own and which wakes the phone when the oximeter appears.
 */
@SuppressLint("MissingPermission")
class OximeterLink(private val ctx: Context, private val listener: Listener) {
    interface Listener {
        fun onLinkUp(name: String)
        fun onLinkDown(reason: String)
        fun onParam(p: Pc60Param, raw: ByteArray)
        /** 5 samples, value in bits 0-6, bit 7 kept as sent (beat marker). */
        fun onWave(raw: IntArray)
        fun log(msg: String)
    }

    private companion object {
        const val PREFS = "oximeter"
        const val KEY_ADDR = "address"
        const val KEY_NAME = "name"
        const val STALL_MS = 20_000L
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val thread = HandlerThread("ble").also { it.start() }
    private val handler = Handler(thread.looper)
    private val adapter: BluetoothAdapter? = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    private val power = ctx.getSystemService(PowerManager::class.java)
    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile private var running = false
    @Volatile var eager = true
        set(v) { if (field != v) { field = v; handler.post { if (gatt == null && running) { stopScan(); scan() } } } }
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var parser: Pc60Parser? = null
    private var lastFrameMs = 0L
    private var scanning = false
    private var up = false

    val knownAddress: String? get() = prefs.getString(KEY_ADDR, null)
    val knownName: String? get() = prefs.getString(KEY_NAME, null)

    fun start() {
        if (running) return
        running = true
        handler.post { scan() }
    }

    fun shutdown() {
        running = false
        val latch = CountDownLatch(1)
        handler.post {
            handler.removeCallbacksAndMessages(null)
            stopScan(); disconnect()
            latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)
        thread.quitSafely()
        Status.link = Link.OFF
    }

    // --- searching ---------------------------------------------------------------------

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, r: ScanResult) {
            val name = r.scanRecord?.deviceName ?: r.device.name ?: ""
            val match = name.startsWith("PF-10", true) || name.startsWith("PF10", true) || r.device.address == knownAddress
            if (match) handler.post { onFound(r.device, name.ifEmpty { knownName ?: "PF-10" }) }
        }

        override fun onScanFailed(errorCode: Int) {
            listener.log("scan failed $errorCode")
            scanning = false
            handler.postDelayed({ scan() }, 15_000)
        }
    }

    private val rescan = Runnable { if (running && gatt == null) { stopScan(); scan() } }

    private fun scan() {
        if (!running || gatt != null) return
        handler.removeCallbacks(rescan)
        val scanner = adapter?.bluetoothLeScanner
        if (adapter?.isEnabled != true || scanner == null) {
            Status.link = Link.BLUETOOTH_OFF
            Status.error = "Bluetooth is off"
            handler.postDelayed({ scan() }, 10_000)
            return
        }
        Status.link = Link.SEARCHING
        val addr = knownAddress
        // Unfiltered scans get no results with the screen off, and a long unfiltered scan is throttled.
        val filtered = addr != null && (!eager || !power.isInteractive)
        if (!eager && addr == null) {
            Status.error = "Open OxiLog once with the oximeter on, so it can learn which one is yours"
            handler.postDelayed(rescan, 60_000)
            return
        }
        val filters = if (filtered) listOf(ScanFilter.Builder().setDeviceAddress(addr!!).build()) else null
        val mode = if (eager) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_LOW_POWER
        try {
            scanner.startScan(filters, ScanSettings.Builder().setScanMode(mode).build(), scanCb)
            scanning = true
        } catch (e: Exception) {
            listener.log("startScan threw $e")
            handler.postDelayed({ scan() }, 15_000)
            return
        }
        if (eager) {
            // Android allows 5 scan starts per 30 s: scan 25 s, pause, retry.
            handler.postDelayed({
                if (scanning) { stopScan(); handler.postDelayed({ scan() }, 6_000) }
            }, 25_000)
        } else {
            handler.postDelayed(rescan, 10 * 60_000L) // refresh now and then; some stacks drop old scans
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) {}
    }

    private fun onFound(device: BluetoothDevice, name: String) {
        if (!scanning || !running || gatt != null) return
        stopScan()
        handler.removeCallbacks(rescan)
        prefs.edit().putString(KEY_ADDR, device.address).putString(KEY_NAME, name).apply()
        Status.deviceName = name
        listener.log("found '$name' ${device.address}, connecting")
        Status.link = Link.CONNECTING
        val g = device.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        gatt = g
        handler.postDelayed({ if (gatt === g && writeChar == null) lost("connect timeout", "Could not connect to the oximeter") }, 30_000)
    }

    // --- connection ---------------------------------------------------------------------

    private fun disconnect() {
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null; writeChar = null; parser = null
    }

    /**
     * [reason] goes to the log (with codes, for debugging); [user] is what the screen shows.
     * After a lost connection the app always searches again by itself.
     */
    private fun lost(reason: String, user: String = "Connection to the oximeter lost") {
        handler.removeCallbacks(pollTask)
        disconnect()
        Status.connectedSinceMs = 0; Status.rssi = 0; Status.frameRate = 0f
        Status.error = user
        if (up) { up = false; listener.onLinkDown(reason) } else listener.log("connect failed ($reason)")
        Status.link = Link.SEARCHING
        if (running) handler.postDelayed({ scan() }, 3_000)
    }

    /** Plain-language meaning of the Android/Bluetooth disconnect status codes seen in practice. */
    private fun disconnectText(status: Int) = when (status) {
        0, 19 -> "Oximeter switched off or finger taken out"
        8 -> "Oximeter out of range or its battery is empty"
        22 -> "Connection closed by the phone"
        34, 62 -> "Oximeter stopped responding"
        133, 257 -> "Could not connect to the oximeter"
        else -> "Connection to the oximeter lost"
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g != gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    if (!g.requestMtu(247)) g.discoverServices()
                } else lost("disconnected, status $status", disconnectText(status))
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            handler.post { if (g == gatt) g.discoverServices() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post { if (g == gatt) setup(g) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (g != gatt) return@post
                up = true
                lastFrameMs = SystemClock.elapsedRealtime()
                Status.link = Link.CONNECTED
                Status.connectedSinceMs = lastFrameMs
                Status.error = null
                beatProbe = 0; beatSeen = 0
                listener.onLinkUp(Status.deviceName ?: "PF-10")
                enableStreaming()
                lastHeartbeat = lastFrameMs
                handler.removeCallbacks(pollTask)
                handler.post(pollTask)
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) Status.rssi = rssi
        }

        @Deprecated("pre-API-33 callback")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") val v = c.value ?: return
            handler.post { onNotify(g, v) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            handler.post { onNotify(g, value) }
        }
    }

    private fun setup(g: BluetoothGatt) {
        val svc = g.getService(Nus.SERVICE) ?: return lost("no Nordic UART service", "Found device is not a PF-10 oximeter")
        val w = svc.getCharacteristic(Nus.WRITE)
        val n = svc.getCharacteristic(Nus.NOTIFY)
        if (w == null || n == null) return lost("missing characteristic", "Found device is not a PF-10 oximeter")
        writeChar = w
        parser = Pc60Parser()
        g.setCharacteristicNotification(n, true)
        val cccd = n.getDescriptor(CCCD) ?: return lost("no CCCD", "Found device is not a PF-10 oximeter")
        val indicate = n.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 &&
            n.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0
        @Suppress("DEPRECATION")
        run {
            cccd.value = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(cccd)
        }
    }

    private var lastEnable = 0L
    private var lastHeartbeat = 0L
    private var lastRssi = 0L
    private var rateStart = 0L
    private var rateCount = 0

    /** Every 0.5 s: heartbeat, re-enable streaming if it stalls, RSSI, and dead-link detection. */
    private val pollTask = object : Runnable {
        override fun run() {
            val g = gatt ?: return
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameMs > STALL_MS) return lost("no data for ${STALL_MS / 1000} s", "Oximeter stopped sending data")
            if (now - lastHeartbeat >= 5000) { lastHeartbeat = now; write(Pc60.command(Pc60.T_HEARTBEAT, 5)) }
            if (now - lastFrameMs > 3000 && now - lastEnable > 3000) enableStreaming()
            if (now - lastRssi >= 3000) { lastRssi = now; try { g.readRemoteRssi() } catch (_: Exception) {} }
            if (now - rateStart >= 2000) {
                if (rateStart != 0L) Status.frameRate = rateCount * 1000f / (now - rateStart)
                rateStart = now; rateCount = 0
            }
            handler.postDelayed(this, 500)
        }
    }

    private fun enableStreaming() {
        lastEnable = SystemClock.elapsedRealtime()
        write(Pc60.command(Pc60.T_ENABLE_PARAM, 1))
        handler.postDelayed({ write(Pc60.command(Pc60.T_ENABLE_WAVE, 1)) }, 300)
    }

    private fun write(bytes: ByteArray) {
        val g = gatt ?: return
        val w = writeChar ?: return
        w.writeType = if (w.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        @Suppress("DEPRECATION")
        run { w.value = bytes; g.writeCharacteristic(w) }
    }

    private var otherLogged = 0
    private var beatProbe = 0
    private var beatSeen = 0

    private fun onNotify(g: BluetoothGatt, data: ByteArray) {
        if (g != gatt) return
        for (f in parser?.feed(data) ?: return) {
            lastFrameMs = SystemClock.elapsedRealtime()
            Status.lastFrameMs = lastFrameMs
            rateCount++
            when {
                f.cmd == 1 && f.payload.size >= Pc60Param.MIN_SIZE -> listener.onParam(Pc60Param(f.payload), f.raw)
                f.cmd == 2 && f.payload.size >= 5 -> {
                    val raw = IntArray(5) { f.payload[it].toInt() and 0xFF }
                    if (beatProbe < 500) {
                        beatProbe += 5; beatSeen += raw.count { it and 0x80 != 0 }
                        if (beatProbe >= 500) listener.log("wave bit7 set in $beatSeen of 500 samples")
                    }
                    listener.onWave(raw)
                }
                f.cmd == 33 -> {} // periodic work-status frame (idle / no finger): only means the link is alive
                else -> if (otherLogged++ < 10) listener.log("frame type=${f.cmd} len=${f.payload.size} ${f.raw.hex()}")
            }
        }
    }
}
