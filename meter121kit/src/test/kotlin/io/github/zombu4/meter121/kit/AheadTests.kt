// Port of AheadTests.swift: our own firmware of the old Bluetooth module: which module it is, several packets on the way at
// a time, card pieces asked for early.  The fake meter behaves as the firmware's page Ld does (firmware/src/ble/bft.s): it
// handles one packet at a time, up to 511 more bytes wait in its ring, and it hears nothing while it writes to the card.
package io.github.zombu4.meter121.kit

import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun deflate(raw: ByteArray): ByteArray? {
    val d = Deflater(9, true)
    d.setInput(raw)
    d.finish()
    val out = ByteArray(raw.size + 64)
    val n = d.deflate(out)
    val whole = d.finished()
    d.end()
    return if (whole) out.copyOf(n) else null
}

private fun inflate(z: ByteArray, n: Int): ByteArray {
    val i = Inflater(true)
    i.setInput(z + 0)
    val out = ByteArray(n + 1)
    val got = i.inflate(out)
    i.end()
    return out.copyOf(got)
}

private fun timer() = Executors.newSingleThreadScheduledExecutor { r -> Thread(r).also { it.isDaemon = true } }

private class RingMeter(
    ahead: Boolean = true, losePackets: List<Int> = emptyList(), loseAnswers: List<Int> = emptyList(),
    damage: List<Int> = emptyList(), private val cancelAt: Int? = null,
) {
    private val losePackets = losePackets.toMutableList()
    private val loseAnswers = loseAnswers.toMutableList()
    private val damage = damage.toMutableList()
    private val q = timer()
    private val inbox = ArrayDeque<ByteArray>()
    var most = 0
    var mostLate = 0
    var deaf = 0
    var overrun = 0
    var writes = 0
    val file = ByteArrayOutputStream()
    private var stream = ByteArray(0)
    private var expected = 0
    private var staged = 0
    private var size = 0
    private var crc = 0L
    private var packed = false
    private var busy = false
    private val take: SenderSend = { p -> synchronized(this) { take(p) } }
    val sender = Sender(if (ahead) take else null, take).also {
        it.timeoutData = 0.08
        it.aheadWait = 0.08
        it.aheadSettle = 0.02
    }

    private fun seqOf(p: ByteArray) = p[3].u8 or (p[4].u8 shl 8)

    private fun take(p: ByteArray) {
        if (p[2].u8 == Transfer.tData && losePackets.remove(seqOf(p) as Any)) return
        inbox.addLast(p)
        most = maxOf(most, inbox.size)
        if (expected > 40) mostLate = maxOf(mostLate, inbox.size)
        if (inbox.drop(1).sumOf { it.size } > 511) overrun += 1
        next()
    }

    /** One packet takes the meter 3 ms; those that came meanwhile wait. */
    private fun next() {
        if (busy || inbox.isEmpty()) return
        busy = true
        q.schedule({
            synchronized(this) {
                work(inbox.removeFirst())
                busy = false
                next()
            }
        }, 3, TimeUnit.MILLISECONDS)
    }

    private fun answer(seq: Int, status: Int) = sender.answers.put(Transfer.Answer(seq, status, expected))

    private fun work(p: ByteArray) {
        val seq = seqOf(p)
        val data = p.copyOfRange(6, 6 + p[5].u8)
        when (p[2].u8) {
            Transfer.tStart -> {
                fun u32(at: Int) = (0 until 4).sumOf { data[at + it].u8.toLong() shl (8 * it) }
                size = u32(0).toInt()
                crc = u32(4)
                packed = data.size > 8 && data[8].u8 and Transfer.packedFlag != 0
            }
            Transfer.tData -> {
                if (seq == cancelAt) sender.cancelled = true
                if (damage.remove(seq as Any)) return answer(seq, 1)
                if (seq == expected) {
                    expected += 1
                    if (packed) unpack(data) else plain(data)
                } else if (seq != expected - 1) return answer(seq, 2)
                if (loseAnswers.remove(seq as Any)) return
            }
            Transfer.tEnd -> return answer(seq, if (file.size() == size && CRC32.checksum(file.toByteArray()) == crc) 0 else 0x12)
        }
        answer(seq, 0)
    }

    private fun card() {
        staged = 0
        writes += 1
        deaf += inbox.size
        inbox.clear()
    }

    private fun plain(data: ByteArray) {
        file.write(data)
        staged += data.size
        if (staged > 8192 - Transfer.maxPayload || file.size() == size) card()
    }

    private fun unpack(data: ByteArray) {
        stream += data
        while (stream.size >= 4) {
            val raw = stream[0].u8 or (stream[1].u8 shl 8)
            val field = stream[2].u8 or (stream[3].u8 shl 8)
            val n = field and 0x7FFF
            if (stream.size < 4 + n) break
            if (staged + raw > 6144) card()
            val piece = stream.copyOfRange(4, 4 + n)
            file.write(if (field and 0x8000 != 0) piece else inflate(piece, raw))
            staged += raw
            stream = stream.copyOfRange(4 + n, stream.size)
        }
        if (file.size() == size) card()
    }
}

