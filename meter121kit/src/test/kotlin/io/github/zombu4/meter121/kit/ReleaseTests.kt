// Port of ReleaseTests.swift: SHA-256, the zip reader, the release list, the image checks and the install plans.
package io.github.zombu4.meter121.kit

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReleaseTests {
    @Test
    fun testSHA256() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", SHA256.hex("abc".toByteArray()))
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", SHA256.hex(ByteArray(0)))
        assertEquals("41edece42d63e8d9", SHA256.hex(ByteArray(1000) { 0x61 }).take(16))
    }

    @Test
    fun testZipStoredMembers() {
        val z = ZipReader(
            Base64.getDecoder().decode(
                "UEsDBBQAAAAAAPsua10q38CwAAMAAAADAAASAAAAMl9mYXN0L0VFVkJsb2cuYmluAAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0+P0BBQkNERUZHSElKS0xNTk9QUVJTVFVWV1hZWltcXV5fYGFiY2RlZmdoaWprbG1ub3BxcnN0dXZ3eHl6e3x9fn+AgYKDhIWGh4iJiouMjY6PkJGSk5SVlpeYmZqbnJ2en6ChoqOkpaanqKmqq6ytrq+wsbKztLW2t7i5uru8vb6/wMHCw8TFxsfIycrLzM3Oz9DR0tPU1dbX2Nna29zd3t/g4eLj5OXm5+jp6uvs7e7v8PHy8/T19vf4+fr7/P3+/wABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4fICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj9AQUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVpbXF1eX2BhYmNkZWZnaGlqa2xtbm9wcXJzdHV2d3h5ent8fX5/gIGCg4SFhoeIiYqLjI2Oj5CRkpOUlZaXmJmam5ydnp+goaKjpKWmp6ipqqusra6vsLGys7S1tre4ubq7vL2+v8DBwsPExcbHyMnKy8zNzs/Q0dLT1NXW19jZ2tvc3d7f4OHi4+Tl5ufo6err7O3u7/Dx8vP09fb3+Pn6+/z9/v8AAQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8wMTIzNDU2Nzg5Ojs8PT4/QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl9gYWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXp7fH1+f4CBgoOEhYaHiImKi4yNjo+QkZKTlJWWl5iZmpucnZ6foKGio6SlpqeoqaqrrK2ur7CxsrO0tba3uLm6u7y9vr/AwcLDxMXGx8jJysvMzc7P0NHS09TV1tfY2drb3N3e3+Dh4uPk5ebn6Onq6+zt7u/w8fLz9PX29/j5+vv8/f7/UEsDBBQAAAAAAPsua12GphA2BQAAAAUAAAAKAAAAUkVBRE1FLnR4dGhlbGxvUEsBAhQDFAAAAAAA+y5rXSrfwLAAAwAAAAMAABIAAAAAAAAAAAAAAIABAAAAADJfZmFzdC9FRVZCbG9nLmJpblBLAQIUAxQAAAAAAPsua12GphA2BQAAAAUAAAAKAAAAAAAAAAAAAACAATADAABSRUFETUUudHh0UEsFBgAAAAACAAIAeAAAAF0DAAAAAA==",
            ),
            inflate = null,
        )
        assertEquals(listOf("2_fast/EEVBlog.bin", "README.txt"), z.names)
        assertContentEquals(ByteArray(768) { (it % 256).toByte() }, z.read("2_fast/EEVBlog.bin"))
        assertContentEquals("hello".toByteArray(), z.read("README.txt"))
        assertFailsWith<TransferError> { z.read("nope") }
    }

    @Test
    fun testParseReleases() {
        val json = """
        [{"tag_name": "v1.3.3", "published_at": "2026-11-09T10:00:00Z"},
         {"tag_name": "v1.3.10", "draft": true},
         {"tag_name": "bl-v1.1.5", "published_at": "2026-11-08T10:00:00Z"},
         {"tag_name": "companion-v1.3.4"}, {"tag_name": "ios-v0.2.0"}, {"tag_name": "like205-v1.0.0"},
         {"tag_name": "v1.2.9", "prerelease": true}, {"tag_name": "v1.0.2"}]
        """
        val r = Releases.parse(json.toByteArray())
        assertEquals(listOf("F-1.33", "F-1.02"), r.getValue(Releases.Kind.FIRMWARE).map { it.text })
        assertEquals(listOf("B-1.15"), r.getValue(Releases.Kind.BOOTLOADER).map { it.text })
        assertEquals(listOf("ios-v0.2.0"), r.getValue(Releases.Kind.APP).map { it.tag })
        assertEquals("2026-11-09", r.getValue(Releases.Kind.FIRMWARE).firstOrNull()?.published)
    }

    // B1 (2026-12-15): the version for the bootloader mark; B-0.00 never (the meter would report B-0.00)
    @Test
    fun testBootloaderMark() {
        assertEquals(0x0001_0108, Version.bootloaderMark("B-1.18")?.markWord)
        assertEquals(0x0009_0909, Version.bootloaderMark("B-9.99")?.markWord)
        for (bad in listOf(null, "", "EEV", "F-1.18", "B-1.1", "B-0.00", "B-1.1\u0663", " B-1.18")) {
            assertNull(Version.bootloaderMark(bad), bad ?: "null")
        }
        assertEquals(Version(0, 0, 0), Version.fromMeterText("B-0.00", prefix = 'B'))   // the meter's own report
        val json = """[{"tag_name": "bl-v0.0.0"}, {"tag_name": "bl-v1.1.8"}]"""
        assertEquals(listOf("B-1.18"), Releases.parse(json.toByteArray()).getValue(Releases.Kind.BOOTLOADER).map { it.text })
    }

    private fun image(sp: Int = 0x2000_8000, reset: Int = 0x0800_6101, size: Int = 4096): ByteArray {
        val d = ByteArray(size)
        for (i in 0 until 4) {
            d[i] = ((sp shr (8 * i)) and 0xFF).toByte()
            d[4 + i] = ((reset shr (8 * i)) and 0xFF).toByte()
        }
        return d
    }

    @Test
    fun testImageChecks() {
        assertNull(Releases.checkImage(image()))
        assertNotNull(Releases.checkImage(image(reset = 0x0800_6100)))
        assertNotNull(Releases.checkImage(image(sp = 0x1000_0000)))
        assertNotNull(Releases.checkImage(image(size = 100)))
        val bl = ByteArray(1024)
        fun put(i: Int, v: Int) {
            for (k in 0 until 4) bl[4 * i + k] = ((v shr (8 * k)) and 0xFF).toByte()
        }
        put(0, Releases.blStackTop)
        for (i in 1 until Releases.blVectors) put(i, Releases.blBase + 0x101)
        assertNull(Releases.checkBootloaderImage(bl))
        put(5, 0x0800_6001)
        assertNotNull(Releases.checkBootloaderImage(bl))
    }

    @Test
    fun testInstallPlans() {
        val fw = Releases.Entry(version = Version(1, 2, 0), tag = "v1.2.0", text = "F-1.20", published = "")
        val meter = MeterFacts(connected = true, firmware = Version(1, 3, 3), bootloader = "B-1.15", inUpdateMode = false)
        val down = InstallPlan.make(kind = Releases.Kind.FIRMWARE, meter = meter, release = fw)
        assertEquals(InstallPlan.Relation.OLDER, down.relation)
        assertTrue(down.needsConfirm)
        assertTrue(down.warnings.any { it.contains("F-1.33: the continuity codes") })
        assertFalse(down.warnings.any { it.contains("F-1.19") })
        val up = InstallPlan.make(
            kind = Releases.Kind.FIRMWARE,
            meter = MeterFacts(connected = true, firmware = Version(1, 1, 0), bootloader = "EEV", inUpdateMode = false),
            release = fw,
        )
        assertEquals(InstallPlan.Relation.NEWER, up.relation)
        assertFalse(up.needsConfirm)
        val own = InstallPlan.make(
            kind = Releases.Kind.BOOTLOADER,
            meter = MeterFacts(connected = true, firmware = Version(1, 3, 3), bootloader = "EEV", inUpdateMode = false),
            customName = "x.bin",
        )
        assertNotNull(own.refusal)
        val big = InstallPlan.make(kind = Releases.Kind.FIRMWARE, meter = meter, customName = "big.bin", customSize = Releases.blFirmwareMax + 1)
        assertNotNull(big.refusal)
        assertTrue(
            InstallPlan.make(
                kind = Releases.Kind.FIRMWARE,
                meter = MeterFacts(connected = false, firmware = null, bootloader = null, inUpdateMode = false),
                release = fw,
            ).needsMeter,
        )
    }
}
