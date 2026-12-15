// Port of E1hTests.swift (design.md E1h-apps, companion tests/test_e1h.py): a damaged careful card answer is asked for
// again once the meter has been quiet Link2Block.quiet, not at the timeout; the link 2 decoder's partial-block
// keep-or-drop rule.
package io.github.zombu4.meter121.kit

import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** The (damaged, lastRx) a test drives, as the app's MeterLink.l2Damage gives it; written from other threads. */
class E1hDamage {
    private val lock = Any()
    private var lost = 0
    private var rx = 0.0
    fun read(): Pair<Int, Double> = synchronized(lock) { Pair(lost, rx) }
    fun notify(loss: Int = 0) = synchronized(lock) { lost += loss; rx = nowSeconds() }
    fun loss() = synchronized(lock) { lost += 1 }
    val lastRx: Double get() = synchronized(lock) { rx }
}

private fun later(seconds: Double, f: () -> Unit) {
    thread(isDaemon = true) {
        Thread.sleep((seconds * 1000).toLong())
        f()
    }
}

private const val QUIET = Link2Block.quiet
private const val SLACK = 0.3                     // allowed lateness of the early send (0.05 s slices, scheduling)

class E1hClientTests {
    /** A client whose sends are recorded; `onSend[n]` runs inside send number n + 1. */
    class Rig {
        val answers = AnswerQueue<ByteArray>()
        val dmg = E1hDamage()
        private val lock = Any()
        private val sends = mutableListOf<Double>()
        var onSend: List<((ByteArray) -> Unit)?> = emptyList()
        val client: CardClient = CardClient({ p ->
            val n = synchronized(lock) { sends.add(nowSeconds()); sends.size }
            if (n <= onSend.size) onSend[n - 1]?.invoke(p)
        }, answers).also { c -> c.damage = { dmg.read() } }

        fun answerTo(p: ByteArray) {
            answers.put(CardProtocol.answerPacket(p[3].u8 or (p[4].u8 shl 8), 0, 0, "ok".toByteArray()))
        }
        val times: List<Double> get() = synchronized(lock) { sends.toList() }
    }

    private fun assertEarly(r: Rig) {
        assertEquals(2, r.times.size)
        val gap = r.times[1] - r.dmg.lastRx
        assertTrue(gap >= QUIET, "second send $gap s after the last notification, before the quiet time")
        assertTrue(gap <= QUIET + SLACK, "second send $gap s after the last notification, too late")
    }

    @Test fun e1h1LossThenQuietSendsAgainAfterQuiet() = runBlocking {
        val r = Rig()
        r.onSend = listOf({ _ -> later(0.1) { r.dmg.notify(1) } }, { p -> r.answerTo(p) })
        val a = r.client.request(CardProtocol.tChunk, byteArrayOf(0, 0), timeout = 3.0, retries = 2, early = true)
        assertEquals(0, a.first)
        assertEarly(r)
    }

    @Test fun e1h2NoSecondSendWhileNotificationsGoOn() = runBlocking {
        val r = Rig()
        r.onSend = listOf({ _ ->
            later(0.05) { r.dmg.notify(1) }
            for (i in 1..7) later(0.05 + 0.2 * i) { r.dmg.notify() }
        }, { p -> r.answerTo(p) })
        r.client.request(CardProtocol.tChunk, byteArrayOf(0, 0), timeout = 3.0, retries = 2, early = true)
        assertEarly(r)
        assertTrue(r.times[1] - r.times[0] >= 1.4 + QUIET)
    }

    @Test fun e1h3NoLossWaitsTheTimeout() = runBlocking {
        val r = Rig()
        r.onSend = listOf({ _ -> later(0.1) { r.dmg.notify() } }, { p -> r.answerTo(p) })
        r.client.request(CardProtocol.tChunk, byteArrayOf(0, 0), timeout = 1.5, retries = 2, early = true)
        assertTrue(r.times[1] - r.times[0] >= 1.5)
    }

