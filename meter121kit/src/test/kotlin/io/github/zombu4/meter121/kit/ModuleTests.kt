package io.github.zombu4.meter121.kit

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure logic of the Module page and the FB frame; the same cases as the Settings, Files and FollowFrame tests of
 *  the companion's tests/test_module_page.py. */
class ModuleTests {
    /** A settings record as ble-module src/flash.c set_store writes it. */
    private fun record(number: Int, baud: Int, power: Int = 15, name: String = "121GW", torn: Boolean = false): ByteArray {
        val r = bytesOf(24, 1, number and 0xFF, number shr 8, power, baud, name.length) +
            name.toByteArray().copyOf(18) + ByteArray(3)
        val c = Module.crc16(r) xor (if (torn) 0x0101 else 0)
        return r + bytesOf(c and 0xFF, c shr 8, 0, 0, 0x5A, 0xA5, 0xC3, 0x3C)
    }

    private fun image(vararg records: Pair<Int, ByteArray>, p63: Int = 0xFF): ByteArray {
        val f = ByteArray(Module.flashSize)
        f.fill(0xFF.toByte(), Module.page62, Module.flashSize)
        for ((slot, rec) in records) rec.copyInto(f, Module.page62 + slot * Module.recordSize)
        f.fill(p63.toByte(), Module.page63, Module.flashSize)
        return f
    }

    @Test fun crcCheckValue() = assertEquals(0x29B1, Module.crc16("123456789".toByteArray()))

    @Test fun encodeDecode() {
        assertContentEquals(bytesOf(15, 1) + "121GW".toByteArray(), Module.encodeSettings(15, 115200, "121GW"))
        assertContentEquals(bytesOf(0xFF, 0) + "A".toByteArray(), Module.encodeSettings(Module.powerAuto, 19200, "A"))
        assertEquals(
            Module.Settings(Module.powerAuto, 115200, "Bench"), Module.decodeSettings(bytesOf(0xFF, 1) + "Bench".toByteArray()),
        )
    }

    @Test fun refusedValues() {
        val bad = listOf(
            Triple(16, 19200, "x"), Triple(3, 57600, "x"), Triple(3, 19200, ""), Triple(3, 19200, "x".repeat(19)),
            Triple(3, 19200, "caf\u00e9"), Triple(3, 19200, "a\nb"),
        )
        for ((power, speed, name) in bad) {
            assertFailsWith<ModuleError>("$power $speed $name") { Module.encodeSettings(power, speed, name) }
        }
        for (raw in listOf(ByteArray(0), bytesOf(3, 2, 0x78), bytesOf(16, 0, 0x78), bytesOf(3, 0))) {
            assertFailsWith<ModuleError> { Module.decodeSettings(raw) }
        }
    }

    @Test fun settingsRefused() = assertEquals(
        "the module refused the settings (refused with ATT error 0x80); its codes: 0x0D the settings have a wrong length, " +
            "0x80 a value is out of its range",
        Module.settingsRefused("refused with ATT error 0x80"),
    )

    @Test fun state() {
        val raw = bytesOf(2, 1, 0x13, 15, 103 - 60, 0, 1, 12, 5, 0) + ByteArray(22) + "M-1.00".toByteArray()
        val s = Module.parseState(raw)
        assertEquals(115200, s.speed)
        assertEquals(-60, s.rssi)
        assertEquals("ended by the phone or computer", s.endText)
        assertEquals("M-1.00", s.version)
        assertEquals(Module.Counter("waits that ran out", 5), s.counters[0])
        assertNull(Module.parseState(bytesOf(2, 0, 0, 15, 0x80, 0, 0, 0) + "M-1.00".toByteArray()).rssi)
        assertFailsWith<ModuleError> { Module.parseState(bytesOf(1, 0, 0, 0, 0, 0, 0, 0)) }
    }

    @Test fun records() {
        assertEquals(1, Module.recordGood(record(1, 0)))
        assertEquals(2, Module.recordGood(record(1, 1)))
        assertEquals(0, Module.recordGood(record(1, 1, torn = true)))
        assertEquals(0, Module.recordGood(record(1, 1, power = 16)))
    }

    @Test fun ourImage() {
        assertTrue(Module.isOurImage(image(0 to record(1, 1))))
        assertTrue(Module.isOurImage(image(0 to record(1, 0, torn = true), 1 to record(2, 1))))
        assertFalse(Module.isOurImage(image(0 to record(1, 0, torn = true))))
        assertFalse(Module.isOurImage(image()))
    }

    @Test fun installCheck() {
        val backup = image(p63 = 0x5A)                              // the module's page 63: address and lock bits
        val ours = image(0 to record(1, 1))                         // tools/mkimage.py leaves page 63 0xFF
        val first = Module.installCheck(ours, backup)
        assertEquals(Module.ImageKind.IMAGE, first.kind)
        assertContentEquals(ours.copyOfRange(0, Module.page63), first.bytes.copyOfRange(0, Module.page63))
        assertContentEquals(
            backup.copyOfRange(Module.page63, Module.flashSize), first.bytes.copyOfRange(Module.page63, Module.flashSize),
        )
        val restore = Module.installCheck(backup, backup)
        assertEquals(Module.ImageKind.RESTORE, restore.kind)
        assertContentEquals(backup, restore.bytes)
        assertFailsWith<ModuleError> { Module.installCheck(image(p63 = 0x33), backup) }      // a backup of another module
        assertFailsWith<ModuleError> { Module.installCheck(ours.copyOf(ours.size - 1), backup) }
        assertFailsWith<ModuleError> { Module.installCheck(ours, backup.copyOf(100)) }
    }

    @Test fun ran() {
        assertTrue(Module.ran(0x0305, 0x0401))
        assertTrue(Module.ran(0xFF05, 0x0001))
        assertFalse(Module.ran(0x0305, 0x0301))
        assertFalse(Module.ran(0x0305, 0x0501))
    }

    @Test fun followFrame() {
        val r = Reassembler()
        assertEquals(listOf(FrameKind.FOLLOW), r.feed(bytesOf(0x01, 0xFB, 0x01, 0xFA, 0x02)).map { it.kind })
    }

    @Test fun followFrameCut() {
        val r = Reassembler()
        assertEquals(emptyList(), r.feed(bytesOf(0xFB)))
        assertEquals(listOf(FrameKind.FOLLOW), r.feed(bytesOf(0x01, 0xFA)).map { it.kind })
    }

    @Test fun followFrameWrong() {
        val r = Reassembler()
        assertEquals(emptyList(), r.feed(bytesOf(0xFB, 0x02, 0xF9, 0xFB, 0x01, 0xFB)).map { it.kind })
    }
}
