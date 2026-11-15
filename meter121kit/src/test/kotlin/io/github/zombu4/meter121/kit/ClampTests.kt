// Port of ClampTests.swift.  Current clamp (firmware F-1.35, GitHub issue 39): byte [13] bits 7..5 of the status frame
// carry the ratio code; the app shows amps with the point moved, mA when more than four places would follow the point,
// OFL when the current does not fit the five digits; the settings row CLP is bits 7..5 of the setting id 0x020, listed
// for F-1.35 and newer.
package io.github.zombu4.meter121.kit

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClampTests {
    private fun frame(mode: Int, rng: Int, mag: Int, clamp: Int = 0, neg: Boolean = false, ovl: Boolean = false): ByteArray {
        val f = ByteArray(19)
        f[0] = 0xF2.toByte()
        f[5] = (mode or (((mag shr 16) and 3) shl 6)).toByte()
        f[6] = (rng or (if (neg) 0x40 else 0) or (if (ovl) 0x80 else 0)).toByte()
        f[7] = ((mag shr 8) and 0xFF).toByte()
        f[8] = (mag and 0xFF).toByte()
        f[13] = ((clamp shl 5) or 0x10).toByte()
        f[18] = Frames.xor(f, 0, 18).toByte()
        return f
    }

    private fun shown(mode: Int, rng: Int, mag: Int, clamp: Int, neg: Boolean = false): Triple<String, String, Double?> {
        val r = Display.decode(frame(mode, rng, mag, clamp = clamp, neg = neg))
        return Triple(r.text, r.unit, r.value)
    }

    private fun check(got: Triple<String, String, Double?>, text: String, unit: String, value: Double?) {
        assertEquals(text, got.first)
        assertEquals(unit, got.second)
        if (value != null) assertEquals(value, got.third!!, 1e-9) else assertNull(got.third)
    }

    @Test
    fun testOffIsVolts() {
        check(shown(1, 0, 2534, 0), "0.2534", "V", 0.2534)
        check(shown(3, 1, 25340, 0), "253.40", "mV", 253.4)
    }

    @Test
    fun testDCVEveryRatio() {
        check(shown(1, 0, 2534, 1), "253.4", "A", 253.4)
        check(shown(1, 0, 2534, 2), "25.34", "A", 25.34)
        check(shown(1, 0, 2534, 3), "2.534", "A", 2.534)
        check(shown(1, 0, 2534, 4), "0.2534", "A", 0.2534)
    }

    @Test
    fun testMilliVoltRangesAndMilliamps() {
        check(shown(3, 1, 25340, 1), "253.40", "A", 253.4)
        check(shown(3, 1, 25340, 2), "25.340", "A", 25.34)
        check(shown(3, 1, 25340, 3), "2.5340", "A", 2.534)
        check(shown(3, 1, 25340, 4), "253.40", "mA", 253.4)
        check(shown(3, 0, 50000, 3), "500.00", "mA", 500.0)
        check(shown(2, 0, 12345, 2), "123.45", "A", 123.45)            // 1.2345 V at 10 mV/A
        check(shown(4, 0, 12345, 4), "12.345", "mA", 12.345)
    }

    @Test
    fun testTooLargeShowsOFL() {
        val r = Display.decode(frame(1, 3, 2300, clamp = 1))
        assertEquals("OFL", r.text)
        assertEquals("A", r.unit)
        assertNull(r.value)
        assertTrue(r.overload)
        check(shown(1, 2, 2300, 2), "2300", "A", 2300.0)
        assertEquals("OFL", Display.decode(frame(1, 3, 2300, clamp = 2)).text)
    }

    @Test
    fun testSignOverloadOtherModesAndBadCodes() {
        check(shown(1, 0, 2534, 2, neg = true), "-25.34", "A", -25.34)
        val o = Display.decode(frame(1, 0, 0, clamp = 2, ovl = true))
        assertEquals("OFL", o.text)
        assertEquals("A", o.unit)
        check(shown(19, 0, 12345, 2), "1.2345", "mA", 1.2345)             // DCmA unchanged
        check(shown(1, 0, 2534, 5), "0.2534", "V", 0.2534)                // codes 5..7: off
        check(shown(1, 0, 2534, 7), "0.2534", "V", 0.2534)
    }

    @Test
    fun testRelPast99999MovesThePointFirst() {
        check(shown(3, 0, 106000, 3), "1.0600", "A", 1.06)            // DCmV range 0 at 100 mV/A
        assertEquals("OFL", Display.decode(frame(1, 1, 106000, clamp = 1)).text)   // 106000 A
        val r = Display.decode(frame(1, 1, 123456, clamp = 1))
        assertEquals("OFL", r.text)
        assertNull(r.value)
    }

    @Test
    fun testAnotherRatioIsAnotherStatisticsKey() {
        val a = Display.decode(frame(1, 0, 2534, clamp = 1))
        val b = Display.decode(frame(1, 0, 2534, clamp = 2))
        assertEquals(listOf("A", "A"), listOf(a.unit, b.unit))
        assertNotEquals(a.scaleKey, b.scaleKey)
    }

    @Test
    fun testSettingsRow() {
        val s = MeterSettings.table.first { it.id == 0x520 }
        assertEquals("CLP", s.code)
        assertEquals(0x020, s.wire)
        assertEquals(5, s.shift)
        assertEquals(7, s.mask)
        assertEquals(4, s.max)
        assertEquals(listOf("off", "1 mV/A", "10 mV/A", "100 mV/A", "1 V/A"), s.choices!!)
        assertTrue(Version(1, 3, 5).has(Feature.CLAMP))
        assertFalse(Version(1, 3, 4).has(Feature.CLAMP))
    }
}
