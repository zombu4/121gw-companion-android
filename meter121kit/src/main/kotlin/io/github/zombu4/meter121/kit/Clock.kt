// Time for the meter's clock: the SNTP packet (RFC 4330) and the meter's set-clock frame.  Port of Clock.swift of the
// iPhone app's Meter121Kit (companion clock.py), plus the small Date helpers the Swift code gets from Foundation.
//
// The meter's clock chip keeps local time without a time zone, so the frame carries the phone's local time at the
// moment of sending.  Set-clock frame (analysis/ble_packet.md 6): F8 followed by seven pairs of ASCII hex digits
// v0..v6: year 0..99, month, day, hour 0..23, minute, second as plain numbers, v6 = XOR of v0..v5.  The fast
// firmware applies every valid frame (IMP-31) and echoes it.
// The UDP exchange itself is in the app; this file has the pure parts.

package io.github.zombu4.meter121.kit

import java.time.Instant
import java.time.ZoneId
import kotlin.math.floor
import kotlin.math.roundToLong

// MARK: Date helpers (Foundation's Date arithmetic on java.time.Instant; seconds are Double as in Swift)

/** The Instant `s` seconds after this one (Date.addingTimeInterval). */
fun Instant.addingTimeInterval(s: Double): Instant = plusNanos((s * 1e9).roundToLong())

/** Seconds from `other` to this instant (Date.timeIntervalSince). */
fun Instant.timeIntervalSince(other: Instant): Double =
    (epochSecond - other.epochSecond).toDouble() + (nano - other.nano) / 1e9

/** Seconds since 1970 as a Double (Date.timeIntervalSince1970). */
val Instant.timeIntervalSince1970: Double get() = epochSecond.toDouble() + nano / 1e9

/** The Instant at `s` seconds since 1970 (Date(timeIntervalSince1970:)). */
fun instantOfEpochSeconds(s: Double): Instant {
    val whole = floor(s)
    return Instant.ofEpochSecond(whole.toLong(), ((s - whole) * 1e9).roundToLong())
}

object MeterClock {
    const val defaultServer = "pool.ntp.org"
    internal const val ntpEpoch: Double = 2_208_988_800.0            // seconds from 1900-01-01 to 1970-01-01

    /** The set-clock frame for the local time of `date` in `timeZone`. */
    fun clockFrame(date: Instant, timeZone: ZoneId = ZoneId.systemDefault()): ByteArray {
        val z = date.atZone(timeZone)
        val v = bytesOf(z.year % 100, z.monthValue, z.dayOfMonth, z.hour, z.minute, z.second)
        val x = Frames.xor(v)
        var out = byteArrayOf(0xF8.toByte())
        for (b in v) out += Frames.hex2(b.u8)
        return out + Frames.hex2(x)
    }

    /** A 48-byte SNTP client request carrying `t1` (unix seconds) as its transmit timestamp. */
    fun ntpRequest(t1: Double): ByteArray {
        val req = ByteArray(48)
        req[0] = ((0 shl 6) or (4 shl 3) or 3).toByte()                // leap 0, version 4, mode 3 (client)
        put(req, 40, t1)
        return req
    }

    data class NTPResult(
        val offset: Double,                                             // server - local clock, s
        val delay: Double,                                              // round trip, s
    )

    sealed class NTPError(message: String) : Exception(message) {
        object Short : NTPError("NTP answer shorter than 48 bytes")
        class Unusable(val mode: Int, val stratum: Int) : NTPError("NTP answer unusable (mode $mode, stratum $stratum)") {
            override fun equals(other: Any?): Boolean = other is Unusable && other.mode == mode && other.stratum == stratum
            override fun hashCode(): Int = mode * 31 + stratum
        }
    }

    /** Offset and round trip from the answer, t1 = local send time, t4 = local receive time (unix seconds). */
    @Throws(NTPError::class)
    fun ntpParse(data: ByteArray, t1: Double, t4: Double): NTPResult {
        if (data.size < 48) throw NTPError.Short
        val mode = data[0].u8 and 7
        val stratum = data[1].u8
        if (!(mode == 4 && stratum != 0 && stratum <= 15)) throw NTPError.Unusable(mode, stratum)
        val t2 = get(data, 32)
        val t3 = get(data, 40)
        return NTPResult(offset = ((t2 - t1) + (t3 - t4)) / 2, delay = (t4 - t1) - (t3 - t2))
    }

    internal fun put(b: ByteArray, o: Int, t: Double) {
        val s = (floor(t).toLong() + ntpEpoch.toLong()) and 0xFFFF_FFFFL
        val f = ((t - floor(t)) * 4_294_967_296.0).toLong() and 0xFFFF_FFFFL
        for (i in 0 until 4) {
            b[o + i] = ((s shr (24 - 8 * i)) and 0xFF).toByte()
            b[o + 4 + i] = ((f shr (24 - 8 * i)) and 0xFF).toByte()
        }
    }

    internal fun get(b: ByteArray, o: Int): Double {
        fun u32(o: Int): Long = (0 until 4).fold(0L) { acc, i -> (acc shl 8) or b[o + i].u8.toLong() }
        return u32(o).toDouble() - ntpEpoch + u32(o + 4).toDouble() / 4_294_967_296.0
    }
}
