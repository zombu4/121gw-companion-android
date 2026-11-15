// Port of Link2Tests.swift, which is ported from the companion's tests/test_frames.py (class Link2): blocks built here
// with a parity from polynomial division, independent of the decoder's syndrome check.
package io.github.zombu4.meter121.kit

import java.util.concurrent.ThreadLocalRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

object L2Fixture {
    fun block(typ: Int, seq: Int, payload: List<Int>): ByteArray {
        val msg = listOf((typ shl 6) or seq) + payload + List(16 - payload.size) { 0 }
        val r = (msg + listOf(0, 0, 0)).toIntArray()
        for (i in 0 until 17) {
            val c = r[i]
            if (c != 0) {
                for ((j, g) in listOf(7, 14, 8).withIndex()) r[i + j + 1] = r[i + j + 1] xor GF256.mul(g, c)
            }
        }
        return (msg + r.drop(17)).map { it.toByte() }.toByteArray()
    }

    val state7: List<Int> = listOf(0x01, 0x02, 0x69, 0x01, 0x0E, 0x40, 0x00)
    val ident: List<Int> = listOf(0x17, 0x81, 0x23, 0x45)
    val sub0: List<Int> = listOf(0x01, 0x00, 0xFA)

    fun stateBlock(seq: Int, ver: Int = 1, dropped: Int = 0): ByteArray =
        block(3, seq, listOf(ver) + state7 + ident + listOf(5, 0x02, 0x0C, dropped))

    fun f2(v: Int, bar: Int, sub: List<Int> = sub0, ovl: Int = 0, bsign: Int = 0): ByteArray {
        val a = Math.abs(v)
        val neg = v < 0
        val f = ByteArray(19)
        f[0] = 0xF2.toByte()
        for (i in 0 until 4) f[1 + i] = ident[i].toByte()
        f[5] = (state7[0] or (((a shr 16) and 3) shl 6)).toByte()
        f[6] = (state7[1] or (ovl shl 7) or (if (neg) 0x40 else 0)).toByte()
        f[7] = ((a shr 8) and 0xFF).toByte(); f[8] = (a and 0xFF).toByte()
        f[9] = state7[2].toByte()
        f[10] = sub[0].toByte(); f[11] = sub[1].toByte(); f[12] = sub[2].toByte()
        f[13] = (state7[3] or (bsign shl 2)).toByte()
        f[14] = bar.toByte()
        f[15] = state7[4].toByte(); f[16] = state7[5].toByte(); f[17] = state7[6].toByte()
        f[18] = Frames.xor(f, 0, 18).toByte()
        return f
    }

    /** 1234 with bar 12, +2 and -1 (one byte each), +55 with bar 13. */
    fun readBlock(seq: Int, ver: Int = 1, age: Int = 3): ByteArray =
        block(1, seq, listOf(ver, age) + sub0 + listOf(0xE2, 0x00, 0x04, 0xD2, 12, 0x82, 0xBF, 0xC0 + 13, 55))

    fun subBlock(seq: Int, ver: Int = 1): ByteArray =
        block(1, seq, listOf(ver, 0) + sub0 + listOf(0xE2, 0x80, 0x00, 0x05, 0, 0xF0, 0x02, 0x00, 0xFB, 0x80 or (-1 and 0x3F)))

    val expect: List<ByteArray> = listOf(f2(1234, 12), f2(1236, 12), f2(1235, 12), f2(1290, 13))
}

class Link2Tests {
    private val F = L2Fixture
    private fun stream(): ByteArray = F.stateBlock(0) + F.readBlock(1)

    private fun contents(l: List<ByteArray>): List<List<Byte>> = l.map { it.toList() }

    @Test
    fun testReadingsRebuiltAsStatusFrames() {
        val d = Link2Decoder()
        val (plain, got) = d.feed(stream())
        assertEquals(0, plain.size)
        assertEquals(contents(F.expect), contents(got.map { it.first }))
        val ages = got.map { it.second }
        assertEquals(3 * Link2Block.tick, ages.last(), 1e-9)
        assertTrue(ages.zip(ages.drop(1)).all { it.first > it.second })
    }

