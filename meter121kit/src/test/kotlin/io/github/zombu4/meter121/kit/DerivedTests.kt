// Port of DerivedTests.swift, in the spirit of the companion's tests/test_derived.py.
package io.github.zombu4.meter121.kit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DerivedTests {
    private fun reading(mode: Int, range: Int, value: Int, rel: Boolean = false, neg: Boolean = false, clamp: Int = 0): Reading {
        val f = ByteArray(19)
        f[0] = 0xF2.toByte(); f[5] = mode.toByte(); f[6] = (range or (if (neg) 0x40 else 0)).toByte()
        f[7] = ((value shr 8) and 0xFF).toByte(); f[8] = (value and 0xFF).toByte(); f[13] = ((clamp shl 5) or 0x10).toByte()
        f[16] = (if (rel) 0x10 else 0).toByte()
        f[18] = Frames.xor(f, 0, 18).toByte()
        return Display.decode(f)
    }

    @Test
    fun testPt100AtKnownPoints() {
        assertEquals(0.0, Derived.ptTemperature(100.0, 100.0)!!, 1e-9)
        assertEquals(100.0, Derived.ptTemperature(138.5055, 100.0)!!, 1e-3)
        assertEquals(-200.0, Derived.ptTemperature(18.52008, 100.0)!!, 1e-3)
        assertNull(Derived.ptTemperature(10.0, 100.0))
    }

    @Test
    fun testRelReferenceVoidWhenTheClampRatioChanges() {
        val d = Derived()
        d.feed(reading(mode = 1, range = 0, value = 2500, clamp = 2))              // 0.25 V at 10 mV/A: 25 A
        d.feed(reading(mode = 1, range = 0, value = 250, rel = true, clamp = 2))    // +2.5 A
        assertEquals(10.0, d.values().relPct!!, 1e-9)
        d.feed(reading(mode = 1, range = 0, value = 250, rel = true, clamp = 1))    // CLP 1 mV/A with REL on
        assertNull(d.values().relPct)
    }

    @Test
    fun testRelPercentFromTheReadingBeforeREL() {
        val d = Derived()
        d.feed(reading(mode = 1, range = 0, value = 20000))          // 2.0000 V
        d.feed(reading(mode = 1, range = 0, value = 1000, rel = true)) // +0.1 V difference
        assertEquals(5.0, d.values().relPct!!, 1e-9)
        val cold = Derived()
        cold.feed(reading(mode = 1, range = 0, value = 1000, rel = true))
        assertNull(cold.values().relPct)
    }

    @Test
    fun testLoopAndLimit() {
        val d = Derived()
        d.feed(reading(mode = 19, range = 1, value = 12000))         // DCmA 12.000 mA
        assertEquals(50.0, d.values().loopPct!!, 1e-9)
        d.options.limit = Limit(lo = 11.5, hi = 12.0, unit = "mA")
        assertEquals("PASS", d.values().verdict)
        d.options.limit = Limit(lo = 0.0125, hi = null, unit = "A")
        assertEquals("LO", d.values().verdict)
        d.options.limit = Limit(lo = 1.0, hi = 2.0, unit = "V")
        assertNull(d.values().verdict)
    }
}