    @Test fun e1h4WholeAnswerTakenEvenWithALossAfterIt() = runBlocking {
        val r = Rig()
        r.onSend = listOf({ p -> r.answerTo(p); r.dmg.notify(1) })
        val a = r.client.request(CardProtocol.tChunk, byteArrayOf(0, 0), timeout = 3.0, retries = 2, early = true)
        assertContentEquals("ok".toByteArray(), a.third)
        assertEquals(1, r.times.size)
    }

    @Test fun e1h5WithoutDamageWaitsTheTimeout() = runBlocking {
        val r = Rig()
        r.client.damage = null
        r.onSend = listOf({ _ -> later(0.1) { r.dmg.notify(1) } }, { p -> r.answerTo(p) })
        r.client.request(CardProtocol.tChunk, byteArrayOf(0, 0), timeout = 1.5, retries = 2, early = true)
        assertTrue(r.times[1] - r.times[0] >= 1.5)
    }

    @Test fun e1h6LossWithoutNotificationAfterTheSendWaitsTheTimeout() = runBlocking {
        val r = Rig()
        r.dmg.notify()                                   // the last notification before the send
        r.onSend = listOf({ _ -> r.dmg.loss() }, { p -> r.answerTo(p) })
        r.client.request(CardProtocol.tChunk, byteArrayOf(0, 0), timeout = 1.5, retries = 2, early = true)
        assertTrue(r.times[1] - r.times[0] >= 1.5)
    }

    @Test fun e1h9LossCountedDuringTheSendCounts() = runBlocking {
        val r = Rig()
        r.onSend = listOf({ _ -> r.dmg.loss(); later(0.1) { r.dmg.notify() } }, { p -> r.answerTo(p) })
        r.client.request(CardProtocol.tChunk, byteArrayOf(0, 0), timeout = 3.0, retries = 2, early = true)
        assertEarly(r)
    }

    @Test fun e1h13FormatKeepsItsFullWait() = runBlocking {
        val r = Rig()
        r.onSend = listOf({ _ -> later(0.1) { r.dmg.notify(1) } })
        val t0 = nowSeconds()
        try {
            r.client.request(0x15, ByteArray(0), timeout = 1.5, retries = 1)
            fail("FORMAT without an answer must fail")
        } catch (e: CardError) {
        }
        assertTrue(nowSeconds() - t0 >= 1.5)
    }
}

class E1hCarefulTests {
    /** A fresh Card whose first request of `type` is swallowed (its answer damaged on the way): a loss and one
     *  notification 0.1 s after the send, then quiet.  The waits are the real ones: 2.0 s for the first careful piece,
     *  15 s for the first LIST page, so a missing early = true fails the bounds. */
    private fun run(type: Int, op: suspend (Card) -> Unit): Pair<List<Double>, Double> = runBlocking {
        val m = FakeMeter()
        m.files = mutableMapOf("LOG0001.CSV" to "time,value\n1,2\n".toByteArray())
        val dmg = E1hDamage()
        val times = mutableListOf<Double>()
        var swallowed = false
        val c = CardClient({ p ->
            var drop = false
            if (p[2].u8 == type) {
                synchronized(times) { times.add(nowSeconds()) }
                if (!swallowed) {
                    swallowed = true
                    later(0.1) { dmg.notify(1) }
                    drop = true
                }
            }
            if (!drop) m.receive(p)
        }, m.answers)
        c.damage = { dmg.read() }
        op(Card(c, careful = true))
        Pair(synchronized(times) { times.toList() }, dmg.lastRx)
    }

    private fun check(r: Pair<List<Double>, Double>) {
        val (times, lastRx) = r
        assertTrue(times.size >= 2, "only ${times.size} sends")
        val gap = times[1] - lastRx
        assertTrue(gap >= QUIET, "second send $gap s after the last notification, before the quiet time")
        assertTrue(gap <= QUIET + SLACK, "second send $gap s after the last notification, too late")
    }

    @Test fun e1h14CarefulChunk() {
        val data = "time,value\n1,2\n".toByteArray()
        var got = ByteArray(0)
        val r = run(CardProtocol.tChunk) { card -> card.readFile("LOG0001.CSV", data.size.toLong(), { got += it }) }
        assertContentEquals(data, got)
        check(r)
    }

