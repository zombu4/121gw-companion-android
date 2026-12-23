package io.github.zombu4.meter121.kit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Our BLE112 module firmware's version, read from the end of its state (ble-module src/att.c load_state); the same
 *  cases as the companion's tests/test_module_version.py. */
class ModuleVersionTests {
    private val counters = ByteArray(2 * 12)
    private fun head(f: Int) = byteArrayOf(f.toByte(), 0, 0x13, 15, 0x18, 0, 1, 12)

    @Test fun format2() = assertEquals("M-1.00", BluetoothModule.moduleVersion(head(2) + counters + "M-1.00".toByteArray()))

    @Test fun format1HasNone() = assertEquals("", BluetoothModule.moduleVersion(head(1) + counters))

    @Test fun shortOrUnknown() {
        assertNull(BluetoothModule.moduleVersion(ByteArray(0)))
        assertNull(BluetoothModule.moduleVersion(byteArrayOf(2, 0, 0, 0, 0, 0, 1, 12) + counters + "M-1".toByteArray()))
        assertNull(BluetoothModule.moduleVersion(byteArrayOf(3) + ByteArray(40)))
    }

    @Test fun shownOnlyForOurModule() {
        assertEquals("BLE112 (old revision) with our module firmware, M-1.00", BluetoothModule.OWN.text("M-1.00"))
        assertEquals("BLE112 (old revision) with our module firmware, before M-1.00", BluetoothModule.OWN.text(""))
        assertEquals(BluetoothModule.OWN.text, BluetoothModule.OWN.text(null))
        assertEquals(BluetoothModule.OLD.text, BluetoothModule.OLD.text("M-1.00"))
    }
}
