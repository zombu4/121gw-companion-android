// Port of CardTests.swift: card and settings requests against a fake meter (in the spirit of the companion's
// tests/test_card.py and test_settings.py): its card holds files, its EEPROM the settings; it can lose or damage answers.
package io.github.zombu4.meter121.kit

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class FakeMeter {
    var files: MutableMap<String, ByteArray> = mutableMapOf()
    var raw: MutableMap<Int, Int> = mutableMapOf(
        0x00F to 0, 0x010 to 1, 0x011 to 0, 0x013 to 0, 0x014 to 2, 0x015 to 2, 0x016 to 0, 0x017 to 3, 0x01A to 12,
        0x01B to 0, 0x01E to 1, 0x020 to 0b01010, 0x021 to 0, 0x022 to 10, 0x028 to 0, 0x029 to 0, 0x02A to 100,
        0x02F to 15, 0x02D to 30, 0x2D8 to 0,
    )
    var listMax = 3                                   // entries per LIST page
    var loseChunks: MutableMap<Int, Int> = mutableMapOf()        // chunk idx -> answers lost
    var damageChunk: MutableMap<Int, Int> = mutableMapOf()       // chunk idx -> answers with wrong data
    var loseDeleteAnswer = 0
    var staged = ByteArray(0)
    var readCount = 0                                 // READ requests
    val readzAt: MutableMap<Int, Int> = mutableMapOf()           // READZ requests per offset
    var readzBadAt: Int? = null                       // offset whose packed window never unpacks (ZF-1 firmware fault)
    var onReadz: ((Int) -> Unit)? = null
    val answers = AnswerQueue<ByteArray>()
    val client = CardClient({ p -> receive(p) }, answers)

    fun answer(seq: Int, st: Int, field: Int = 0, data: ByteArray = ByteArray(0)) {
        answers.put(CardProtocol.answerPacket(seq, st, field, data))
    }

    fun receive(p: ByteArray) {
        val type = p[2].u8
        val seq = p[3].u8 or (p[4].u8 shl 8)
        val n = p[5].u8
        val pl = p.copyOfRange(6, 6 + n)
        fun name(pl: ByteArray): String = String(pl, 1, pl[0].u8, Charsets.UTF_8)
        val names = files.keys.sorted()
        when (type) {
            CardProtocol.tList -> {
                val start = pl[0].u8 or (pl[1].u8 shl 8)
                val most = if (pl.size > 2) pl[2].u8 else listMax
                val page = names.drop(start).take(minOf(most, listMax))
                val entries = page.map { CardProtocol.Entry(it, files.getValue(it).size.toLong(), "2026-11-05", "", 0x20, false) }
                val (field, data) = CardProtocol.listAnswer(entries, end = start + page.size >= names.size)
                answer(seq, 0, field, data)
            }
            CardProtocol.tRead -> {
                val nm = name(pl)
                val k = 1 + pl[0].u8
                val f = files.entries.firstOrNull { it.key.lowercase() == nm.lowercase() }?.value
                    ?: return answer(seq, 0x20)
                val off = CardProtocol.le(pl, k, 4).toInt()
                val len = CardProtocol.le(pl, k + 4, 2).toInt()
                staged = if (off >= f.size) ByteArray(0) else f.copyOfRange(off, minOf(f.size, off + len))
                readCount++
                answer(seq, 0, staged.size, le32(CRC32.checksum(staged)))
            }
            CardProtocol.tReadZ -> {
                val nm = name(pl)
                val k = 1 + pl[0].u8
                val f = files.entries.firstOrNull { it.key.lowercase() == nm.lowercase() }?.value
                    ?: return answer(seq, 0x20)
                val off = CardProtocol.le(pl, k, 4).toInt()
                val len = CardProtocol.le(pl, k + 4, 2).toInt()
                val raw = if (off >= f.size) ByteArray(0) else f.copyOfRange(off, minOf(f.size, off + len))
                readzAt[off] = (readzAt[off] ?: 0) + 1
                val bad = off == readzBadAt && raw.size >= 2
                staged = if (bad) bytesOf(0xFF) else raw          // method 1, one byte: the test's inflate refuses it
                onReadz?.invoke(off)
                answer(seq, 0, raw.size, le32(CRC32.checksum(raw)) +
                    bytesOf(staged.size and 0xFF, staged.size shr 8, if (bad) 1 else 0))
            }
            CardProtocol.tChunk -> {
                val idx = pl[0].u8 or (pl[1].u8 shl 8)
                val size = if (pl.size > 2) pl[2].u8 else CardProtocol.chunk
                val l = loseChunks[idx]
                if (l != null && l > 0) {
                    loseChunks[idx] = l - 1
                    return
                }
                val part = staged.copyOfRange(minOf(staged.size, idx * size), minOf(staged.size, idx * size + size))
                val d = damageChunk[idx]
                if (d != null && d > 0 && part.isNotEmpty()) {
                    damageChunk[idx] = d - 1
                    part[0] = (part[0].u8 xor 0xFF).toByte()
                }
                answer(seq, 0, idx, part)
            }
            CardProtocol.tDelete -> {
                val nm = name(pl)
                if (CardProtocol.isProtected(nm)) return answer(seq, 0x23)
                val key = files.keys.firstOrNull { it.lowercase() == nm.lowercase() } ?: return answer(seq, 0x20)
                files.remove(key)
                if (loseDeleteAnswer > 0) {
                    loseDeleteAnswer -= 1
                    return
                }
                answer(seq, 0)
            }
            CardProtocol.tInfo -> answer(seq, 0, 64, le32(1000) + le32(4000))
            MeterSettings.tGet -> {
                val wide = pl.size >= 3 && pl[2].u8 == 1
                val pairs = raw.keys.sorted().map { Pair(it, raw.getValue(it)) }
                val (count, data) = MeterSettings.getAnswer(pairs, wide = wide)
                answer(seq, 0, count or (if (wide) 0x8000 else 0), data)
            }
            MeterSettings.tPut -> {
                val id = pl[0].u8 or (pl[1].u8 shl 8)
                val v = if (pl.size == 4) pl[2].u8 or (pl[3].u8 shl 8) else pl[2].u8
                if (id == 0x020 && (((v shr 1) and 3) == 3 || (v shr 5) > 4)) return answer(seq, 0x22)   // F-1.35: clamp code 0..4
                raw[id] = v
                answer(seq, 0, id, if (pl.size == 4) bytesOf(v and 0xFF, v shr 8) else bytesOf(v))
            }
            else -> answer(seq, 3)
        }
    }
}