    @Test fun e1h15CarefulList() {
        var names = listOf<String>()
        val r = run(CardProtocol.tList) { card -> names = card.list().map { it.name } }
        assertTrue("LOG0001.CSV" in names)
        check(r)
    }
}

class E1hDecoderTests {
    private fun textBlocks(data: ByteArray, seq0: Int): Pair<ByteArray, Int> {
        var out = ByteArray(0)
        var seq = seq0
        var i = 0
        while (i < data.size) {
            val part = data.copyOfRange(i, minOf(data.size, i + Link2Block.textMax))
            out += L2Fixture.block(Link2Block.text, seq and 0x3F, listOf(part.size) + part.map { it.u8 })
            seq += 1
            i += Link2Block.textMax
        }
        return Pair(out, seq and 0x3F)
    }

    private fun locked(seq0: Int = 0): Pair<Link2Decoder, Int> {
        val d = Link2Decoder()
        val first = ByteArray(30) { it.toByte() }
        val (blocks, nxt) = textBlocks(first, seq0)
        val out = d.feed(blocks)
        assertTrue(d.locked)
        assertContentEquals(first, out.plain)
        return Pair(d, nxt)
    }

    @Test fun e1h11SplitBlockKeptWhenExactAndInSequence() {
        val (d, nxt) = locked()
        val (blk, _) = textBlocks("kept".toByteArray(), nxt)
        d.feed(blk.copyOfRange(0, 9))
        d.markPartial()
        val out = d.feed(blk.copyOfRange(9, blk.size))
        assertContentEquals("kept".toByteArray(), out.plain)
        assertEquals(1, d.stats.partial)
        assertEquals(0, d.stats.lost)
    }

    @Test fun e1h12LastByteShortIsDropped() {
        val (d, nxt) = locked()
        val (short, _) = textBlocks("0123456789".toByteArray(), nxt)
        d.feed(short.copyOfRange(0, short.size - 1))
        d.markPartial()
        val (one, _) = textBlocks("next".toByteArray(), nxt + 1)
        val out = d.feed(one)
        assertContentEquals("next".toByteArray(), out.plain)
        assertTrue(d.locked)
    }

    @Test fun e1h12bExactWindowWithWrongSequenceIsDropped() {
        val (d, nxt) = locked()
        val (blk, _) = textBlocks("ABCDEFGHIJ".toByteArray(), nxt + 1)
        d.feed(blk.copyOfRange(0, 12))
        d.markPartial()
        val out = d.feed(blk.copyOfRange(12, blk.size) + textBlocks("xyz".toByteArray(), nxt + 2).first)
        assertEquals(1, d.stats.partial)
        assertFalse(String(out.plain, Charsets.ISO_8859_1).contains("ABCDEFGHIJ"))
    }

    @Test fun e1h12cSequenceWrapsFrom63To0() {
        val (d, nxt) = locked(62)
        assertEquals(0, nxt)
        val (blk, _) = textBlocks("wrapped".toByteArray(), 0)
        d.feed(blk.copyOfRange(0, 9))
        d.markPartial()
        val out = d.feed(blk.copyOfRange(9, blk.size))
        assertContentEquals("wrapped".toByteArray(), out.plain)
    }

    @Test fun e1h12dOneBlockAnswerAfterADropDecodesAtOnce() {
        val (d, nxt) = locked()
        val (short, _) = textBlocks("0123456789ABCDE".toByteArray(), nxt)
        d.feed(short.copyOfRange(0, 14))
        d.markPartial()
        val (one, _) = textBlocks("one".toByteArray(), nxt + 1)
        val out = d.feed(one)
        assertContentEquals("one".toByteArray(), out.plain)
        assertTrue(d.locked)
    }

    @Test fun e1hMarkPartialCountsOncePerEpisode() {
        val (d, nxt) = locked()
        val (blk, _) = textBlocks("x".toByteArray(), nxt)
        d.feed(blk.copyOfRange(0, 5))
        d.markPartial()
        d.markPartial()
        assertEquals(1, d.stats.partial)
        d.clearPartStale()
        assertFalse(d.partStale)
    }
}
