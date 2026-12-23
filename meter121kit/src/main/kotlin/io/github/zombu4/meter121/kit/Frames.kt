// Frames the 121GW sends over its Bluetooth link, reassembled from the notification chunks.  Port of Frames.swift of the
// iPhone app's Meter121Kit (companion frames.py; analysis/ble_packet.md 3 and 6 of the firmware; FEATURES.md 2.10 and 2.11),
// with the byte and number-formatting helpers the Swift code gets from its standard library.
//
//     start  length  frame                                  check
//     F2     19      status frame (the reading)             XOR of all 19 bytes = 0
//     F4     5       echo of a key frame                    the two hex pairs equal
//     F8     15      echo of a set-clock frame              7th hex pair = XOR of the first six
//     F6     7       version answer of the fast build       XOR of all 7 bytes = 0
//     F7     7       bootloader version answer (F-1.03 on)  XOR of all 7 bytes = 0
//     F9     20      extended link diagnosis (F-1.15 on)    XOR of all 20 bytes = 0
//     FA     20      clock measurement (F-1.17 on)          XOR of all 20 bytes = 0
//     FB 01  3       answer to key code 0xBD (F-1.51)       XOR of the 3 bytes = 0
//     B5 5B  8+n     answer of the file transfer (2.10)     CRC-16/CCITT-FALSE
//
// Bytes inside a binary frame can equal a start byte, so a frame is taken only when its whole length is present and its
// check passes; otherwise the first byte is dropped and the search goes on from the next one.
//
// Bytes are ByteArray; `u8` gives a byte as 0..255.  Where Swift has UInt8 / UInt16 / UInt32 the Kotlin API uses Int
// (0..255, 0..65535) and Long (32-bit values), as the Swift code's Int is 64 bits wide.

package io.github.zombu4.meter121.kit

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/** The value of a byte as 0..255. */
val Byte.u8: Int get() = toInt() and 0xFF