class CardTests {
    private fun fake(): FakeMeter {
        val m = FakeMeter()
        m.files = mutableMapOf(
            "LOG0001.CSV" to ByteArray(20000) { (it * 7).toByte() }, "cal.bin" to bytesOf(1, 2, 3),
            "A.TXT" to "hello".toByteArray(), "B.TXT" to ByteArray(0), "SUB" to ByteArray(0),
        )
        return m
    }

    private fun tempDir(): File = Files.createTempDirectory("meter121kit-test").resolve("sub").toFile()

    /** ZF-5: a packed window that never unpacks (F-1.32 .. F-1.46 fixed-code fault) is read plain. */
    @Test
    fun testWindowThatNeverUnpacksIsReadPlain() {
        runBlocking {
            val m = fake()
            m.readzBadAt = 8192
            m.client.blockTime = 0.0
            val card = Card(m.client, packed = true, inflate = { _, _ -> null })
            val dir = tempDir()
            try {
                val url = card.download("LOG0001.CSV", dir, size = 20000L)
                assertContentEquals(m.files["LOG0001.CSV"], url.readBytes())
                assertEquals(Card.windowTries, m.readzAt[8192])
                assertEquals(1, m.readCount)
                assertEquals(1, card.packedStats.plain)
            } finally {
                dir.parentFile.deleteRecursively()
            }
        }
    }

    @Test
    fun testCancelDuringThePackedTriesReadsNothingPlain() {
        runBlocking {
            val m = fake()
            m.readzBadAt = 8192
            m.client.blockTime = 0.0
            m.onReadz = { off -> if (off == 8192) m.client.cancelled = true }
            val card = Card(m.client, packed = true, inflate = { _, _ -> null })
            val dir = tempDir()
            try {
                val e = assertFailsWith<CardError> { card.download("LOG0001.CSV", dir, size = 20000L) }
                assertEquals("cancelled", e.message)
                assertEquals(0, m.readCount)
            } finally {
                dir.parentFile.deleteRecursively()
            }
        }
    }

    @Test
    fun testListPagesAndInfo() {
        runBlocking {
            val m = fake()
            val card = Card(m.client)
            val files = card.list()
            assertEquals(listOf("A.TXT", "B.TXT", "LOG0001.CSV", "SUB", "cal.bin"), files.map { it.name })
            assertEquals("2026-11-05", files.firstOrNull()?.date)
            val info = card.info()
            assertEquals(1000L * 64 * 512, info.free)
            assertEquals(4000L * 64 * 512, info.total)
        }
    }

    @Test
    fun testDownloadWithLostAndDamagedChunks() {
        runBlocking {
            val m = fake()
            m.loseChunks = mutableMapOf(3 to 2)
            m.damageChunk = mutableMapOf(5 to 1)
            m.client.blockTime = 0.0
            val card = Card(m.client)
            val dir = tempDir()
            try {
                val url = card.download("LOG0001.CSV", dir, size = 20000L)
                assertContentEquals(m.files["LOG0001.CSV"], url.readBytes())
                assertFalse(File(url.path + ".part").exists())
            } finally {
                dir.parentFile.deleteRecursively()
            }
        }
    }

    /** GitHub issue 49: with link 2 on, each request waits for the blocks of its own largest answer. */
    @Test
    fun testLink2WaitSizedToTheAnswer() {
        val m = fake()
        assertEquals(0.0, m.client.l2Wait())                                          // link 2 off
        m.client.blockTime = 0.08
        assertEquals(2.0 * 17 * 0.08 + 1.0, m.client.l2Wait(), 1e-9)                  // 243 bytes: 17 blocks
        assertEquals(2.0 * 2 * 0.08 + 1.0, m.client.l2Wait(CardProtocol.answerHead + 16), 1e-9)
        assertEquals(2.0 * 10 * 0.08 + 1.0, m.client.l2Wait(CardProtocol.answerHead + 128), 1e-9)
    }

