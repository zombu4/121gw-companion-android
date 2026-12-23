// SD card file manager of the meter over the page Ld link: list, read, delete, info, format, and the sync to a
// folder (companion card.py; firmware ble/bftsd.s, requests 0x10..0x15 and 0x1A).  Port of Card.swift of the iPhone
// app's Meter121Kit; Swift's async functions are Kotlin suspend functions, URLs of local files are java.io.File.
//
// Answer: B5 5B 82 seq(2) len status(1) field(2) data crc16(2), len = 3 + len(data), data <= 232 bytes.  Every request
// is idempotent except DELETE; a request with no answer is sent again.  A window's CRC-32 is checked after all its
// chunks arrived; on a mismatch the chunks are fetched again, then the window is staged again.  Files are written as
// <name>.part and renamed when complete; the sync never deletes local files.

package io.github.zombu4.meter121.kit

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.cancellation.CancellationException

/** Unpack a raw deflate stream to exactly n bytes, null otherwise (the app passes the platform's). */
typealias Inflate = (ByteArray, Int) -> ByteArray?

object CardProtocol {
    const val tList = 0x10
    const val tRead = 0x11
    const val tChunk = 0x12
    const val tDelete = 0x13
    const val tInfo = 0x14
    const val tFormat = 0x15
    const val tReadZ = 0x1A
    const val tWhere = 0x1B                                  // meter API on every screen (F-1.33, ble/bfapi.s)
    const val tShow = 0x1C
    const val itemLd = 39                                    // set_item of the SETUP page Ld (set/menu.s)
    const val tAnswer = 0x82
    val formatWord: ByteArray = "FORMAT".toByteArray(Charsets.UTF_8)
    const val stOK = 0
    const val stNotNow = 3
    const val stNotFound = 0x20
    const val stName = 0x21
    const val stArg = 0x22
    const val stProtected = 0x23
    const val stCard = 0x24
    const val stNoFormat = 0x25
    val statusText = mapOf(
        0 to "accepted",
        3 to "not allowed now (a firmware transfer, a restart due or a setting being edited on the meter)",
        0x20 to "not found on the card", 0x21 to "name refused", 0x22 to "argument or value refused",
        0x23 to "protected file", 0x24 to "card error",
        0x25 to "formatting needs the two-part bootloader (EEVblog's bootloader cannot read exFAT cards)",
    )
    private val cardStep = mapOf(1 to "open", 2 to "seek", 3 to "read", 4 to "delete", 5 to "getfree / close", 6 to "format")
    const val chunk = Transfer.maxPayload                    // 232
    const val answerHead = 11                                // B5 5B 82 seq(2) len(1) status(1) field(2) .. crc16(2)
    const val answerMax = answerHead + chunk                 // 243: the largest answer (bftsd.s: 8 + 3 + 232)
    const val window = 8192
    const val windowZ = 4096
    const val listEnd = 0x8000
    const val nameCut = 0x80
    const val attrDir = 0x10
    const val attrVolume = 0x08
    const val maxName = 63
    const val sector = 512
    val protectedFiles = listOf("cal.bin", "eevblog.bin", "btload.tmp")
    val skipSync = listOf("btload.tmp")
    const val manifest = ".121gw-sync.json"

    fun describe(status: Int, field: Int = 0): String {
        var t = statusText[status] ?: fmt("status 0x%02X", status)
        if (status == stCard) t += " (step ${cardStep[field shr 8] ?: (field shr 8).toString()}, FatFs result ${field and 0xFF})"
        return t
    }

    /** An answer frame as the meter sends it (the tests' fake meter). */
    fun answerPacket(seq: Int, status: Int, field: Int = 0, data: ByteArray = ByteArray(0)): ByteArray =
        Transfer.packet(tAnswer, seq, bytesOf(status, field and 0xFF, field shr 8) + data)

    class Answer(val seq: Int, val status: Int, val field: Int, val data: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Answer && seq == other.seq && status == other.status && field == other.field && data.contentEquals(other.data)

        override fun hashCode(): Int = ((seq * 31 + status) * 31 + field) * 31 + data.contentHashCode()
    }

    fun parseAnswer(f: ByteArray): Answer? {
        if (!(f.size >= 11 && f[2].u8 == tAnswer && f[5].u8 >= 3)) return null
        return Answer(
            seq = f[3].u8 or (f[4].u8 shl 8), status = f[6].u8, field = f[7].u8 or (f[8].u8 shl 8),
            data = f.copyOfRange(9, 6 + f[5].u8),
        )
    }

