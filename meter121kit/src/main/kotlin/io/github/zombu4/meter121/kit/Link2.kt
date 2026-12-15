// Link 2 decoder (firmware F-1.31 ble/link2.s, IMP-62; companion frames.Link2).  Port of Link2.swift of the iPhone app's
// Meter121Kit.  Old BLE112 module only: while the app asks (key code 0xA8) the meter sends 20-byte blocks with three
// Reed-Solomon parity bytes; READ blocks carry the readings in a compact form (rebuilt here as F2 status frames), TEXT
// blocks the plain bytes of other frames, STATE blocks the settings the READ blocks refer to.
//
// Sync as ATM cell delineation: hunting, a block is taken only when it and the block 20 bytes later are exact
// codewords with consecutive sequence numbers; locked, every 20 bytes is a block, one damaged byte is corrected, three
// bad blocks in a row give the held bytes back and the hunt starts again.

package io.github.zombu4.meter121.kit

object GF256 {
    // GF(256) with the polynomial 0x11D, alpha = 2 (the firmware's l2_rs_feed)
    private val tables: Pair<IntArray, IntArray> = run {
        val exp = IntArray(512)
        val log = IntArray(256)
        var v = 1
        for (i in 0 until 255) {
            exp[i] = v
            log[v] = i
            v = v shl 1
            if ((v and 0x100) != 0) v = v xor 0x11D
        }
        for (i in 255 until 512) exp[i] = exp[i - 255]
        Pair(exp, log)
    }
    val exp: IntArray get() = tables.first
    val log: IntArray get() = tables.second

    fun mul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else tables.first[tables.second[a] + tables.second[b]]
}

object Link2Block {
    const val length = 20
    const val read = 1
    const val text = 2
    const val state = 3                                      // block types (H bits 7..6)
    const val textMax = 15                                   // answer bytes in one TEXT block
    const val tick = 0.01002                                 // the meter's TIM2 tick in seconds
    const val lose = 3                                       // bad blocks in a row before hunting again
    /** Seconds without a notification after which part of a block counts as damaged (E1h; the longest pause inside
     *  one card answer of the F-1.46 trace of 2026-12-15 was 0.451 s; companion frames.L2_QUIET). */
    const val quiet = 0.5

    /** The three Reed-Solomon syndromes (roots 1, alpha, alpha^2; firmware l2_parity) of cw[from until to]. */
    fun syndromes(cw: ByteArray, from: Int = 0, to: Int = cw.size): List<Int> =
        (0 until 3).map { k ->
            var acc = 0
            val ak = GF256.exp[k]
            for (i in from until to) acc = GF256.mul(acc, ak) xor cw[i].u8
            acc
        }

    /** The block as sent: as received when all syndromes are 0, one damaged byte corrected, else null. */
    fun correct(cw: ByteArray): ByteArray? {
        val s = syndromes(cw)
        val s0 = s[0]
        val s1 = s[1]
        val s2 = s[2]
        if (s0 == 0 && s1 == 0 && s2 == 0) return cw
        if (s0 == 0 || s1 == 0 || s2 == 0 || GF256.mul(s1, s1) != GF256.mul(s0, s2)) return null
        val d = ((GF256.log[s1] - GF256.log[s0]) % 255 + 255) % 255
        val pos = length - 1 - d
        if (!(pos >= 0 && pos < length)) return null
        val out = cw.copyOf()
        out[pos] = (out[pos].u8 xor s0).toByte()
        return if (syndromes(out) == listOf(0, 0, 0)) out else null
    }

    /** Whether the 20 bytes at cw[from] are an exact codeword of a known block type. */
    internal fun exact(cw: ByteArray, from: Int): Boolean {
        val t = cw[from].u8 shr 6
        return (t == read || t == text || t == state) && syndromes(cw, from, from + length) == listOf(0, 0, 0)
    }
}

data class Link2Stats(
    var blocks: Int = 0, var corrected: Int = 0, var lost: Int = 0, var stale: Int = 0, var readings: Int = 0,
    var meterDropped: Int = 0, var locks: Int = 0,
    var partial: Int = 0,                                    // E1h: parts of a block left L2 quiet (markPartial)
)

/** What a feed hands on: the plain bytes for the Reassembler and the rebuilt status frames with their age in seconds. */
data class Link2Output(val plain: ByteArray, val readings: List<Pair<ByteArray, Double>>)

class Link2Decoder {
    var buffer: ByteArray = ByteArray(0)
        private set
    var locked = false
        private set
    private val statsValue = Link2Stats()
    val stats: Link2Stats get() = statsValue.copy()
    private var bad = 0
    private var held: ByteArray = ByteArray(0)
    private var seq: Int? = null
    private var droppedMark: Int? = null
    // (version, 7 settings bytes, 4 id bytes, period ticks, battery)
    private var state: State? = null

    private class State(val version: Int, val st: ByteArray, val ident: ByteArray, val period: Int, val battery: Int)

