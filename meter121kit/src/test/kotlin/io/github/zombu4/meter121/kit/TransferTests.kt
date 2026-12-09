// Port of TransferTests.swift, which is ported from the companion's tests/test_transfer.py: a fake meter that loses or
// damages chosen answers.
package io.github.zombu4.meter121.kit

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FakeReceiver(
    val lose: MutableMap<String, Int> = mutableMapOf(),
    val damage: MutableMap<String, Int> = mutableMapOf(),
    val boot: Boolean = false,
    /** END sends after which the link fails (the meter restarted); null: never. */
    val failEndAfter: Int? = null,
) {
    class LinkDown : Exception("not connected")

    val sender: Sender = Sender { pkt -> receive(pkt) }
    var ends = 0
    var expected = 0
    val received = ByteArrayOutputStream()
    var start: ByteArray? = null
    val data: ByteArray get() = received.toByteArray()

    init {
        sender.timeoutData = 0.2
        sender.timeoutEnd = 0.2
        sender.timeoutStart = 0.2
    }

    fun answer(seq: Int, status: Int, next: Int) {
        sender.answers.put(Transfer.Answer(seq = seq, status = status, next = next))
    }

    fun receive(pkt: ByteArray) {
        val type = pkt[2].u8
        val seq = pkt[3].u8 or (pkt[4].u8 shl 8)
        val n = pkt[5].u8
        if (type == Transfer.tEnd) {
            ends += 1
            val f = failEndAfter
            if (f != null && ends > f) throw LinkDown()
        }
        val key = "$type/$seq"
        val dm = damage[key]
        if (dm != null && dm > 0) {
            damage[key] = dm - 1
            answer(seq, 1, expected)
            return
        }
        var lost = false
        val ls = lose[key]
        if (ls != null && ls > 0) {
            lose[key] = ls - 1
            lost = true
        }
        if (type == Transfer.tStart) start = pkt.copyOfRange(6, 6 + n)
        if (type == Transfer.tData) {
            if (seq == expected) {
                received.write(pkt, 6, n)
                expected += 1
            } else if (seq > expected) {
                if (!lost) answer(seq, 2, expected)
                return
            }
        }
        if (!lost) answer(seq, 0, expected)
    }
}

class TransferTests {
    private val image: ByteArray = ByteArray(2560) { (it % 256).toByte() }
    private val n: Int get() = (image.size + Transfer.maxPayload - 1) / Transfer.maxPayload

    // A missing END answer is NoEndAnswer (the caller leaves it to the meter's report after its restart); a missing
    // answer to any other packet is a plain TransferError (critique C2 / C3, 2026-12-08).  TransferError.equals compares
    // the reason only: the type is tested with `is`.
    private fun failure(block: suspend () -> Unit): Throwable = runBlocking {
        try {
            block()
            throw AssertionError("no error")
        } catch (e: AssertionError) {
            throw e
        } catch (e: Throwable) {
            e
        }
    }

    @Test
    fun testEndUnansweredPageLd() {
        val m = FakeReceiver(lose = mutableMapOf("3/$n" to 99))
        val e = failure { m.sender.run(image) }
        assertTrue(e is NoEndAnswer, e.toString())
        assertTrue(e.message!!.contains("no answer to packet $n"))
        assertTrue(e.message!!.contains("Ld-bt"))
    }

    @Test
    fun testEndUnansweredBootloaderHasNoPageHint() {
        val m = FakeReceiver(lose = mutableMapOf("3/$n" to 99), boot = true)
        val e = failure { m.sender.runBoot(image) }
        assertTrue(e is NoEndAnswer, e.toString())
        assertTrue(!e.message!!.contains("Ld-bt"))
    }

    @Test
    fun testDataOrStartUnansweredIsNotNoEndAnswer() {
        for (key in listOf("1/0", "2/5")) {
            val m = FakeReceiver(lose = mutableMapOf(key to 99))
            val e = failure { m.sender.run(image) }
            assertTrue(e is TransferError && e !is NoEndAnswer, "$key: $e")
        }
    }