/** A byte array from values 0..255. */
fun bytesOf(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

/** String.format with the locale fixed, so digits are always ASCII (Swift's String(format:) is not localised). */
internal fun fmt(format: String, vararg args: Any?): String = String.format(Locale.ROOT, format, *args)

/**
 * printf("%.<digits>f") as C prints it: the exact binary value rounded half to even, a negative zero and a tiny
 * negative number keep their minus sign; `plus` is the "+" flag.
 */
internal fun formatFixed(v: Double, digits: Int, plus: Boolean = false): String {
    if (v.isNaN()) return "nan"
    if (v.isInfinite()) return if (v < 0) "-inf" else if (plus) "+inf" else "inf"
    val negative = v < 0 || (v == 0.0 && 1.0 / v < 0)
    val body = BigDecimal(Math.abs(v)).setScale(digits, RoundingMode.HALF_EVEN).toPlainString()
    return (if (negative) "-" else if (plus) "+" else "") + body
}

enum class FrameKind(val rawValue: String) {
    STATUS("status"), KEY_ECHO("keyEcho"), CLOCK_ECHO("clockEcho"), VERSION("version"), BL_VERSION("blVersion"),
    XDIAG("xdiag"), MCLOCK("mclock"), BFT("bft"), FOLLOW("follow")
}

class Frame(val kind: FrameKind, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = other is Frame && kind == other.kind && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = kind.hashCode() * 31 + bytes.contentHashCode()
    override fun toString(): String = "Frame($kind, ${Frames.hexSpaced(bytes)})"
}

object Frames {
    const val statusLength = 19
    const val xdiagLength = 20
    const val mclockLength = 20
    /** FB 01 FA: the answer to key code 0xBD (firmware F-1.51 built with BLE_BAUD_PROBE = 1, ble/commands.s
     *  ble_follow_frame). */
    const val followLength = 3
    const val mclockNominalHz = 4_194_304          // MSI range 6, the meter's run clock (sys/msical.s)
    const val mclockBaud = 19_200                  // the meter's serial line to its Bluetooth module
    const val damagedKeep = 20                     // skipped runs kept
    const val damagedBytes = 32                    // bytes kept of one run

    val xdiagNames = listOf(
        "bytes received", "overruns (ORE)", "noise flags (NE)", "framing errors (FE)",
        "bytes discarded on the card-session clock", "rejected key / clock frames",
        "page Ld packets with a wrong CRC", "answers not queued (transmit queue full)", "battery voltage (0.01 V)",
    )

    /** Status texts of the clock measurement (FA status byte 0..7), as Frames.swift mclockStatus. */
    val mclockStatus: Map<Int, String> = mapOf(
        0 to "not measured since the meter was switched on", 1 to "measured",
        2 to "not measured (the meter was not on its RC clock)", 3 to "not measured (the crystal was already running)",
        4 to "not measured (the crystal did not start)", 5 to "not measured (no signal from the crystal on the timer)",
        6 to "measured, but more than 6 % off: not used",
        7 to "measured; the trimmed clock measured worse, the trim was taken back",
    )

    /** XOR of data[from until to], 0..255. */
    fun xor(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        var x = 0
        for (i in from until to) x = x xor data[i].u8
        return x
    }

    /** CRC-16/CCITT-FALSE (poly 0x1021, init 0xFFFF) of data[from until to], 0..65535, as the file transfer of the firmware (ble/bft.s). */
    fun crc16(data: ByteArray, from: Int = 0, to: Int = data.size, crc: Int = 0xFFFF): Int {
        var c = crc
        for (i in from until to) {
            c = c xor (data[i].u8 shl 8)
            for (k in 0 until 8) {
                c = if (c and 0x8000 != 0) ((c shl 1) xor 0x1021) and 0xFFFF else (c shl 1) and 0xFFFF
            }
        }
        return c
    }

    internal fun hexValue(c: Int): Int? = when (c) {
        in 0x30..0x39 -> c - 0x30
        in 0x41..0x46 -> c - 0x37
        else -> null
    }

    /** The byte of the two ASCII hex digits at d[i], d[i + 1], or null. */
    internal fun pair(d: ByteArray, i: Int): Int? {
        val hi = hexValue(d[i].u8) ?: return null
        val lo = hexValue(d[i + 1].u8) ?: return null
        return (hi shl 4) or lo
    }

    /** The two ASCII hex digits of v (0..255), upper case. */
    fun hex2(v: Int): ByteArray = fmt("%02X", v).toByteArray(Charsets.US_ASCII)

    /**
     * The key frame of `code` (0x01..0x08 short, 0x81..0x88 long, 0x90 version, 0x91 update mode, 0x92 bootloader
     * version, 0x93..0x95 extended diagnosis, 0x96 clock measurement, 0xA8 link 2, 0xAA.. link 2 pace): F4 and the
     * code as an ASCII hex pair twice.
     */
    fun keyFrame(code: Int): ByteArray {
        val h = hex2(code)
        return byteArrayOf(0xF4.toByte()) + h + h
    }

    val versionRequest = keyFrame(0x90)
    val updateModeRequest = keyFrame(0x91)     // restart into the two-part bootloader's update mode
    val blVersionRequest = keyFrame(0x92)      // bootloader version, answered with F7
    val xdiagOnRequest = keyFrame(0x93)
    val xdiagOffRequest = keyFrame(0x94)
    val xdiagRequest = keyFrame(0x95)
    val mclockRequest = keyFrame(0x96)
    val link2Request = keyFrame(0xA8)

    /** Heartbeat (IMP-56, F-1.26): 0xFE "still here", 0xFD switches the meter's watch off before a disconnect. */
    val heartbeatOn = byteArrayOf(0xFE.toByte())
    val heartbeatOff = byteArrayOf(0xFD.toByte())

    /** "F-1.00" from a version frame F6 c0..c4 x (the decimal point follows the third character). */
    fun versionText(f: ByteArray): String {
        val c = String(f, 1, 5, Charsets.UTF_8)
        return c.take(3) + "." + c.drop(3)
    }

    /** "B-1.00" from F7 'B' '-' d d d x, or "EEV" for EEVblog's bootloader ("B-EEV"). */
    fun blVersionText(f: ByteArray): String {
        val c = String(f, 1, 5, Charsets.UTF_8)
        return if (c == "B-EEV") "EEV" else c.take(3) + "." + c.drop(3)
    }

    /** The nine u16 values of an F9 frame, in the order of xdiagNames. */
    fun xdiagValues(f: ByteArray): List<Int> = (0 until 9).map { f[1 + 2 * it].u8 or (f[2 + 2 * it].u8 shl 8) }

    data class ClockMeasurement(
        val hz0: Long, val hz: Long, val trim: Int, val status: Int, val steps: Int, val brr: Int,
        val calRun: Int?, val calNow: Int?,
    )

    /**
     * The values of an FA frame (ck_send: FA, ck_hz0 u32, ck_hz u32, MSITRIM i8, status, measurements u16,
     * USART2_BRR u16, MSICAL at the end of the measurement, MSICAL now, 2 zero bytes, XOR).
     */
    fun mclockValues(f: ByteArray): ClockMeasurement {
        fun u32(o: Int): Long =
            f[o].u8.toLong() or (f[o + 1].u8.toLong() shl 8) or (f[o + 2].u8.toLong() shl 16) or (f[o + 3].u8.toLong() shl 24)
        fun u16(o: Int): Int = f[o].u8 or (f[o + 1].u8 shl 8)
        return ClockMeasurement(
            hz0 = u32(1), hz = u32(5), trim = f[9].toInt(), status = f[10].u8,
            steps = u16(11), brr = u16(13), calRun = f[15].u8, calNow = f[16].u8,
        )
    }

    /** The same values from page Ld STATUS 49..55. */
    fun mclockFromStatus(v: List<Int>): ClockMeasurement {
        val trim = v[4] and 0xFF
        return ClockMeasurement(
            hz0 = v[0].toLong() or (v[1].toLong() shl 16), hz = v[2].toLong() or (v[3].toLong() shl 16),
            trim = if (trim and 0x80 != 0) trim - 256 else trim, status = v[4] shr 8, steps = v[5], brr = v[6],
            calRun = null, calNow = null,
        )
    }

    /** Report lines for the clock values (companion frames.mclock_lines). */
    fun mclockLines(c: ClockMeasurement): List<String> {
        fun pct(f: Double, ref: Double): Double = (f - ref) * 100 / ref
        fun row(k: String, v: String): String = "  " + k.padEnd(24).take(24) + " " + v
        val nominal = mclockNominalHz.toDouble()
        val out = mutableListOf(row("result", mclockStatus[c.status] ?: "unknown status ${c.status}"))
        if (c.hz0 != 0L) {
            out.add(row("RC clock as found", "${c.hz0} Hz (${formatFixed(pct(c.hz0.toDouble(), nominal), 3, plus = true)} % from $mclockNominalHz)"))
        }
        val used = (c.status == 1 || c.status == 7) && c.hz != 0L
        if (used) {
            out.add(row("RC clock in use", "${c.hz} Hz (${formatFixed(pct(c.hz.toDouble(), nominal), 3, plus = true)} %), trim ${c.trim}, ${c.steps} measurements"))
        }
        val clk = if (used) c.hz else c.hz0
        if (c.brr != 0 && clk != 0L) {
            val bd = clk.toDouble() / c.brr.toDouble()
            out.add(row("Bluetooth serial baud", "${formatFixed(bd, 0)} (BRR ${c.brr}; ${formatFixed(pct(bd, mclockBaud.toDouble()), 2, plus = true)} % from $mclockBaud)"))
        } else if (c.brr != 0) {
            out.add(row("Bluetooth serial baud", "BRR ${c.brr} (clock not measured)"))
        }
        val run = c.calRun
        val now = c.calNow
        if (run != null && now != null) {
            out.add(row("MSICAL", fmt("0x%02X after the measurement, 0x%02X now%s", run, now, if (run == now) "" else " (changed since)")))
        }
        return out
    }

    /** "F2 0A 00": the bytes as hex pairs separated by spaces. */
    fun hexSpaced(d: ByteArray): String = d.joinToString(" ") { fmt("%02X", it.u8) }
}

/** feed(chunk) -> every complete, checked frame in the stream so far (companion frames.Reassembler). */
class Reassembler {
    var buffer: ByteArray = ByteArray(0)
        private set
    var dropped = 0                                      // bytes skipped while resynchronising
        private set

    /** (length, first bytes) of the skipped runs; shared across connections when the caller passes the same store. */
    var pieces: MutableList<Pair<Int, ByteArray>> = mutableListOf()
    private val run = ArrayList<Byte>()
    private var runLength = 0

    fun feed(chunk: ByteArray): List<Frame> {
        buffer += chunk
        val out = ArrayList<Frame>()
        var start = 0
        while (start < buffer.size) {
            when (val got = take(buffer, start)) {
                Take.Wait -> {
                    buffer = buffer.copyOfRange(start, buffer.size)
                    return out
                }
                Take.None -> {
                    if (run.size < Frames.damagedBytes) run.add(buffer[start])
                    runLength += 1
                    dropped += 1
                    start += 1
                }
                is Take.Found -> {
                    endRun()
                    out.add(Frame(got.kind, buffer.copyOfRange(start, start + got.n)))
                    start += got.n
                }
            }
        }
        buffer = ByteArray(0)
        return out
    }

    private fun endRun() {
        if (runLength > 0) {
            pieces.add(Pair(runLength, run.toByteArray()))
            if (pieces.size > Frames.damagedKeep) pieces.subList(0, pieces.size - Frames.damagedKeep).clear()
        }
        run.clear()
        runLength = 0
    }

    /** The last runs of bytes skipped, oldest first, the run in progress last. */
    fun damaged(): List<Pair<Int, ByteArray>> {
        val out = pieces.toMutableList()
        if (runLength > 0) out.add(Pair(runLength, run.toByteArray()))
        return out.takeLast(Frames.damagedKeep)
    }

    private sealed interface Take {
        object Wait : Take
        object None : Take
        class Found(val kind: FrameKind, val n: Int) : Take
    }

    /** What the bytes of b from index `start` are: a whole checked frame, the start of one still to come, or not a frame. */
    private fun take(b: ByteArray, start: Int): Take {
        val s = b[start].u8
        val n = b.size - start
        fun fixed(len: Int, kind: FrameKind, ok: () -> Boolean): Take =
            if (n < len) Take.Wait else if (ok()) Take.Found(kind, len) else Take.None
        return when (s) {
            0xF2 -> fixed(19, FrameKind.STATUS) { Frames.xor(b, start, start + 19) == 0 }
            0xF6, 0xF7 -> fixed(7, if (s == 0xF6) FrameKind.VERSION else FrameKind.BL_VERSION) {
                Frames.xor(b, start, start + 7) == 0 && (1 until 6).all { b[start + it].u8 >= 0x20 && b[start + it].u8 < 0x7F }
            }
            0xF9 -> fixed(Frames.xdiagLength, FrameKind.XDIAG) { Frames.xor(b, start, start + Frames.xdiagLength) == 0 }
            0xFA -> fixed(Frames.mclockLength, FrameKind.MCLOCK) { Frames.xor(b, start, start + Frames.mclockLength) == 0 }
            0xFB -> fixed(Frames.followLength, FrameKind.FOLLOW) {
                b[start + 1].u8 == 0x01 && Frames.xor(b, start, start + Frames.followLength) == 0
            }
            0xF4 -> fixed(5, FrameKind.KEY_ECHO) {
                val p1 = Frames.pair(b, start + 1)
                val p2 = Frames.pair(b, start + 3)
                p1 != null && p2 != null && p1 == p2
            }
            0xF8 -> fixed(15, FrameKind.CLOCK_ECHO) {
                val v = ByteArray(7)
                var ok = true
                var k = 0
                for (i in 1 until 15 step 2) {
                    val p = Frames.pair(b, start + i)
                    if (p == null) { ok = false; break }
                    v[k++] = p.toByte()
                }
                ok && v[6].u8 == Frames.xor(v, 0, 6)
            }
            0xB5 -> {
                if (n < 2) return Take.Wait
                if (b[start + 1].u8 != 0x5B) return Take.None
                if (n < 6) return Take.Wait
                val len = 8 + b[start + 5].u8
                if (n < len) return Take.Wait
                val crc = Frames.crc16(b, start + 2, start + len - 2)
                if (crc == (b[start + len - 2].u8 or (b[start + len - 1].u8 shl 8))) Take.Found(FrameKind.BFT, len) else Take.None
            }
            else -> Take.None
        }
    }
}