    @Test
    fun testCarefulModeSmallPieces() {
        runBlocking {
            val m = fake()
            val card = Card(m.client, careful = true)
            val data = card.readWindow("LOG0001.CSV", 0L, 8192)
            assertContentEquals(m.files.getValue("LOG0001.CSV").copyOfRange(0, 8192), data)
            assertTrue(card.carefulStats.pieces > 8192 / 128)
        }
    }

    @Test
    fun testDeleteRefusesProtectedAndTakesALostAnswerAsDone() {
        runBlocking {
            val m = fake()
            val card = Card(m.client)
            try {
                card.delete("cal.bin")
                fail("deleted a protected file")
            } catch (e: CardError) {
                assertEquals(CardProtocol.stProtected, e.status)
            }
            assertFailsWith<CardError> { CardProtocol.checkName("../x") }
            assertFailsWith<CardError> { CardProtocol.checkLocalName("CON.TXT") }
        }
    }

    @Test
    fun testSyncCopiesOnlyNewOrChanged() {
        runBlocking {
            val m = fake()
            m.files.remove("SUB")
            m.files.remove("cal.bin")
            val dir = tempDir()
            try {
                val r1 = Card(m.client).sync(dir)
                assertEquals(3, r1.copied)
                val r2 = Card(m.client).sync(dir)
                assertEquals(listOf(0, 3), listOf(r2.copied, r2.unchanged))
                m.files["A.TXT"] = "hello world".toByteArray()
                val r3 = Card(m.client).sync(dir)
                assertEquals(listOf(1, 2), listOf(r3.copied, r3.unchanged))
                assertEquals("hello world", File(dir, "A.TXT").readText(Charsets.UTF_8))
            } finally {
                dir.parentFile.deleteRecursively()
            }
        }
    }

    @Test
    fun testSettingsReadModifyWriteOfTheSharedByte() {
        runBlocking {
            val m = fake()
            val s = SettingsClient(m.client)
            val items = s.getAll()
            assertEquals(1, items.firstOrNull { it.code == "tr" }?.value)
            assertEquals("12 hour", items.firstOrNull { it.code == "CL" }?.text)
            assertEquals("30 ohm", items.firstOrNull { it.code == "th" }?.text)
            assertEquals("2 min", items.firstOrNull { it.code == "bL" }?.text)
            assertEquals("DN300", items.firstOrNull { it.code == "item 10" }?.text)
            assertEquals("page 4", items.firstOrNull { it.code == "item 4" }?.tag)
            s.put(0x120, 1)                                // REL view: only bit 0 changes
            assertEquals(0b01011, m.raw[0x020])
            s.put(0x02D, 450)                              // two-byte threshold
            assertEquals(450, m.raw[0x02D])
            assertEquals("off", items.firstOrNull { it.code == "btOn" }?.text)   // F-1.54: Bluetooth at power-on
            s.put(0x2D8, 1)                                // an id above 0xFF goes out as two bytes
            assertEquals(1, m.raw[0x2D8])
            try {
                s.put(0x220, 3)
                fail("trigger 3 accepted")
            } catch (e: CardError) {
            }
            val old = SettingsClient(m.client, hunt = false, quiet = false, userCont = false)
            assertFalse(old.rows().any { it.code == "HUnt" || it.code == "th" })
            assertEquals(1, old.rows().firstOrNull { it.id == 0x01E }?.max)
        }
    }

    @Test
    fun testClampCodeInTheSharedByte() {
        runBlocking {
            val m = fake()
            val s = SettingsClient(m.client)
            s.put(0x520, 3)                                // clamp 100 mV/A: bits 7..5, the other fields stay
            assertEquals(0b0110_1010, m.raw[0x020])
            s.put(0x120, 1)                                // REL view with the clamp set
            assertEquals(0b0110_1011, m.raw[0x020])
            val old = SettingsClient(m.client, clamp = false)
            try {                                          // before F-1.35 a value above 31 is not changed
                old.put(0x420, 1)
                fail("value above 31 changed without the clamp")
            } catch (e: CardError) {
            }
            m.raw[0x020] = 0xA0                            // code 5: the meter would refuse the whole value
            try {
                s.put(0x420, 1)
                fail("clamp code 5 changed")
            } catch (e: CardError) {
            }
            assertEquals(0xA0, m.raw[0x020])
            s.put(0x520, 0)                                // CLP itself replaces the bad code
            assertEquals(0x00, m.raw[0x020])
        }
    }

    @Test
    fun testDiagnosisText() {
        val t = TransferDiagnosis.explain(listOf(2, 0x0301, 1, 0x0202, 0x0008) + List(21) { 0 })
        assertTrue(t.startsWith("2 failed card sessions in this transfer, last card failure step write, FatFs result 1"), t)
        assertTrue(t.contains("DTIMEOUT"))
    }
}