    @Test
    fun testLinkFailsAfterEndWentOut() {
        for (boot in listOf(false, true)) {
            val m = FakeReceiver(lose = mutableMapOf("3/$n" to 99), boot = boot, failEndAfter = 1)
            val e = failure { if (boot) m.sender.runBoot(image) else m.sender.run(image) }
            assertTrue(e is NoEndAnswer, e.toString())
            assertTrue(e.message!!.contains("then the link failed (not connected)"), e.message)
        }
    }

    @Test
    fun testLinkFailsAtTheFirstEndSend() {
        val m = FakeReceiver(failEndAfter = 0)
        val e = failure { m.sender.run(image) }
        assertTrue(e is FakeReceiver.LinkDown, e.toString())
    }

    @Test
    fun testCleanTransfer() {
        runBlocking {
            val m = FakeReceiver()
            m.sender.run(image)
            assertContentEquals(image, m.data)
            val st = m.sender.stats
            assertEquals(listOf(n + 2, n + 2, 0, 0, 0), listOf(st.packets, st.sends, st.timeouts, st.crcWrong, st.resync))
            assertTrue(st.text().contains("none sent again"))
            assertContentEquals(le32(image.size) + le32(CRC32.checksum(image)), m.start)
        }
    }

    @Test
    fun testLostAndDamagedAnswersAreCounted() {
        runBlocking {
            val m = FakeReceiver(lose = mutableMapOf("2/3" to 1, "2/7" to 1), damage = mutableMapOf("2/5" to 1))
            m.sender.run(image)
            assertContentEquals(image, m.data)
            val st = m.sender.stats
            assertEquals(listOf(n + 2 + 3, 2, 1), listOf(st.sends, st.timeouts, st.crcWrong))
            val text = st.text(dropped = 5)
            for (part in listOf("3 sent again", "2 answers missing", "1 packets arrived damaged", "5 received bytes damaged")) {
                assertTrue(text.contains(part), text)
            }
        }
    }

    @Test
    fun testBootloaderTransferWithLostAnswers() {
        runBlocking {
            val m = FakeReceiver(lose = mutableMapOf("2/4" to 1, "2/9" to 1), boot = true)
            m.sender.runBoot(image, kind = Transfer.kindFirmware, version = 0x010105)
            assertContentEquals(image, m.data)
            assertContentEquals(
                le32(image.size) + le32(CRC32.checksum(image)) + bytesOf(0) + le32(0x010105),
                m.start,
            )
        }
    }

    @Test
    fun testPackedStreamWithoutDeflaterIsRawPieces() {
        val data = ByteArray(5000) { 7 }
        val s = Transfer.packStream(data, deflate = null)
        assertEquals(5000 + 3 * 4, s.size)
        assertContentEquals(bytesOf(0x00, 0x08, 0x00, 0x88), s.copyOfRange(0, 4))
        assertContentEquals(bytesOf(0x88, 0x03, 0x88, 0x83), s.copyOfRange(2 * 2052, 2 * 2052 + 4))   // 904 = 0x388
    }

    @Test
    fun testCRC32() {
        assertEquals(0xCBF4_3926L, CRC32.checksum("123456789".toByteArray()))
    }

    @Test
    fun testAnswerParse() {
        val f = bftFrame(0x81, 0x0102, bytesOf(0x00, 0x34, 0x12))
        assertEquals(Transfer.Answer(seq = 0x0102, status = 0, next = 0x1234), Transfer.answer(f))
        assertNull(Transfer.answer(bftFrame(0x82, 1, bytesOf(0, 0, 0))))
        assertContentEquals(bftFrame(Transfer.tStatus, 3, bytesOf(3)), Transfer.packet(Transfer.tStatus, 3, bytesOf(3)))
    }
}