    private class DecodeError(val why: String) : Exception(why)

    /** E1h: part of a block waited Link2Block.quiet (the app's link); the next 20 bytes decide whether it stays. */
    var partStale = false
        private set
    private var staleLen = 0

    /** L2 quiet passed with part of a block held while locked (E1h, companion frames.Link2.mark_partial): counted once
     *  in stats.partial; the next bytes decide whether the part stays (it and they make the next block exactly). */
    fun markPartial() {
        if (!locked || buffer.isEmpty() || partStale) return
        partStale = true
        staleLen = buffer.size
        statsValue.partial += 1
    }

    /** The link switched the decoder in or out: a stale mark no longer applies. */
    fun clearPartStale() {
        partStale = false
        staleLen = 0
    }

    /** With 20 bytes after a stale part: keep the part only when the first window is an exact codeword of a valid type
     *  whose sequence number follows the last block (the exact test alone when no block came since the lock);
     *  otherwise drop the old bytes, stay locked, and the new bytes are the next block. */
    private fun partDecide() {
        val last = seq
        val next = last == null || ((last + 1) and 0x3F) == (buffer[0].u8 and 0x3F)
        if (!(Link2Block.exact(buffer, 0) && next)) buffer = buffer.copyOfRange(staleLen, buffer.size)
        clearPartStale()
    }

    /** (plain bytes for the Reassembler, [(status frame F2, seconds before the chunk arrived)]). */
    fun feed(chunk: ByteArray): Link2Output {
        buffer += chunk
        var plain = ByteArray(0)
        val readings = ArrayList<Pair<ByteArray, Double>>()
        val l = Link2Block.length
        if (partStale) {
            if (!locked) clearPartStale() else if (buffer.size >= l) partDecide()
        }
        while (true) {
            if (!locked) {
                if (buffer.size < 2 * l) break
                if (Link2Block.exact(buffer, 0) && Link2Block.exact(buffer, l) &&
                    (buffer[l].u8 and 0x3F) == ((buffer[0].u8 + 1) and 0x3F)
                ) {
                    locked = true
                    bad = 0
                    seq = null
                    statsValue.locks += 1
                    continue
                }
                plain += buffer[0]
                buffer = buffer.copyOfRange(1, buffer.size)
                continue
            }
            if (buffer.size < l) break
            val cw = buffer.copyOfRange(0, l)
            var got: Triple<String, ByteArray, List<Pair<ByteArray, Double>>>? = null
            var fixed = Link2Block.correct(cw)
            if (fixed != null && (fixed[0].u8 shr 6) in listOf(Link2Block.read, Link2Block.text, Link2Block.state)) {
                got = try {
                    block(fixed)
                } catch (e: DecodeError) {
                    null
                }
            } else {
                fixed = null
            }
            if (fixed == null || got == null) {
                statsValue.lost += 1
                bad += 1
                held += cw
                buffer = buffer.copyOfRange(l, buffer.size)
                if (bad >= Link2Block.lose) {                 // not link 2 any more (or bytes lost): hunt again
                    buffer = held + buffer
                    held = ByteArray(0)
                    locked = false
                    bad = 0
                }
                continue
            }
            val (kind, text, reads) = got
            bad = 0
            held = ByteArray(0)
            if (!fixed.contentEquals(cw)) statsValue.corrected += 1
            statsValue.blocks += 1
            val s = fixed[0].u8 and 0x3F
            val last = seq
            if (last != null && s != (last + 1) and 0x3F) statsValue.lost += (s - last - 1) and 0x3F
            seq = s
            buffer = buffer.copyOfRange(l, buffer.size)
            if (kind == "text") plain += text else readings += reads
        }
        return Link2Output(plain, readings)
    }

    /** The bytes held while hunting (none while locked). */
    fun flush(): ByteArray {
        if (locked) return ByteArray(0)
        val out = buffer
        buffer = ByteArray(0)
        return out
    }

    private fun block(b: ByteArray): Triple<String, ByteArray, List<Pair<ByteArray, Double>>> {
        val typ = b[0].u8 shr 6
        val p = b.copyOfRange(1, 17)
        if (typ == Link2Block.text) {
            if (!(p[0].u8 <= Link2Block.textMax)) throw DecodeError("TEXT length")
            return Triple("text", p.copyOfRange(1, 1 + p[0].u8), emptyList())
        }
        if (typ == Link2Block.state) {
            state = State(
                p[0].u8, p.copyOfRange(1, 8), p.copyOfRange(8, 12), if (p[12].u8 == 0) 50 else p[12].u8,
                (p[13].u8 shl 8) or p[14].u8,
            )
            val d = droppedMark
            if (d != null) statsValue.meterDropped += (p[15].u8 - d) and 0xFF
            droppedMark = p[15].u8
            return Triple("state", ByteArray(0), emptyList())
        }
        return Triple("read", ByteArray(0), readPayload(p))
    }

