// Port of BootAheadTests.swift (the companion's tests/test_transfer.py BootAhead, 2026-12-23): update mode with our module
// firmware has Transfer.bootAheadPackets DATA packets on the way, all sent with the unconfirmed write; without it two,
// each sent with the confirmed one.
package io.github.zombu4.meter121.kit

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

private class WindowMeter(useAhead: Boolean, packets: Int) {
    private val limit = if (useAhead) Transfer.bootAheadPackets else 2
    private val last = packets - 1
    private val held = mutableListOf<Transfer.Answer>()
    private var expected = 0
    private val received = ByteArrayOutputStream()
    var most = 0
    var ahead = 0
    var plain = 0
    val data: ByteArray get() = received.toByteArray()
    val sender: Sender = Sender(if (useAhead) { p -> take(p, true) } else null) { p -> take(p, false) }.also {
        it.timeoutData = 0.5
        it.timeoutEnd = 0.5
        it.timeoutStart = 0.5
    }

    /** Answers to DATA are held until `limit` are waiting (or the last packet came): the sender must have that many on
     *  the way, or it waits in vain and the test fails on time-outs. */
    @Synchronized
    private fun take(p: ByteArray, viaAhead: Boolean) {
        val type = p[2].u8
        val seq = p[3].u8 or (p[4].u8 shl 8)
        val n = p[5].u8
        if (type != Transfer.tData) {
            sender.answers.put(Transfer.Answer(seq = seq, status = 0, next = expected))
            return
        }
        if (viaAhead) ahead += 1 else plain += 1
        if (seq == expected) {
            received.write(p, 6, n)
            expected += 1
        }
        held.add(Transfer.Answer(seq = seq, status = 0, next = expected))
        most = maxOf(most, held.size)
        if (held.size >= limit || seq >= last) {
            held.forEach { sender.answers.put(it) }
            held.clear()
        }
    }
}

class BootAheadTests {
    private val image = ByteArray(2560) { (it and 0xFF).toByte() }
    private val n = (image.size + Transfer.maxPayload - 1) / Transfer.maxPayload

    @Test
    fun ownModuleFourOnTheWayUnconfirmed() = runBlocking {
        val m = WindowMeter(true, n)
        m.sender.runBoot(image)
        assertContentEquals(image, m.data)
        assertEquals(listOf(Transfer.bootAheadPackets, n, 0, 0), listOf(m.most, m.ahead, m.plain, m.sender.stats.timeouts))
    }

    @Test
    fun otherModulesTwoConfirmed() = runBlocking {
        val m = WindowMeter(false, n)
        m.sender.runBoot(image)
        assertContentEquals(image, m.data)
        assertEquals(listOf(2, 0, n, 0), listOf(m.most, m.ahead, m.plain, m.sender.stats.timeouts))
    }
}
