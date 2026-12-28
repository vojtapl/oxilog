package cz.oxilog.app

import java.util.UUID

/** PF-10AW (PC-60FW family) talks over the Nordic UART service; the device pushes data once enabled. */
object Nus {
    val SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    val WRITE: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    val NOTIFY: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
}

class Frame(val cmd: Int, val payload: ByteArray, val raw: ByteArray)

/**
 * PC-60FW BLE protocol, spoken by the Viatom PC-60FW family of oximeters, including the PF-10AW.
 * Frame: AA 55 | token | len | type | payload | crc8-maxim, len = payload + 2, total = 4 + len.
 * Data token is 0x0F. Types: 0 heartbeat, 1 params, 2 wave, 4/5 enable acks.
 * Params: [0] SpO2, [1..2] pulse LE, [3] PI, [4] flags (bit1 probe off, bit2 searching), [5] bits 6-7 battery level 0..3.
 * Wave: 5 samples, value = b & 127, bit 7 = pulse beat marker.
 */
object Pc60 {
    const val TOKEN_DATA = 0x0F
    const val T_HEARTBEAT = 0x80
    const val T_ENABLE_PARAM = 0x84
    const val T_ENABLE_WAVE = 0x85

    fun crc(b: ByteArray, from: Int, to: Int): Int {
        var c = 0
        for (i in from until to) {
            c = c xor (b[i].toInt() and 0xFF)
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x8C else c ushr 1 }
        }
        return c
    }

    fun command(type: Int, arg: Int): ByteArray {
        val f = byteArrayOf(0xAA.toByte(), 0x55, TOKEN_DATA.toByte(), 3, type.toByte(), arg.toByte(), 0)
        f[6] = crc(f, 0, 6).toByte()
        return f
    }
}

class Pc60Parser {
    private var buf = ByteArray(0)

    fun feed(data: ByteArray): List<Frame> {
        buf += data
        val out = ArrayList<Frame>()
        var i = 0
        while (buf.size - i >= 6) {
            if ((buf[i].toInt() and 0xFF) != 0xAA || buf[i + 1].toInt() != 0x55) { i++; continue }
            val len = buf[i + 3].toInt() and 0xFF
            val total = 4 + len
            if (len < 2) { i++; continue }
            if (buf.size - i < total) break
            if (Pc60.crc(buf, i, i + total - 1) == (buf[i + total - 1].toInt() and 0xFF)) {
                val token = buf[i + 2].toInt() and 0xFF
                if (token == Pc60.TOKEN_DATA) {
                    out += Frame(buf[i + 4].toInt() and 0xFF, buf.copyOfRange(i + 5, i + total - 1), buf.copyOfRange(i, i + total))
                }
                i += total
            } else {
                i++
            }
        }
        buf = buf.copyOfRange(i, buf.size)
        if (buf.size > 4096) buf = ByteArray(0)
        return out
    }
}

class Pc60Param(private val p: ByteArray) {
    private fun u(i: Int) = p[i].toInt() and 0xFF
    val spo2 = u(0)
    val pulse = u(1) or (u(2) shl 8)
    val pi = u(3)
    val flags = u(4)
    val probeOff = flags and 2 != 0
    val searching = flags and 4 != 0
    val batteryLevel = (u(5) and 0xC0) shr 6
    val valid get() = !probeOff && spo2 in 1..100 && pulse in 1..300

    companion object { const val MIN_SIZE = 6 }
}