/** A meter that answers a piece in 243 bytes: 12 ms after the request the first 180 of them are there, 5 ms later all. */
private class SlowChunks(lose: List<Int> = emptyList(), private val holds: Boolean = false) {
    private val lose = lose.toMutableList()
    val staged = ByteArray(8000) { (it * 7).toByte() }
    private val answers = AnswerQueue<ByteArray>()
    @Volatile private var received = 0
    private val q = timer()
    private var waiting = 0
    var most = 0
    var early = 0
    var short = 0
    private var sending = false
    private val held = ArrayList<ByteArray>()        // with the hold: requests the module keeps until the meter is quiet
    var earlySent = 0
    val requests = ArrayList<Int>()
    val client = CardClient({ p -> synchronized(this) { take(p) } }, answers).also { it.received = { received } }

    private fun take(p: ByteArray) {
        val seq = p[3].u8 or (p[4].u8 shl 8)
        val idx = p[6].u8 or (p[7].u8 shl 8)
        if (p[5].u8 != 2) short += 1                      // the short pieces of careful mode
        if (sending && holds) {
            held.add(p)
            earlySent += 1
            return
        }
        if (sending) {                                    // the meter takes no request while it sends
            early += 1
            return
        }
        requests.add(idx)
        if (lose.remove(idx as Any)) return
        waiting += 1
        most = maxOf(most, waiting)
        val part = staged.copyOfRange(idx * CardProtocol.chunk, minOf(staged.size, (idx + 1) * CardProtocol.chunk))
        val first = minOf(180, part.size)
        val one = if (holds) 1 else 0                     // with the hold: the first byte at 6 ms, while the meter sends
        sending = true
        if (holds) q.schedule({ synchronized(this) { received += 1 } }, 6, TimeUnit.MILLISECONDS)
        q.schedule({
            synchronized(this) {
                sending = false
                received += first - one
                if (held.isNotEmpty()) take(held.removeAt(0))
            }
            q.schedule({
                synchronized(this) {
                    received += CardProtocol.answerHead + part.size - first
                    waiting -= 1
                }
                answers.put(CardProtocol.answerPacket(seq, 0, idx, part))
            }, 5, TimeUnit.MILLISECONDS)
        }, 12, TimeUnit.MILLISECONDS)
    }
}

class AheadTests {
    companion object {
        val data: ByteArray = run {
            val r = Random(4)
            val text = (0 until 4000).joinToString("") { "$it;${r.nextInt(5000)}\n" }.toByteArray().copyOf(30000)
            text + r.nextBytes(9000) + ByteArray(20000) { 0xFF.toByte() }
        }
    }

    private fun check(m: RingMeter, packed: Boolean = true): RingMeter {
        runBlocking { m.sender.run(data, deflate = if (packed) ::deflate else null) }
        assertContentEquals(data, m.file.toByteArray())
        assertTrue(m.writes > 5)
        assertEquals(m.sender.total, m.sender.done)
        return m
    }

    @Test
    fun nothingIsLostWhileTheCardIsWritten() {
        for (packed in listOf(true, false)) {
            val m = check(RingMeter(), packed)
            assertTrue(m.most > 1)
            assertEquals(listOf(0, 0), listOf(m.deaf, m.overrun))
            assertEquals(m.sender.stats.packets, m.sender.stats.sends)
        }
    }

    @Test
    fun oneAtATimeForTheOtherModules() = assertEquals(1, check(RingMeter(ahead = false)).most)

    @Test
    fun lossesAndDamage() {
        check(RingMeter(losePackets = listOf(7)))
        check(RingMeter(loseAnswers = listOf(7)))
        assertEquals(1, check(RingMeter(damage = listOf(7))).sender.stats.crcWrong)
        check(RingMeter(losePackets = listOf(3, 4, 20, 41), loseAnswers = listOf(9, 30), damage = listOf(12, 33)))
    }

