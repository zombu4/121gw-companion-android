// Port of ApiTests.swift.  The meter API of firmware F-1.33 (ble/bfapi.s): the WHERE answer and the reasons SHOW is
// refused.
package io.github.zombu4.meter121.kit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApiTests {
    private fun w(vararg b: Int) = MeterWhere.of(ByteArray(b.size) { b[it].toByte() })

    @Test fun whereDecoded() {
        val x = w(2, 0, 48, 0, 0)
        assertEquals(MeterWhere(2, 0, 48, 0, 0), x)
        assertEquals(false, x?.onLd)
        assertNull(x?.refusal)
        assertNull(w(2, 0, 48, 0))
    }

    @Test fun pageLdFlag() {
        assertEquals(true, w(2, 0, 39, 0, 1)?.onLd)
    }

    @Test fun refusals() {
        assertEquals("it is logging", w(2, 0, 0, 0, 1 shl 1)?.refusal)
        assertEquals("it shows the MEM view", w(2, 0, 0, 0, 1 shl 2)?.refusal)
        assertEquals("it is in calibration mode", w(2, 0, 0, 0, (1 shl 3) or (1 shl 1))?.refusal)
        assertEquals("it was just switched on (wait 2 s)", w(2, 0, 0, 0, 1 shl 5)?.refusal)
        assertEquals("it restarts for an install", w(2, 0, 0, 0, 1 shl 6)?.refusal)
        assertEquals("a SETUP page is being changed on it", w(2, 0, 22, 1, 0)?.refusal)
        assertNull(w(2, 0, 0, 0, 1 shl 4)?.refusal)                 // MIN/MAX on: SHOW is taken
    }

    @Test fun stallsInTheDiagnosisText() {
        val v = listOf(0, 0, 0, 0, 0, 0, 0)
        assertTrue(TransferDiagnosis.explain(v, 2).endsWith("; 2 read stall(s) ended with CMD12 and the sector read again"))
        assertFalse(TransferDiagnosis.explain(v).contains("read stall"))
        assertTrue(TransferDiagnosis.explain(listOf(0, 0, 0, 0x0401, 0, 0, 0)).contains("last read: card did not return to the transfer state after the CMD12 of a stall"))   // F-1.40
        assertTrue(Version(1, 3, 9).has(Feature.READ_STALL))
        assertFalse(Version(1, 3, 8).has(Feature.READ_STALL))
    }

    @Test fun featureVersion() {
        assertTrue(Version(1, 3, 3).has(Feature.METER_API))
        assertFalse(Version(1, 3, 2).has(Feature.METER_API))
    }
}