    internal fun u16(v: Int): ByteArray = bytesOf(v and 0xFF, (v shr 8) and 0xFF)

    internal fun nameBytes(name: String): ByteArray {
        val raw = name.toByteArray(Charsets.UTF_8)
        return bytesOf(raw.size) + raw
    }

    fun listRequest(start: Int, most: Int? = null): ByteArray = u16(start) + (if (most != null) bytesOf(most) else ByteArray(0))

    fun readRequest(name: String, offset: Long, length: Int): ByteArray = nameBytes(name) + le32(offset) + u16(length)

    fun chunkRequest(idx: Int, size: Int? = null): ByteArray = u16(idx) + (if (size != null) bytesOf(size) else ByteArray(0))

    data class Entry(val name: String, val size: Long, val date: String, val time: String, val attr: Int, val cut: Boolean) {
        val isFile: Boolean get() = (attr and (attrDir or attrVolume)) == 0 && !cut && size != 0xFFFF_FFFFL
    }

    /** The n bytes of d at o as a little-endian unsigned number. */
    fun le(d: ByteArray, o: Int, n: Int): Long = (0 until n).fold(0L) { acc, i -> acc or (d[o + i].u8.toLong() shl (8 * i)) }

    fun parseList(field: Int, data: ByteArray): Pair<List<Entry>, Boolean> {
        val count = field and 0x7FFF
        val end = (field and listEnd) != 0
        var pos = 0
        val out = ArrayList<Entry>()
        for (i in 0 until count) {
            if (!(pos + 10 <= data.size)) throw CardError("LIST answer cut off")
            val size = le(data, pos, 4)
            val date = le(data, pos + 4, 2).toInt()
            val tm = le(data, pos + 6, 2).toInt()
            val attr = data[pos + 8].u8
            val n = data[pos + 9].u8
            pos += 10
            if (!(pos + n <= data.size)) throw CardError("LIST answer cut off")
            val name = String(data, pos, n, Charsets.ISO_8859_1)     // latin-1
            out.add(Entry(name, size, fatDate(date), fatTime(tm), attr and 0x7F, (attr and nameCut) != 0))
            pos += n
        }
        if (pos != data.size) throw CardError("LIST answer: ${data.size} bytes of data, the entries use $pos")
        return Pair(out, end)
    }

    fun listAnswer(entries: List<Entry>, end: Boolean): Pair<Int, ByteArray> {
        var data = ByteArray(0)
        for (e in entries) {
            val raw = e.name.codePoints().toArray().map { (it and 0xFF).toByte() }.toByteArray()
            data += le32(e.size) + u16(fatDateWord(e.date)) + u16(0) +
                bytesOf(e.attr or (if (e.cut) nameCut else 0), raw.size) + raw
        }
        return Pair(entries.size or (if (end) listEnd else 0), data)
    }

    internal fun fatDateWord(s: String): Int {
        val p = s.split("-").filter { it.isNotEmpty() }.mapNotNull { it.toIntOrNull() }
        return if (p.size == 3) ((p[0] - 1980) shl 9) or (p[1] shl 5) or p[2] else 0
    }

    class ReadZ(val n: Int, val crc: Long, val staged: Int, val method: Int)

    fun parseReadZ(field: Int, data: ByteArray): ReadZ {
        if (data.size != 7) throw CardError("READZ answer has ${data.size} bytes of data, expected 7")
        val crc = le(data, 0, 4)
        val staged = le(data, 4, 2).toInt()
        val method = data[6].u8
        if (!(method == 0 || method == 1) || (method == 0 && staged != field) || (method == 1 && !(staged > 0 && staged < field))) {
            throw CardError("READZ answer: method $method, $staged staged for $field bytes read")
        }
        return ReadZ(field, crc, staged, method)
    }

    fun parseRead(field: Int, data: ByteArray): Pair<Int, Long> {
        if (data.size != 4) throw CardError("READ answer has ${data.size} bytes of data, expected 4")
        return Pair(field, le(data, 0, 4))
    }

    fun parseInfo(field: Int, data: ByteArray): CardSpace {
        if (!(data.size == 8 && field != 0)) {
            throw CardError("INFO answer has ${data.size} bytes of data and $field sectors per cluster")
        }
        return CardSpace(free = le(data, 0, 4) * field * sector, total = le(data, 4, 4) * field * sector)
    }