    @Test
    fun fastAgainAfterALossButNotWhenItKeepsLosing() {
        assertTrue(check(RingMeter(losePackets = listOf(7))).mostLate > 1)
        assertEquals(1, check(RingMeter(losePackets = (3 until 40 step 3).toList())).mostLate)
    }

    @Test
    fun cancel() {
        val m = RingMeter(cancelAt = 10)
        assertEquals("cancelled", assertFailsWith<TransferError> { runBlocking { m.sender.run(data, deflate = ::deflate) } }.reason)
    }

    @Test
    fun anEmptyAreaIsPacked() {
        val stream = Transfer.packStream(ByteArray(4096) { 0xFF.toByte() } + "end".toByteArray(), ::deflate, blank = true)
        assertTrue(stream.size < 200)
        val n = stream[2].u8 or (stream[3].u8 shl 8)
        assertEquals(0, n and Transfer.rawPiece)
        val block = stream.copyOfRange(4, 4 + n)
        assertTrue(Transfer.meterTakes(block))
        assertContentEquals(ByteArray(2048) { 0xFF.toByte() }, inflate(block, 2048))
    }

    @Test
    fun emptyAreasGoAsBeforeToTheOtherModules() {
        val data = ByteArray(4096) { 0xFF.toByte() } + "end".toByteArray()
        val own = RingMeter()
        val other = RingMeter(ahead = false)
        runBlocking {
            own.sender.run(data, deflate = ::deflate)
            other.sender.run(data, deflate = ::deflate)
        }
        assertContentEquals(data, own.file.toByteArray())
        assertContentEquals(data, other.file.toByteArray())
        assertTrue(own.sender.stats.sent < 200)
        assertEquals(Transfer.packStream(data, ::deflate).size, other.sender.stats.sent)
        assertTrue(other.sender.stats.sent > 4096)
    }

    @Test
    fun whichModule() {
        assertEquals(BluetoothModule.NEW, BluetoothModule.of(247, own = false))
        assertEquals(BluetoothModule.OLD, BluetoothModule.of(23, own = false))
        for (mtu in listOf(23, 185, null)) assertEquals(BluetoothModule.OWN, BluetoothModule.of(mtu, own = true))
        assertNull(BluetoothModule.of(null, own = false))
    }

    @Test
    fun theNextPieceIsAskedForEarly() {
        val m = SlowChunks()
        assertContentEquals(m.staged, runBlocking { Card(m.client, ahead = true).chunks(8000) })
        assertEquals(listOf(2, 0, 0), listOf(m.most, m.early, m.short))
        assertEquals((0 until (8000 + CardProtocol.chunk - 1) / CardProtocol.chunk).toList(), m.requests)
    }

    @Test
    fun theNextPieceAtTheFirstBytesWhenTheModuleHoldsIt() {
        val m = SlowChunks(holds = true)
        assertContentEquals(m.staged, runBlocking { Card(m.client, ahead = true, aheadBytes = Card.AHEAD_HELD).chunks(8000) })
        assertEquals(listOf(0, 0), listOf(m.early, m.short))
        assertTrue(m.earlySent > 0)                       // asked for while the meter still sent
        assertEquals((0 until (8000 + CardProtocol.chunk - 1) / CardProtocol.chunk).toList(), m.requests)
    }

    @Test
    fun aheadBytesFromTheMtu() {
        assertEquals(Card.AHEAD_HELD, BluetoothModule.aheadBytes(104))
        assertEquals(Card.AHEAD_BYTES, BluetoothModule.aheadBytes(23))
        assertEquals(Card.AHEAD_BYTES, BluetoothModule.aheadBytes(null))
    }

    @Test
    fun onePieceAtATimeForTheOtherModules() {
        val m = SlowChunks()
        assertContentEquals(m.staged, runBlocking { Card(m.client).chunks(8000) })
        assertEquals(1, m.most)
    }

    @Test
    fun aLostPieceIsAskedForAgain() {
        val m = SlowChunks(lose = listOf(5))
        val card = Card(m.client, ahead = true)
        card.aheadWait = 0.1
        assertContentEquals(m.staged, runBlocking { card.chunks(8000) })
        assertEquals(2, m.requests.count { it == 5 })
    }
}
