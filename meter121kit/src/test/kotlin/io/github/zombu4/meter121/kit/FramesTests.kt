// Port of FramesTests.swift (frames, key frames, clock frame, SNTP, versions, status-frame decoding, session statistics
// and CSV rows).
package io.github.zombu4.meter121.kit

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A B5 5B answer frame of type `typ` (layout of the firmware's ble/bft.s: B5 5B type seq_lo seq_hi n payload crc). */
fun bftFrame(typ: Int, seq: Int, payload: ByteArray): ByteArray {
    val body = bytesOf(typ, seq and 0xFF, seq shr 8, payload.size) + payload
    val crc = Frames.crc16(body)
    return bytesOf(0xB5, 0x5B) + body + bytesOf(crc and 0xFF, crc shr 8)
}

class FramesTests {
    @Test
    fun testCRC16CCITTFalseCheckValue() {
        assertEquals(0x29B1, Frames.crc16("123456789".toByteArray()))
    }

    @Test
    fun testKeyFrames() {
        assertContentEquals(bytesOf(0xF4) + "9090".toByteArray(), Frames.versionRequest)
        assertContentEquals(bytesOf(0xF4) + "0303".toByteArray(), MeterKey.REL.frame())
        assertContentEquals(bytesOf(0xF4) + "8787".toByteArray(), MeterKey.MEM.frame(long = true))
        assertEquals(MeterKey.MINMAX, MeterKey.fromName("min/max"))
    }

    @Test
    fun testEveryFrameKindSplitAtEveryByte() {
        val status = L2Fixture.f2(1234, 12)
        val version: ByteArray = run {
            val f = bytesOf(0xF6) + "F-133".toByteArray()
            val six = f.copyOfRange(0, 6)
            six + bytesOf(Frames.xor(six))
        }
        val clock = MeterClock.clockFrame(instantOfEpochSeconds(1_762_900_000.0), ZoneId.of("UTC"))
        val bft = bftFrame(0x82, 0x1234, bytesOf(0xF2, 0xF4, 0xB5, 0x5B, 0x82, 0x00))
        val stream = status + Frames.versionRequest + version + clock + bft
        for (k in 1 until stream.size) {
            val r = Reassembler()
            val got = r.feed(stream.copyOfRange(0, k)) + r.feed(stream.copyOfRange(k, stream.size))
            assertEquals(
                listOf(FrameKind.STATUS, FrameKind.KEY_ECHO, FrameKind.VERSION, FrameKind.CLOCK_ECHO, FrameKind.BFT),
                got.map { it.kind }, "split at $k",
            )
            assertEquals(0, r.dropped)
        }
        assertEquals("F-1.33", Frames.versionText(version))
    }

    @Test
    fun testDamagedFrameIsSkippedAndTheNextFound() {
        val a = bftFrame(0x82, 1, "abc".toByteArray())
        val b = bftFrame(0x82, 3, "xyz".toByteArray())
        val bad = bftFrame(0x82, 2, "mid".toByteArray())
        bad[8] = (bad[8].u8 xor 0x55).toByte()
        val r = Reassembler()
        val out = ArrayList<Frame>()
        val s = a + bad + b + bytesOf(0, 1)
        for (i in 0 until s.size step 5) out += r.feed(s.copyOfRange(i, minOf(i + 5, s.size)))
        assertEquals(listOf(a.toList(), b.toList()), out.map { it.bytes.toList() })
        assertTrue(r.dropped > 0)
        assertTrue(r.damaged().isNotEmpty())
    }

    @Test
    fun testClockFrame() {
        // 2025-11-11 22:26:40 UTC
        val f = MeterClock.clockFrame(instantOfEpochSeconds(1_762_900_000.0), ZoneId.of("UTC"))
        val v = bytesOf(25, 11, 11, 22, 26, 40)
        assertContentEquals(
            bytesOf(0xF8) + fmt("%02X%02X%02X%02X%02X%02X%02X", 25, 11, 11, 22, 26, 40, Frames.xor(v)).toByteArray(),
            f,
        )
    }

    @Test
    fun testNTPRoundTrip() {
        val answer = MeterClock.ntpRequest(1000.25)
        answer[0] = 0x24
        answer[1] = 2
        MeterClock.put(answer, 32, 1010.5)
        MeterClock.put(answer, 40, 1010.75)
        val r = MeterClock.ntpParse(answer, 1000.25, 1001.0)
        assertEquals(10.0, r.offset, 1e-6)
        assertEquals(0.5, r.delay, 1e-6)
    }

    @Test
    fun testVersions() {
        assertEquals(Version(1, 3, 3), Version.fromMeterText("F-1.33"))
        assertEquals(Version(1, 1, 5), Version.fromMeterText("B-1.15", prefix = 'B'))
        assertNull(Version.fromMeterText("v2.05"))
        assertEquals(Version(1, 1, 5), Version.fromTag("bl-v1.1.5", "bl-v"))
        assertEquals(Version(1, 3, 14), Version.fromTag("companion-v1.3.14", "companion-v"))
        assertTrue(Version(1, 3, 1).has(Feature.LINK2))
        assertFalse(Version(1, 3, 0).has(Feature.LINK2))
    }
}

class DisplayTests {
    fun frame(
        mode: Int, range: Int, value: Int, neg: Boolean = false, ovl: Boolean = false, r6: Int = 0,
        sub: IntArray = intArrayOf(0, 0, 0, 0), s13: Int = 0x10, s14: Int = 0, sym: IntArray = intArrayOf(0, 0, 0),
    ): ByteArray {
        val f = ByteArray(19)
        f[0] = 0xF2.toByte()
        f[5] = (mode or (((value shr 16) and 3) shl 6)).toByte()
        f[6] = (range or (if (ovl) 0x80 else 0) or (if (neg) 0x40 else 0) or r6).toByte()
        f[7] = ((value shr 8) and 0xFF).toByte()
        f[8] = (value and 0xFF).toByte()
        f[9] = sub[0].toByte(); f[10] = sub[1].toByte(); f[11] = sub[2].toByte(); f[12] = sub[3].toByte()
        f[13] = s13.toByte(); f[14] = s14.toByte()
        f[15] = sym[0].toByte(); f[16] = sym[1].toByte(); f[17] = sym[2].toByte()
        f[18] = Frames.xor(f, 0, 18).toByte()
        return f
    }

    @Test
    fun testVoltsDecimalPointFromTheRange() {
        val r = Display.decode(frame(mode = 1, range = 0, value = 12345, neg = true))
        assertEquals("-1.2345", r.text); assertEquals("V", r.unit); assertEquals(-1.2345, r.value)
        assertEquals("230.1", Display.decode(frame(mode = 1, range = 3, value = 2301)).text)
    }

    @Test
    fun testOhmsAndCapacitancePrefixes() {
        val r = Display.decode(frame(mode = 9, range = 4, value = 47012))
        assertEquals("470.12", r.text); assertEquals("kΩ", r.unit)
        assertEquals("12", Display.decode(frame(mode = 12, range = 5, value = 12)).text)
        assertEquals("µF", Display.decode(frame(mode = 12, range = 5, value = 12)).unit)
    }

    @Test
    fun testEighteenBitMagnitudeThroughREL() {
        val r = Display.decode(frame(mode = 3, range = 0, value = 123456))
        assertEquals("123.45", r.text); assertEquals(2, r.dp)
    }

    @Test
    fun testOverloadAndUnknownRange() {
        val o = Display.decode(frame(mode = 9, range = 6, value = 0, ovl = true))
        assertTrue(o.overload); assertNull(o.value); assertEquals("OFL", o.text); assertEquals("MΩ", o.unit)
        val u = Display.decode(frame(mode = 3, range = 5, value = 1))
        assertEquals("-----", u.text); assertNull(u.value)
    }

    @Test
    fun testTemperatureUnitFromTheRangeByte() {
        val r = Display.decode(frame(mode = 5, range = 0, value = 235, r6 = 0x20))
        assertEquals("23.5", r.text); assertEquals("°C", r.unit)
    }

    @Test
    fun testSubDisplays() {
        val freq = Display.decode(frame(mode = 2, range = 1, value = 0, sub = intArrayOf(6, 0x22, 0x00, 0x7B)))
        assertEquals(listOf("freq", "1.23", "kHz"), listOf(freq.subLabel, freq.subText, freq.subUnit))
        val temp = Display.decode(frame(mode = 1, range = 0, value = 0, sub = intArrayOf(100, 0x40, 0x00, 0x2D)))
        assertEquals(listOf("-4.5", "°C"), listOf(temp.subText, temp.subUnit))
        val beep = Display.decode(frame(mode = 10, range = 0, value = 0, sub = intArrayOf(0xBB, 0, 0, 42)))
        assertEquals(listOf("threshold", "UP 42", "Ω"), listOf(beep.subLabel, beep.subText, beep.subUnit))
        val time = Display.decode(frame(mode = 1, range = 0, value = 0, sub = intArrayOf(140, 0, 9, 5)))
        assertEquals("09:05", time.subText)
    }

    @Test
    fun testSymbolsAndBar() {
        val r = Display.decode(frame(mode = 1, range = 0, value = 0, s13 = 0x06, s14 = 40, sym = intArrayOf(0x34, 0x12, 0x18)))
        assertEquals(listOf("AC", "AUTO", "PEAK", "REL", "MIN", "HOLD", "MEM"), r.symbols)
        assertEquals(Bargraph(shown = true, lit = 26, negative = true, label = "500"), r.bar)
        assertFalse(Display.decode(frame(mode = 1, range = 0, value = 0)).bar.shown)
    }
}

class SessionTests {
    @Test
    fun testStatsRestartOnScaleChange() {
        val s = Session()
        val f = { v: Int, rng: Int ->
            val b = ByteArray(19)
            b[0] = 0xF2.toByte(); b[5] = 1; b[6] = rng.toByte(); b[7] = (v shr 8).toByte(); b[8] = (v and 0xFF).toByte(); b[13] = 0x10
            b[18] = Frames.xor(b, 0, 18).toByte()
            Display.decode(b)
        }
        for (v in listOf(10000, 20000, 30000)) s.add(f(v, 0))
        assertEquals(3, s.stats.n); assertEquals(2.0, s.stats.mean!!, 1e-12); assertEquals(1.0, s.stats.sd!!, 1e-12)
        s.add(f(5000, 1))
        assertEquals(1, s.stats.n); assertEquals(5.0, s.stats.min)
        assertEquals(listOf(5.0), s.trendInScale().mapNotNull { it.value })
    }

    @Test
    fun testCSVRow() {
        val b = ByteArray(19)
        b[0] = 0xF2.toByte(); b[5] = 1; b[7] = 0x30; b[8] = 0x39; b[13] = 0x10
        b[18] = Frames.xor(b, 0, 18).toByte()
        val r = Display.decode(b, at = instantOfEpochSeconds(1_762_900_000.25))
        val utc = ZoneId.of("UTC")
        assertEquals("2025-11-11 22:26:40.250,DCV,1.2345,V,1.2345,,,\r\n", Session.csvRow(r, CSVFormat.COMMA, utc))
        assertEquals("2025-11-11 22:26:40,250;DCV;1,2345;V;1,2345;;;\r\n", Session.csvRow(r, CSVFormat.SEMICOLON, utc))
        assertEquals("121GW_2025-11-11_22-26-40.csv", Session.recordingName(r.t, utc))
    }
}