    fun fatDate(d: Int): String {
        val y = 1980 + (d shr 9)
        val m = (d shr 5) and 15
        val day = d and 31
        return if (m in 1..12 && day in 1..31) fmt("%04d-%02d-%02d", y, m, day) else ""
    }

    fun fatTime(t: Int): String {
        val h = t shr 11
        val mi = (t shr 5) and 63
        val s = (t and 31) * 2
        return if (h < 24 && mi < 60 && s < 60) fmt("%02d:%02d:%02d", h, mi, s) else ""
    }

    private val okChars: Set<Char> = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._ -".toSet()
    private val devices: Set<String> = (listOf("CON", "PRN", "AUX", "NUL") + (1..9).map { "COM$it" } + (1..9).map { "LPT$it" }).toSet()

    /** Refuse what the meter refuses (bftsd.s). */
    fun checkName(name: String) {
        if (name.isEmpty()) throw CardError("name refused: empty", status = stName)
        if (name.any { it !in okChars }) {
            throw CardError("name refused: \"$name\" has a character the meter does not take (A-Z a-z 0-9 . _ space -)", status = stName)
        }
        if (name.contains("..") || name != name.trim { it == ' ' } || name.endsWith(".")) {
            throw CardError("name refused: \"$name\" has \"..\", a space at an end or a dot at the end", status = stName)
        }
        if (name.toByteArray(Charsets.UTF_8).size > maxName) throw CardError("name refused: longer than $maxName bytes", status = stName)
    }

    fun isProtected(name: String): Boolean = protectedFiles.contains(name.lowercase(java.util.Locale.ROOT))

    fun checkLocalName(name: String) {
        checkName(name)
        if (name == manifest || name.lowercase(java.util.Locale.ROOT).endsWith(".part")) {
            throw CardError("name \"$name\" is used by the sync itself", status = stName)
        }
        if (devices.contains(name.split(".")[0].uppercase(java.util.Locale.ROOT))) {
            throw CardError("name \"$name\" is a device name on Windows", status = stName)
        }
    }
}

class CardError(message: String, val status: Int? = null) : Exception(message) {
    override fun equals(other: Any?): Boolean = other is CardError && other.message == message && other.status == status
    override fun hashCode(): Int = (message ?: "").hashCode() * 31 + (status ?: 0)
}

/** Free and total bytes of the card. */
data class CardSpace(val free: Long, val total: Long)

/** Stop-and-wait requests of type 0x10.. over `send`; the 0x82 answer frames arrive in `answers`. */
class CardClient(internal val send: SenderSend, val answers: AnswerQueue<ByteArray>) {
    companion object {
        const val retries = 4
        val timeouts = mapOf(0x10 to 15.0, 0x11 to 30.0, 0x1A to 30.0, 0x12 to 5.0, 0x13 to 20.0, 0x14 to 30.0, 0x15 to 180.0)
    }

    internal var seq = 0
    @Volatile var cancelled = false                           // set by the page
    @Volatile var blockTime = 0.0                             // link 2: seconds of one block at the pace; 0 without link 2
    /** Bytes received on this connection (Card.chunksAhead). */
    @Volatile var received: () -> Int = { 0 }
    /** E1h (the app's card operations only): (damaged link 2 blocks so far, last notification time on nowSeconds()). */
    @Volatile var damage: (() -> Pair<Int, Double>)? = null

    /** E1h: since the send a link 2 block was damaged, a notification came after the send (part of the answer
     *  arrived) and the meter has been quiet Link2Block.quiet since: this send's answer cannot come whole. */
    private fun damagedAndQuiet(lost0: Int, tSend: Double): Boolean {
        val d = damage ?: return false
        val (lost, lastRx) = d()
        return lost > lost0 && lastRx > tSend && nowSeconds() - lastRx >= Link2Block.quiet
    }

    /** Seconds a request waits at least with link 2 on for an answer of at most [answer] bytes: twice its TEXT blocks
     *  (15 bytes each) at the block pace, plus a second; 0 without link 2. */
    fun l2Wait(answer: Int = CardProtocol.answerMax): Double {
        if (blockTime <= 0.0) return 0.0
        val blocks = (answer + Link2Block.textMax - 1) / Link2Block.textMax
        return 2.0 * blocks * blockTime + 1.0
    }