    @Test
    fun testNegativeValuesAndANewSubDisplay() {
        val d = Link2Decoder()
        val (_, got) = d.feed(F.stateBlock(0) + F.subBlock(1))
        assertEquals(contents(listOf(F.f2(-5, 0), F.f2(-6, 0, sub = listOf(0x02, 0x00, 0xFB)))), contents(got.map { it.first }))
    }

    @Test
    fun testEverySingleDamagedByteIsCorrected() {
        val good = F.readBlock(1)
        for (pos in 0 until 20) {
            for (e in intArrayOf(0x01, 0x80, 0xFF, 0x5A)) {
                val bad = good.copyOf()
                bad[pos] = (bad[pos].u8 xor e).toByte()
                assertContentEquals(good, Link2Block.correct(bad), "$pos $e")
            }
        }
    }

    @Test
    fun testTwoDamagedBytesNeverAWrongBlock() {
        val rng = ThreadLocalRandom.current()
        val good = F.readBlock(1)
        for (n in 0 until 20000) {
            val bad = good.copyOf()
            val p = rng.nextInt(0, 20)
            var q = rng.nextInt(0, 19)
            if (q >= p) q += 1
            bad[p] = (bad[p].u8 xor rng.nextInt(1, 256)).toByte()
            bad[q] = (bad[q].u8 xor rng.nextInt(1, 256)).toByte()
            assertNull(Link2Block.correct(bad))
        }
    }

    @Test
    fun testPlainBytesBeforeTheLockPassOn() {
        val d = Link2Decoder()
        val echo = Frames.keyFrame(0xA8)
        val (plain, got) = d.feed(echo + stream())
        assertContentEquals(echo, plain)
        assertEquals(4, got.size)
    }

    @Test
    fun testADamagedBlockAfterTheLockIsCorrectedAndCounted() {
        val s = stream() + F.readBlock(2)
        s[40 + 7] = (s[40 + 7].u8 xor 0x40).toByte()
        val d = Link2Decoder()
        val (_, got) = d.feed(s)
        assertEquals(contents(F.expect + F.expect), contents(got.map { it.first }))
        assertEquals(1, d.stats.corrected)
    }

    @Test
    fun testAReadingOfAnotherVersionIsNeverShown() {
        val d = Link2Decoder()
        val (_, got) = d.feed(F.stateBlock(0, ver = 1) + F.readBlock(1, ver = 2) + F.readBlock(2, ver = 1))
        assertEquals(contents(F.expect), contents(got.map { it.first }))
        assertEquals(1, d.stats.stale)
    }

    @Test
    fun testTextBlocksGoToTheReassembler() {
        val echo = Frames.keyFrame(0x90) + bytesOf(0xF6) + "F-1311".toByteArray()
        val d = Link2Decoder()
        val (plain, _) = d.feed(F.stateBlock(0) + F.block(2, 1, listOf(echo.size) + echo.map { it.u8 }))
        assertContentEquals(echo, plain)
    }

    @Test
    fun testBackToPlainAfterThreeBadBlocks() {
        val d = Link2Decoder()
        d.feed(stream())
        val plainFrames = (0 until 4).fold(ByteArray(0)) { acc, _ -> acc + F.f2(1, 1) }
        val (plain, got) = d.feed(plainFrames)
        assertTrue(got.isEmpty())
        assertFalse(d.locked)
        assertContentEquals(plainFrames, plain + d.buffer)
    }

    @Test
    fun testLostBlockCountedFromTheSequence() {
        val d = Link2Decoder()
        d.feed(F.stateBlock(0) + F.readBlock(1) + F.readBlock(3))
        assertEquals(1, d.stats.lost)
    }
}