    private data class Cur(val v: Int, val negzero: Boolean, val ovl: Int, val bar: Int, val bsign: Int)

    private fun readPayload(p: ByteArray): List<Pair<ByteArray, Double>> {
        val st = state
        if (st == null || p[0].u8 != st.version) {
            statsValue.stale += 1
            return emptyList()
        }
        val period = st.period.toDouble() * Link2Block.tick
        var sub = p.copyOfRange(2, 5)
        val r = p.copyOfRange(5, p.size)
        if (!(r[0].u8 == 0xE2 || r[0].u8 == 0xE3)) throw DecodeError("READ without a full first reading")
        val out = ArrayList<ByteArray>()
        var cur: Cur? = null
        var k = 0
        val slots = ArrayList<Int?>()
        while (k < r.size && r[k].u8 != 0x00) {
            val t = r[k].u8
            if (t == 0xF4) {
                if (!(k + 1 < r.size)) throw DecodeError("GAP cut")
                slots.add(r[k + 1].u8)
                k += 2
                continue
            }
            if (t == 0xF0) {
                if (!(k + 3 < r.size)) throw DecodeError("SUB cut")
                sub = r.copyOfRange(k + 1, k + 4)
                k += 4
                continue
            }
            if ((t and 0xC0) == 0x80) {
                val c = cur ?: throw DecodeError("difference without a base")
                val d = t and 0x3F
                cur = c.copy(v = c.v + (if ((d and 0x20) != 0) d - 64 else d), negzero = false)
                k += 1
            } else if (t >= 0xC0 && t <= 0xD9) {
                val c = cur
                if (c == null || !(k + 1 < r.size)) throw DecodeError("bar record")
                val x = r[k + 1].u8
                val d = x and 0x7F
                cur = c.copy(v = c.v + (if ((d and 0x40) != 0) d - 128 else d), bar = t - 0xC0, bsign = x shr 7, negzero = false)
                k += 2
            } else if (t in 0xE0..0xE3) {
                if (k + 3 >= r.size || ((t and 2) != 0 && k + 4 >= r.size)) throw DecodeError("absolute record cut")
                val v2 = r[k + 1].u8
                val v1 = r[k + 2].u8
                val v0 = r[k + 3].u8
                val a = ((v2 and 3) shl 16) or (v1 shl 8) or v0
                val neg = (v2 and 0x80) != 0
                if (cur == null && (t and 2) == 0) throw DecodeError("first reading without its bar")
                var c = cur ?: Cur(v = 0, negzero = false, ovl = 0, bar = 0, bsign = 0)
                c = c.copy(v = if (neg) -a else a, negzero = neg && a == 0, ovl = t and 1)
                k += 4
                if ((t and 2) != 0) {
                    c = c.copy(bar = r[k].u8 and 0x1F, bsign = (r[k].u8 shr 5) and 1)
                    k += 1
                }
                cur = c
            } else {
                throw DecodeError(fmt("unknown record %02X", t))
            }
            val c = cur
            if (c == null || !(Math.abs(c.v) < (1 shl 18)) || !(c.bar <= 25)) throw DecodeError("value out of range")
            out.add(frame(c, sub, st.st, st.ident))
            slots.add(null)
        }
        // ages: the last reading is p[1] ticks old; each earlier one a period (plus the gaps noted) before the next
        val gaps = ArrayList<Int>()
        var g = 0
        for (s in slots) {
            if (s != null) g += s else {
                gaps.add(g)
                g = 0
            }
        }
        val ages = DoubleArray(out.size)
        var age = p[1].u8.toDouble() * Link2Block.tick
        for (i in out.size - 1 downTo 0) {
            ages[i] = age
            age += period * (1 + gaps[i]).toDouble()
        }
        statsValue.readings += out.size
        return out.mapIndexed { i, f -> Pair(f, ages[i]) }
    }

    private fun frame(c: Cur, sub: ByteArray, st: ByteArray, ident: ByteArray): ByteArray {
        val a = Math.abs(c.v)
        val neg = c.v < 0 || c.negzero
        val f = ByteArray(19)
        f[0] = 0xF2.toByte()
        for (i in 0 until 4) f[1 + i] = ident[i]
        f[5] = (st[0].u8 or (((a shr 16) and 3) shl 6)).toByte()
        f[6] = (st[1].u8 or (c.ovl shl 7) or (if (neg) 0x40 else 0)).toByte()
        f[7] = ((a shr 8) and 0xFF).toByte()
        f[8] = (a and 0xFF).toByte()
        f[9] = st[2]
        for (i in 0 until 3) f[10 + i] = sub[i]
        f[13] = (st[3].u8 or (c.bsign shl 2)).toByte()
        f[14] = c.bar.toByte()
        for (i in 0 until 3) f[15 + i] = st[4 + i]
        f[18] = Frames.xor(f, 0, 18).toByte()
        return f
    }
}