    /** (status, field, data) of the answer; CardError after `retries` sends without one.  [answer]: the most bytes the
     *  answer can have (GitHub issue 49: a small piece waits for its own blocks with link 2 on, not the largest answer's).
     *  [early] (E1h, only the careful CHUNK and LIST, which are safe to repeat): with [damage] set, the wait of a send
     *  ends as soon as its answer is known damaged and the meter has been quiet Link2Block.quiet, not at the timeout. */
    suspend fun request(
        type: Int, payload: ByteArray = ByteArray(0), timeout: Double? = null, retries: Int = CardClient.retries,
        answer: Int = CardProtocol.answerMax, early: Boolean = false,
    ): Triple<Int, Int, ByteArray> {
        val t = maxOf(timeout ?: timeouts[type] ?: 10.0, l2Wait(answer))
        val watch = early && damage != null
        seq = (seq + 1) and 0xFFFF
        val mySeq = seq
        val pkt = Transfer.packet(type, mySeq, payload)
        for (attempt in 0 until retries) {
            answers.clear()
            val lost0 = if (watch) damage?.invoke()?.first ?: 0 else 0   // before the send: a loss during the write counts
            send(pkt)
            val tSend = nowSeconds()
            val end = tSend + t
            while (nowSeconds() < end) {
                if (cancelled) throw CardError("cancelled")
                val f = answers.get(timeout = minOf(if (watch) 0.05 else 0.5, maxOf(0.01, end - nowSeconds())),
                                    cancelled = { cancelled })
                if (f == null) {
                    if (watch && damagedAndQuiet(lost0, tSend)) break    // E1h: send again now
                    continue
                }
                val a = CardProtocol.parseAnswer(f)
                if (a == null || a.seq != mySeq) {
                    if (watch && answers.isEmpty && damagedAndQuiet(lost0, tSend)) break
                    continue
                }
                return Triple(a.status, a.field, a.data)
            }
            if (cancelled) throw CardError("cancelled")
        }
        throw CardError("no answer from the meter (is \"Ld-bt\" still shown on it?)")
    }

    /** (field, data) of an accepted request; CardError with the meter's reason otherwise. */
    suspend fun ok(
        type: Int, payload: ByteArray = ByteArray(0), timeout: Double? = null, retries: Int = CardClient.retries,
    ): Pair<Int, ByteArray> {
        val (status, field, data) = request(type, payload, timeout, retries)
        if (status != 0) throw CardError(CardProtocol.describe(status, field), status = status)
        return Pair(field, data)
    }
}

data class CardFile(val name: String, val size: Long, val date: String, val time: String) {
    val id: String get() = name
}

data class SyncResult(
    var copied: Int = 0, var unchanged: Int = 0, var bytes: Long = 0,
    val skipped: MutableList<String> = mutableListOf(),
)

data class CarefulStats(var pieces: Int = 0, var again: Int = 0, val sizes: MutableMap<Int, Int> = mutableMapOf())

/** plain: READZ windows that never unpacked to their CRC-32 and were read plain (ZF-5). */
data class PackedStats(var read: Long = 0, var fetched: Long = 0, var plain: Int = 0)

/** [careful]: the old module with its original firmware; [ahead]: the old module with our own firmware (BluetoothModule),
 *  which loses nothing: chunksAhead, the next piece asked for when [aheadBytes] of the answer before it are here
 *  (BluetoothModule.aheadBytes). */
class Card(
    private val c: CardClient,
    private val careful: Boolean = false,
    packed: Boolean? = false,
    private var ahead: Boolean = false,
    private val aheadBytes: Int = AHEAD_BYTES,
    private val inflate: Inflate? = null,
) {
    companion object {
        const val chunkRetries = 8
        const val windowTries = 3
        const val chunkPasses = 2
        const val carefulListMax = 4
        const val carefulRetries = 12
        val carefulSizes = listOf(16, 32, 64, 128)
        const val carefulStart = 32
        const val carefulGrow = 4
        const val carefulWaitRTT = 3.0
        const val carefulWaitMin = 0.5
        const val carefulWaitStart = 2.0
        const val carefulRTTKeep = 8
        const val probeWait = 3.0
        const val AHEAD_BYTES = 180            // chunksAhead: so much of an answer is here when the next is asked for
        const val AHEAD_HELD = 1               // the same with our module offering an MTU over 23: it holds a request
                                               // until the meter has sent its last byte (ble-module src/uart.c)
        private const val aheadLook = 0.004    // s between two looks at the bytes that came
        private const val aheadLosses = 5      // so often an early request goes wrong before a card operation stops them
    }

    /** true: READZ (F-1.32 on); false: READ; null: not known, the first read asks READZ once. */
    var packed: Boolean? = if (inflate == null) false else packed
        private set
    private var losses = 0
    internal var aheadWait = 1.0               // s without an expected answer: the missing pieces one by one
    private var size = carefulStart
    private val rtts = ArrayList<Double>()
    private var most = carefulListMax
    val carefulStats = CarefulStats()
    val packedStats = PackedStats()

    // MARK: listing

    suspend fun listEntries(): List<CardProtocol.Entry> {
        val out = ArrayList<CardProtocol.Entry>()
        var start = 0
        while (true) {
            val (field, data) = if (careful) carefulListPage(start) else c.ok(CardProtocol.tList, CardProtocol.listRequest(start))
            val (entries, end) = CardProtocol.parseList(field, data)
            out += entries
            if (end) return out
            if (entries.isEmpty() || out.size > 0x7FFF) {
                throw CardError("LIST did not advance (${out.size} entries, none new after $start)")
            }
            start += entries.size
        }
    }

    private suspend fun carefulListPage(start: Int): Pair<Int, ByteArray> {
        for (attempt in 0 until carefulRetries) {
            val t0 = nowSeconds()
            val r = try {
                c.request(
                    CardProtocol.tList, CardProtocol.listRequest(start, most = most),
                    timeout = if (rtts.isEmpty()) CardClient.timeouts.getValue(CardProtocol.tList) else carefulWait(), retries = 1,
                    early = true,
                )
            } catch (e: Exception) {
                if (e is CancellationException || c.cancelled) throw e
                carefulStats.again += 1
                most = maxOf(1, most / 2)
                continue
            }
            val (status, field, data) = r
            if (status != 0) throw CardError(CardProtocol.describe(status, field), status = status)
            noteRTT(nowSeconds() - t0)
            return Pair(field, data)
        }
        throw CardError("no answer from the meter (is \"Ld-bt\" still shown on it?)")
    }

    suspend fun list(): List<CardFile> =
        listEntries().filter { it.isFile }.map { CardFile(it.name, it.size, it.date, it.time) }

    suspend fun info(): CardSpace {
        val (field, data) = c.ok(CardProtocol.tInfo)
        return CardProtocol.parseInfo(field, data)
    }

    /** Format the card as exFAT (F-1.09 on with the two-part bootloader): sent once, the answer comes when done. */
    suspend fun format() {
        val (status, field, _) = c.request(CardProtocol.tFormat, CardProtocol.formatWord, retries = 1)
        if (status == CardProtocol.stNotNow) {
            throw CardError(
                "format refused: the meter's firmware is older than F-1.09 and does not know this command, or a " +
                    "firmware transfer is running",
                status = status,
            )
        }
        if (status != 0) throw CardError("format refused: " + CardProtocol.describe(status, field), status = status)
    }

    suspend fun delete(name: String) {
        CardProtocol.checkName(name)
        if (CardProtocol.isProtected(name)) {
            throw CardError("$name is protected: the meter needs it", status = CardProtocol.stProtected)
        }
        val pkt = CardProtocol.nameBytes(name)
        for (attempt in 0 until CardClient.retries) {
            val r = try {
                c.request(CardProtocol.tDelete, pkt, retries = 1)
            } catch (e: Exception) {
                if (e is CancellationException || attempt == CardClient.retries - 1 || c.cancelled) throw e
                continue
            }
            val status = r.first
            val field = r.second
            if (status == CardProtocol.stNotFound && attempt > 0) return    // an earlier send was done, its answer lost
            if (status != 0) throw CardError(CardProtocol.describe(status, field), status = status)
            return
        }
    }

    // MARK: reading

    private fun noteRTT(t: Double) {
        rtts.add(t)
        if (rtts.size > carefulRTTKeep) rtts.removeAt(0)
    }

    private fun carefulWait(): Double {
        val m = rtts.maxOrNull() ?: return carefulWaitStart
        return minOf(CardClient.timeouts.getValue(CardProtocol.tChunk), maxOf(carefulWaitMin, carefulWaitRTT * m))
    }

    internal suspend fun chunks(n: Int): ByteArray {
        if (careful) return carefulChunks(n)
        val buf = ByteArrayOutputStream()
        val size = CardProtocol.chunk
        val early = if (ahead) chunksAhead(n) else emptyMap()
        for (idx in 0 until ((n + size - 1) / size)) {
            val want = minOf(size, n - idx * size)
            val here = early[idx]
            if (here != null) {
                buf.write(here)
                continue
            }
            var got = false
            for (attempt in 0 until chunkRetries) {
                val r = try {
                    c.request(CardProtocol.tChunk, CardProtocol.chunkRequest(idx), retries = 1)
                } catch (e: Exception) {
                    if (e is CancellationException || c.cancelled) throw e
                    continue
                }
                val (status, field, data) = r
                if (status != 0) throw CardError("chunk $idx: ${CardProtocol.describe(status, field)}", status = status)
                if (field == idx && data.size == want) {
                    buf.write(data)
                    got = true
                    break
                }
            }
            if (!got) throw CardError("chunk $idx did not arrive")
        }
        return buf.toByteArray()
    }

    /** The staged pieces with our module firmware, each asked for when aheadBytes of the answer before it are here.  The
     *  meter answers a request at once and drops an answer that finds its queue still holding the one before (121GW
     *  firmware ble/usart.s ble_tx_queue_put): with AHEAD_BYTES the meter has sent all of the answer by then and only the
     *  module still holds the rest; with AHEAD_HELD (our module offering an MTU over 23) the module holds the request
     *  until the meter has sent its last byte.  Ends at the first piece that does not come or is wrong (chunks asks for the missing ones one by one); after
     *  aheadLosses of them no more pieces are asked for early. */
    private suspend fun chunksAhead(n: Int): Map<Int, ByteArray> {
        val size = CardProtocol.chunk
        val count = (n + size - 1) / size
        val got = HashMap<Int, ByteArray>()
        val waiting = HashMap<Int, Int>()
        var idx = 0
        c.answers.clear()
        var base = c.received()                            // bytes from the meter before the answer that comes now
        var end = nowSeconds() + aheadWait
        while (got.size < count) {
            if (c.cancelled) throw CardError("cancelled")
            if (idx < count && (waiting.isEmpty() || waiting.size == 1 && c.received() - base >= aheadBytes)) {
                c.seq = (c.seq + 1) and 0xFFFF
                waiting[c.seq] = idx
                c.send(Transfer.packet(CardProtocol.tChunk, c.seq, CardProtocol.chunkRequest(idx)))
                idx += 1
            }
            val a = c.answers.get(timeout = aheadLook, look = 2)?.let { CardProtocol.parseAnswer(it) }
            val at = a?.let { waiting.remove(it.seq) }
            if (a != null && at != null) {
                if (a.status == 0 && a.field == at && a.data.size == minOf(size, n - at * size)) {
                    got[at] = a.data
                    base += CardProtocol.answerHead + a.data.size
                    end = nowSeconds() + aheadWait
                    continue
                }
                end = 0.0
            }
            if (nowSeconds() >= end) {
                losses += 1
                ahead = losses < aheadLosses
                break
            }
        }
        return got
    }

    private suspend fun carefulChunks(n: Int): ByteArray {
        val buf = ByteArrayOutputStream()
        var good = 0
        val sizes = carefulSizes
        while (buf.size() < n) {
            val pos = buf.size()
            var sz = size
            var want = minOf(sz, n - pos)
            var idx = pos / sz
            var data: ByteArray? = null
            for (attempt in 0 until carefulRetries) {
                val t0 = nowSeconds()
                var status: Int? = null
                var field = 0
                var d = ByteArray(0)
                try {
                    val r = c.request(CardProtocol.tChunk, CardProtocol.chunkRequest(idx, size = sz), timeout = carefulWait(), retries = 1,
                                      answer = CardProtocol.answerHead + sz, early = true)
                    status = r.first
                    field = r.second
                    d = r.third
                } catch (e: Exception) {
                    if (e is CancellationException || c.cancelled) throw e
                }
                if (status != null && status != 0) {
                    throw CardError("chunk $idx ($sz bytes): ${CardProtocol.describe(status, field)}", status = status)
                }
                if (status == 0 && field == idx && d.size == want) {
                    noteRTT(nowSeconds() - t0)
                    data = d
                    break
                }
                carefulStats.again += 1
                good = 0
                if (sz > sizes[0]) {
                    sz = sizes[sizes.indexOf(sz) - 1]
                    size = sz
                    want = minOf(sz, n - pos)
                    idx = pos / sz
                }
            }
            if (data == null) throw CardError("chunk at byte $pos ($sz bytes) did not arrive")
            buf.write(data)
            carefulStats.pieces += 1
            carefulStats.sizes[sz] = (carefulStats.sizes[sz] ?: 0) + 1
            good += 1
            if (good >= carefulGrow && sz < sizes.last()) {
                val bigger = sizes[sizes.indexOf(sz) + 1]
                if (buf.size() % bigger == 0) {
                    size = bigger
                    good = 0
                }
            }
        }
        return buf.toByteArray()
    }

    val window: Int get() = if (packed == false) CardProtocol.window else CardProtocol.windowZ

    private suspend fun probePacked(name: String, offset: Long, length: Int) {
        try {
            c.request(CardProtocol.tReadZ, CardProtocol.readRequest(name, offset, length), timeout = probeWait, retries = 1)
            packed = true
        } catch (e: Exception) {
            if (e is CancellationException || c.cancelled) throw e
            packed = false
        }
    }

    /** Up to `length` (<= window) bytes of the file from `offset`, checked against the CRC-32 the meter gave.  A READZ
     *  window that does not unpack to its CRC-32 in windowTries stagings is read plain (READ + CHUNK): firmware
     *  F-1.32 .. F-1.46 built the fixed deflate code of literals 144..255 from 286 lengths instead of 288 (ZF-1). */
    suspend fun readWindow(name: String, offset: Long, length: Int): ByteArray {
        require(length > 0 && length <= window) { "window length 1..$window" }
        if (packed == null) probePacked(name, offset, length)
        if (packed == true) {
            readWindowZ(name, offset, length)?.let { return it }
            packedStats.plain++
            if (c.cancelled) throw CardError("cancelled")          // a cancel during the stagings sends no READ
        }
        for (attempt in 0 until windowTries) {
            val (field, d) = c.ok(CardProtocol.tRead, CardProtocol.readRequest(name, offset, length))
            val (n, crc) = CardProtocol.parseRead(field, d)
            if (n == 0) return ByteArray(0)
            if (n > length) throw CardError("READ staged $n bytes, more than the $length asked")
            for (pass in 0 until chunkPasses) {
                val data = chunks(n)
                if (CRC32.checksum(data) == crc) return data
            }
        }
        throw CardError("CRC-32 of $name at offset $offset did not match after $windowTries tries")
    }

    /** The window unpacked and checked, or null when windowTries stagings never matched its CRC-32. */
    private suspend fun readWindowZ(name: String, offset: Long, length: Int): ByteArray? {
        for (attempt in 0 until windowTries) {
            val (field, d) = c.ok(CardProtocol.tReadZ, CardProtocol.readRequest(name, offset, length))
            val z = CardProtocol.parseReadZ(field, d)
            if (z.n == 0) return ByteArray(0)
            if (z.n > length) throw CardError("READZ read ${z.n} bytes, more than the $length asked")
            for (pass in 0 until chunkPasses) {
                val staged = chunks(z.staged)
                val data = if (z.method == 0) staged else inflate?.invoke(staged, z.n)
                if (data != null && data.size == z.n && CRC32.checksum(data) == z.crc) {
                    packedStats.read += z.n.toLong()
                    packedStats.fetched += z.staged.toLong()
                    return data
                }
            }
        }
        return null
    }

    /** Read `size` bytes of the file through `write` in checked windows; progress(done) after each. */
    suspend fun readFile(name: String, size: Long, write: (ByteArray) -> Unit, progress: ((Long) -> Unit)? = null): Long {
        var offset = 0L
        while (offset < size) {
            val data = readWindow(name, offset, minOf(window.toLong(), size - offset).toInt())
            if (data.isEmpty()) throw CardError("$name is shorter than listed ($offset of $size bytes)")
            write(data)
            offset += data.size
            progress?.invoke(offset)
        }
        return offset
    }

    /** Copy a card file into `folder` (.part, then renamed); returns the local file. */
    suspend fun download(name: String, folder: File, size: Long? = null, progress: ((Long, Long) -> Unit)? = null): File {
        CardProtocol.checkLocalName(name)
        var known = size
        if (known == null) {
            val f = list().firstOrNull { it.name.lowercase(java.util.Locale.ROOT) == name.lowercase(java.util.Locale.ROOT) }
                ?: throw CardError("$name is not on the card", status = CardProtocol.stNotFound)
            known = f.size
        }
        val total: Long = known
        Files.createDirectories(folder.toPath())
        val path = File(folder, name)
        val part = File(folder, "$name.part")
        part.writeBytes(ByteArray(0))
        try {
            FileOutputStream(part).use { h ->
                readFile(name, total, { h.write(it) }, progress?.let { p -> { done: Long -> p(done, total) } })
            }
            if (path.exists()) Files.delete(path.toPath())
            Files.move(part.toPath(), path.toPath())
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
        return path
    }

    // MARK: sync

    private data class Rec(val size: Long, val date: String, val time: String)

    /** The manifest of a folder: file name to size, date and time of the copy; empty when it is missing or damaged. */
    private fun readManifest(file: File): MutableMap<String, Rec> {
        val out = LinkedHashMap<String, Rec>()
        try {
            val top = Json.parse(file.readText(Charsets.UTF_8)) as? Map<*, *> ?: return out
            val files = top["files"] as? Map<*, *> ?: return out
            for ((k, v) in files) {
                val m = v as? Map<*, *> ?: return LinkedHashMap()
                val size = m["size"] as? Long ?: return LinkedHashMap()
                val date = m["date"] as? String ?: return LinkedHashMap()
                val time = m["time"] as? String ?: return LinkedHashMap()
                out[k as String] = Rec(size, date, time)
            }
        } catch (e: Exception) {
            return LinkedHashMap()
        }
        return out
    }

    private fun writeManifest(file: File, done: Map<String, Rec>) {
        val files = done.mapValues { (_, r) -> mapOf("size" to r.size, "date" to r.date, "time" to r.time) }
        val text = Json.encodePretty(mapOf("files" to files))
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun localNameUsable(name: String): Boolean =
        try {
            CardProtocol.checkLocalName(name)
            true
        } catch (e: CardError) {
            false
        }

    /**
     * Copy the card's new or changed files into `folder` (the manifest records size, date and time of every file
     * copied); local files are never deleted.
     */
    suspend fun sync(folder: File, progress: ((Long, Long) -> Unit)? = null): SyncResult {
        Files.createDirectories(folder.toPath())
        val mpath = File(folder, CardProtocol.manifest)
        val done = readManifest(mpath)
        val todo = ArrayList<CardProtocol.Entry>()
        val r = SyncResult()
        for (f in listEntries()) {
            if (!(f.isFile && localNameUsable(f.name) && !CardProtocol.skipSync.contains(f.name.lowercase(java.util.Locale.ROOT)))) {
                r.skipped.add(f.name)
                continue
            }
            val local = File(folder, f.name)
            val localSize: Long? = if (local.exists()) local.length() else null
            if (done[f.name] == Rec(f.size, f.date, f.time) && localSize == f.size) {
                r.unchanged += 1
            } else {
                todo.add(f)
            }
        }
        val total = todo.fold(0L) { acc, e -> acc + e.size }
        var base = 0L
        for (f in todo) {
            val b = base
            download(f.name, folder, f.size, progress?.let { p -> { d: Long, _: Long -> p(b + d, total) } })
            base += f.size
            done[f.name] = Rec(f.size, f.date, f.time)
            writeManifest(mpath, done)
        }
        r.copied = todo.size
        r.bytes = total
        return r
    }
}

/** The meter API's WHERE answer (F-1.33 on, ble/bfapi.s): dial position, function, SETUP page, edit state and flags. */
data class MeterWhere(val dial: Int, val mode: Int, val item: Int, val edit: Int, val flags: Int) {
    /** Flag bit 0: page Ld owns the link. */
    val onLd: Boolean get() = flags and 1 != 0

    /** Why the meter refuses SHOW in this state (the refusals of ble/bfapi.s api_request), or null. */
    val refusal: String?
        get() {
            for ((bit, text) in listOf(6 to "it restarts for an install", 3 to "it is in calibration mode", 1 to "it is logging",
                                       2 to "it shows the MEM view", 5 to "it was just switched on (wait 2 s)")) {
                if (flags shr bit and 1 != 0) return text
            }
            return if (edit != 0) "a SETUP page is being changed on it" else null
        }

    companion object {
        fun of(data: ByteArray): MeterWhere? {
            if (data.size < 5) return null
            val u = data.map { it.toInt() and 0xFF }
            return MeterWhere(u[0], u[1], u[2], u[3], u[4])
        }
    }
}
