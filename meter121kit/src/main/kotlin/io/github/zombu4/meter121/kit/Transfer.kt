// Transfers to the meter (companion transfer.py): the file transfer of the firmware's page Ld (FEATURES.md 2.10,
// ble/bft.s) and the update protocol of the two-part bootloader (bootloader/DESIGN.md 6.3, bl_ble.s).  Port of
// Transfer.swift of the iPhone app's Meter121Kit; Swift's async functions are Kotlin suspend functions.
//
// Packet to the meter: B5 5B type seq(2) len(1) payload crc16(2), little-endian, CRC-16/CCITT-FALSE over type..payload.
// Answer: B5 5B 81 seq(2) 03 status next(2) crc16(2).  Stop and wait on page Ld; two packets in flight in the
// bootloader.  Packed (IMP-63, F-1.32 / B-1.15): START kind | 0x80 and the DATA bytes are the packed stream.

package io.github.zombu4.meter121.kit

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** A raw-deflate compressor of one piece (null: cannot); the app passes the platform's. */
typealias Deflate = (ByteArray) -> ByteArray?

/** Sends one packet to the meter. */
typealias SenderSend = suspend (ByteArray) -> Unit

/** Seconds on a monotonic clock, for the timeouts and round-trip times (Swift reads Date() for these); public for
 *  the app's link (E1h: the last notification time the card client compares with). */
fun nowSeconds(): Double = System.nanoTime() / 1e9

object Transfer {
    const val tStart = 1
    const val tData = 2
    const val tEnd = 3
    const val tStatus = 5
    const val tLeave = 0x19                               // leave page Ld as a SETUP press does (F-1.17)
    const val maxPayload = 232
    const val packedFlag = 0x80
    const val piece = 2048
    const val rawPiece = 0x8000
    const val finalDynamic = 5                            // BFINAL 1, BTYPE 2
    const val timeoutData = 5.0
    const val timeoutEnd = 120.0
    const val timeoutStart = 6.0                          // the bootloader erases before it answers START
    const val rtoMin = 1.0
    const val retries = 8
    const val kindFirmware = 0
    const val kindInstall = 1
    const val kindBootloader = 2
    const val bootVersionIndex = 0x80

    val statusText = mapOf(
        0 to "accepted", 1 to "CRC wrong", 2 to "not the expected packet", 3 to "not allowed now", 4 to "size refused",
        5 to "beyond the announced size", 0x11 to "the card could not be written", 0x12 to "length or CRC-32 wrong",
        0x13 to "not an application image", 0x14 to "the copy to EEVBlog.bin failed",
        0x15 to "EEVBlog.bin read back differs", 0x16 to "the received file could not be read back",
        0x17 to "the meter does not have one of EEVblog's bootloaders (already replaced?)",
        0x18 to "battery too low for the bootloader install: put in fresh batteries",
        0x19 to "the bootloader install failed (the file or a flash step)",
        0x1A to "the packed data was damaged (nothing was kept; send the file again)",
    )
    val bootStatusText = mapOf(
        0 to "accepted", 1 to "CRC wrong", 2 to "not the expected packet", 3 to "not allowed now", 4 to "refused",
        5 to "beyond the announced size", 0x12 to "length or CRC-32 of the written image wrong",
        0x13 to "not a firmware image", 0x16 to "flash write or check failed",
        0x17 to "the packed data was damaged (the meter stays in update mode; send it again)",
    )

    internal fun text(table: Map<Int, String>, s: Int): String = table[s] ?: s.toString()

    fun packet(type: Int, seq: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val body = bytesOf(type, seq and 0xFF, (seq shr 8) and 0xFF, payload.size) + payload
        val crc = Frames.crc16(body)
        return bytesOf(0xB5, 0x5B) + body + bytesOf(crc and 0xFF, crc shr 8)
    }

    data class Answer(val seq: Int, val status: Int, val next: Int)

    /** (seq, status, next) of a checked answer frame of type 0x81. */
    fun answer(f: ByteArray): Answer? {
        if (!(f.size >= 11 && f[2].u8 == 0x81 && f[5].u8 == 3)) return null
        return Answer(seq = f[3].u8 or (f[4].u8 shl 8), status = f[6].u8, next = f[7].u8 or (f[8].u8 shl 8))
    }

    /**
     * True when the block is what the meter's inflater takes (firmware sys/zinf.s): one final block with the dynamic
     * code, HLIT at most 286 and HDIST at most 30.
     */
    fun meterTakes(blk: ByteArray): Boolean {
        if (!(blk.size >= 3 && (blk[0].u8 and 7) == finalDynamic)) return false
        val hlit = ((blk[0].u8 shr 3) and 31) + 257
        val hdist = (blk[1].u8 and 31) + 1
        return hlit <= 286 && hdist <= 30
    }

    /** With our module firmware: packets on the way at a time.  The meter handles one, two more (480 bytes) fit its ring
     *  (bft.s BFT_RING_LEN 512). */
    const val aheadPackets = 3
    /** Update mode with our module firmware: packets on the way.  The bootloader handles one, three more (720 bytes) fit
     *  its ring (bl_ble.s RING_LEN 1024). */
    const val bootAheadPackets = 4
    const val aheadLosses = 5                             // breaks in one transfer until the rest goes one at a time
    const val aheadWait = 1.0                             // s without an answer
    const val aheadSettle = 0.3                           // s for packets on the way to be answered or dropped

    /** Bytes the meter collects before a card write (bft.s BFT_STAGE_LEN, _ZBUF_OFF). */
    private const val stage = 8192
    private const val stagePacked = 6144

    /** One final deflate block with the dynamic code for [piece] bytes 0xFF (companion transfer.py _blank_block): packers
     *  write such a piece with the fixed code, which the meter does not unpack, so empty areas would go out raw. */
    private val blankBlock = bytesOf(0xED, 0xC1, 0x81, 0x00, 0x00, 0x00, 0x00, 0x80, 0x20, 0x7F, 0xEA, 0x07, 0xF9, 0x62, 0xDB,
                                     0xB6, 0xE5, 0x08)

    /** The numbers of the DATA packets that make the meter write to the card before it answers (bft.s .Lpk_data,
     *  bft_zdata): it hears nothing meanwhile, so no packet may follow them before their answer. */
    internal fun cardWrites(stream: ByteArray, size: Int, packed: Boolean): Set<Int> {
        val out = HashSet<Int>()
        var staged = 0
        if (!packed) {
            for ((n, at) in (0 until stream.size step maxPayload).withIndex()) {
                staged += minOf(maxPayload, stream.size - at)
                if (staged > stage - maxPayload || at + maxPayload >= size) {
                    out.add(n)
                    staged = 0
                }
            }
            return out
        }
        var received = 0
        var at = 0
        while (at + 4 <= stream.size) {
            val raw = stream[at].u8 or (stream[at + 1].u8 shl 8)
            at += 4 + ((stream[at + 2].u8 or (stream[at + 3].u8 shl 8)) and rawPiece.inv())
            received += raw
            if (staged + raw > stagePacked || received == size) {
                out.add((at - 1) / maxPayload)            // the packet with the last byte of the piece
                staged = 0
            }
            staged += raw
        }
        return out
    }

    /** The packed stream: per piece raw length u16, packed length u16 (0x8000 | raw length: the raw bytes follow).
     *  [blank]: pieces of 0xFF packed too (only with our module firmware). */
    fun packStream(data: ByteArray, deflate: Deflate?, piece: Int = Transfer.piece, blank: Boolean = false): ByteArray {
        var out = ByteArray(0)
        var p = 0
        while (p < data.size) {
            val raw = data.copyOfRange(p, minOf(p + piece, data.size))
            fun u16(v: Int): ByteArray = bytesOf(v and 0xFF, v shr 8)
            val blk = deflate?.invoke(raw)
            out += if (blank && raw.size == Transfer.piece && raw.all { it == 0xFF.toByte() }) {
                u16(raw.size) + u16(blankBlock.size) + blankBlock
            } else if (blk != null && meterTakes(blk) && blk.size < raw.size) {
                u16(raw.size) + u16(blk.size) + blk
            } else {
                u16(raw.size) + u16(rawPiece or raw.size) + raw
            }
            p += piece
        }
        return out
    }

    internal fun dataPackets(stream: ByteArray): List<ByteArray> =
        (0 until stream.size step maxPayload).mapIndexed { n, i ->
            packet(tData, n, stream.copyOfRange(i, minOf(i + maxPayload, stream.size)))
        }
}

open class TransferError(val reason: String) : Exception(reason) {
    override fun equals(other: Any?): Boolean = other is TransferError && other.reason == reason
    override fun hashCode(): Int = reason.hashCode()
}

/**
 * END went out but no answer came back: its retries were used up, or the link failed while it was sent again (the meter
 * restarts half a second after it answers END, and the restart drops the link).  Whether END was accepted is then
 * decided by what the meter reports after its restart.  (equals compares the reason only: test the type with `is`.)
 */
class NoEndAnswer(reason: String) : TransferError(reason)

/**
 * Answers of one kind, pushed by the controller as frames arrive, taken by a running operation (thread-safe: an
 * operation's coroutine may run off the main thread).
 */
class AnswerQueue<T : Any> {
    private val items = ArrayDeque<T>()
    private val lock = Any()

    fun put(x: T) {
        synchronized(lock) {
            items.addLast(x)
            if (items.size > 64) items.removeFirst()
        }
    }

    fun clear() {
        synchronized(lock) { items.clear() }
    }

    val isEmpty: Boolean get() = synchronized(lock) { items.isEmpty() }

    internal fun take(): T? = synchronized(lock) { if (items.isEmpty()) null else items.removeFirst() }

    /** The next item, waiting up to `timeout` seconds (null after that, or when `cancelled` says so or the coroutine is
     *  cancelled); [look]: milliseconds between two looks. */
    suspend fun get(timeout: Double, look: Long = 10, cancelled: () -> Boolean = { false }): T? {
        val end = nowSeconds() + timeout
        while (true) {
            val x = take()
            if (x != null) return x
            if (nowSeconds() >= end || cancelled() || !currentCoroutineContext().isActive) return null
            delay(look)
        }
    }
}

data class TransferStats(
    var packets: Int = 0, var sends: Int = 0, var timeouts: Int = 0, var crcWrong: Int = 0, var resync: Int = 0,
    var stray: Int = 0,
    var waited: Double = 0.0, var slowest: Double = 0.0, var seconds: Double = 0.0,
    var startAnswered: Double? = null,
    var file: Int = 0, var sent: Int = 0,
) {
    fun text(dropped: Int = 0): String {
        val parts = mutableListOf("$packets packets in ${formatFixed(seconds, 0)} s")
        if (sent != 0 && file != 0 && sent != file) {
            parts.add("packed: $sent bytes sent for $file (${formatFixed(100.0 * sent.toDouble() / file.toDouble(), 0)} %)")
        }
        val repeats = sends - packets
        parts.add(if (repeats > 0) "$repeats sent again" else "none sent again")
        if (timeouts > 0) parts.add("$timeouts answers missing (${formatFixed(waited, 0)} s waited for them)")
        if (crcWrong > 0) parts.add("$crcWrong packets arrived damaged")
        if (resync > 0) parts.add("$resync resynchronisations")
        if (stray > 0) parts.add("$stray late answers")
        val s = startAnswered
        if (s != null) parts.add("START answered after ${formatFixed(s, 1)} s")
        parts.add("slowest answer ${formatFixed(slowest, 1)} s")
        if (dropped > 0) parts.add("$dropped received bytes damaged")
        return parts.joinToString(", ")
    }
}

/** A value behind a lock: written by a transfer running off the main thread, read by the page. */
class Locked<T>(initial: T) {
    private var v: T = initial
    private val lock = Any()
    var value: T
        get() = synchronized(lock) { v }
        set(x) = synchronized(lock) { v = x }

    fun update(f: (T) -> T) {
        synchronized(lock) { v = f(v) }
    }
}

/**
 * Runs page Ld requests and transfers over `send`, with the 0x81 answers put into `answers`.  Progress,
 * statistics and the cancel flag are behind locks: the page reads them while the transfer runs.
 * [sendAhead], only with our own Bluetooth module firmware (BluetoothModule.OWN): sends without waiting for a
 * confirmation, so several packets are on the way at a time.
 */
class Sender(private val sendAhead: SenderSend?, private val send: SenderSend) {
    constructor(send: SenderSend) : this(null, send)

    val answers = AnswerQueue<Transfer.Answer>()
    private val doneLock = Locked(0)
    private val totalLock = Locked(0)
    private val cancelledLock = Locked(false)
    private val statsLock = Any()
    private val statsValue = TransferStats()
    var done: Int
        get() = doneLock.value
        private set(x) { doneLock.value = x }
    var total: Int
        get() = totalLock.value
        private set(x) { totalLock.value = x }
    var cancelled: Boolean
        get() = cancelledLock.value
        set(x) { cancelledLock.value = x }
    val stats: TransferStats get() = synchronized(statsLock) { statsValue.copy() }
    @Volatile var timeoutData = Transfer.timeoutData
    @Volatile var timeoutEnd = Transfer.timeoutEnd
    @Volatile var timeoutStart = Transfer.timeoutStart
    internal var aheadWait = Transfer.aheadWait
    internal var aheadSettle = Transfer.aheadSettle

    private fun mutate(f: TransferStats.() -> Unit) {
        synchronized(statsLock) { statsValue.f() }
    }

    private fun resetStats() {
        synchronized(statsLock) { statsValue.copyFrom(TransferStats()) }
    }

    private fun TransferStats.copyFrom(o: TransferStats) {
        packets = o.packets; sends = o.sends; timeouts = o.timeouts; crcWrong = o.crcWrong; resync = o.resync
        stray = o.stray; waited = o.waited; slowest = o.slowest; seconds = o.seconds
        startAnswered = o.startAnswered; file = o.file; sent = o.sent
    }

    /** Added to "no answer": the page Ld must stay shown.  runBoot clears it (the bootloader shows -IAP-). */
    @Volatile private var hint = " (is \"Ld-bt\" still shown on the meter?)"

    /**
     * Send [pkt] until the answer with [seq] comes, [Transfer.retries] times at most.  [isEnd]: the packet is END, whose
     * missing answer throws [NoEndAnswer]; a send that fails after END went out once is the meter's restart (the link
     * drops with it) and throws [NoEndAnswer] at once.  Every other missing answer throws a plain [TransferError].
     */
    internal suspend fun ask(pkt: ByteArray, seq: Int, timeout: Double, isEnd: Boolean = false): Pair<Int, Int> {
        var sentOnce = false
        for (attempt in 0 until Transfer.retries) {
            answers.clear()
            try {
                send(pkt)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isEnd && sentOnce) throw NoEndAnswer("no answer to packet $seq, then the link failed (${e.message ?: e})")
                throw e
            }
            sentOnce = true
            mutate { sends += 1 }
            val sent = nowSeconds()
            val end = sent + timeout
            var answered = false
            while (nowSeconds() < end) {
                if (cancelled) throw TransferError("cancelled")
                val a = answers.get(timeout = minOf(0.5, maxOf(0.01, end - nowSeconds())), cancelled = { cancelled })
                    ?: continue
                if (a.status == 1) {
                    mutate { crcWrong += 1 }
                    answered = true
                    break
                }
                if (a.seq != seq) {
                    mutate { stray += 1 }
                    continue
                }
                val took = nowSeconds() - sent
                mutate { slowest = maxOf(slowest, took) }
                return Pair(a.status, a.next)
            }
            if (cancelled) throw TransferError("cancelled")
            if (!answered) {
                mutate {
                    timeouts += 1
                    waited += timeout
                }
            }
        }
        val text = "no answer to packet $seq$hint"
        throw if (isEnd) NoEndAnswer(text) else TransferError(text)
    }

    /** True when the meter answers a status request, i.e. it shows the page Ld. */
    suspend fun probe(timeout: Double = 1.5): Boolean {
        answers.clear()
        send(Transfer.packet(Transfer.tStatus, 0, bytesOf(0)))
        return answers.get(timeout) != null
    }

    /** Diagnosis value `index` (STATUS request): the "next" field of the answer. */
    suspend fun statusValue(index: Int, timeout: Double = 2.0): Int {
        val (status, next) = ask(Transfer.packet(Transfer.tStatus, index, bytesOf(index)), index, timeout)
        if (status != 0) throw TransferError("STATUS $index: ${Transfer.text(Transfer.statusText, status)}")
        return next
    }

    /** Leave page Ld (LEAVE, F-1.17 on): the meter goes to the next SETUP page and the readings come back. */
    suspend fun leave(timeout: Double = 2.0) {
        val (status, _) = ask(Transfer.packet(Transfer.tLeave, 0), 0, timeout)
        if (status != 0) throw TransferError("leave page Ld: ${Transfer.text(Transfer.statusText, status)}")
    }

    /**
     * The DATA packets from [first] on with up to Transfer.aheadPackets on the way (our module firmware: it loses nothing
     * and confirms no single write); [slow]: Transfer.cardWrites.  Returns the number of the first packet the meter has
     * not confirmed: all of them, or at the first missing, damaged or refused one.
     */
    private suspend fun runAhead(pkts: List<ByteArray>, first: Int, slow: Set<Int>, go: SenderSend): Int {
        answers.clear()
        var acked = first
        var sent = first
        while (acked < pkts.size) {
            while (sent < pkts.size && sent - acked < Transfer.aheadPackets && (acked until sent).none { it in slow }) {
                go(pkts[sent])
                mutate { sends += 1 }
                sent += 1
            }
            val wait = if ((acked until sent).any { it in slow }) timeoutData else aheadWait
            val t = nowSeconds()
            val a = answers.get(timeout = wait, look = 2, cancelled = { cancelled })
            if (cancelled) throw TransferError("cancelled")
            if (a == null) {
                mutate {
                    timeouts += 1
                    waited += wait
                }
                break
            }
            val took = nowSeconds() - t
            mutate { slowest = maxOf(slowest, took) }
            if (a.status == 1 || a.status == 2) {
                mutate { if (a.status == 1) crcWrong += 1 else resync += 1 }
                break
            }
            if (a.status != 0) throw TransferError("packet ${a.seq}: ${Transfer.text(Transfer.statusText, a.status)}")
            if (a.seq in acked until sent) {               // the meter takes them in order only: an answer confirms the
                acked = a.seq + 1                          // ones before it too
                done = minOf(total, acked * Transfer.maxPayload)
            } else {
                mutate { stray += 1 }
            }
        }
        if (acked < pkts.size) delay((aheadSettle * 1000).toLong())
        return acked
    }

    /**
     * Send `data` as EEVBlog.bin, or with kind 1 as the first-install file of the two-part bootloader; `deflate`
     * given (F-1.32 on): as the packed stream.  Returns the card sessions the meter had to repeat.
     */
    suspend fun run(data: ByteArray, kind: Int? = null, deflate: Deflate? = null): Int {
        val packed = deflate != null
        val stream = if (packed) Transfer.packStream(data, deflate, blank = sendAhead != null) else data
        val pkts = Transfer.dataPackets(stream)
        total = stream.size
        done = 0
        resetStats()
        mutate {
            packets = pkts.size + 2
            file = data.size
            sent = stream.size
        }
        val t0 = nowSeconds()
        try {
            var start = le32(data.size) + le32(CRC32.checksum(data))
            if (packed) {
                start += ((kind ?: 0) or Transfer.packedFlag).toByte()
            } else if (kind != null) {
                start += kind.toByte()
            }
            val t = nowSeconds()
            var (status, _) = ask(Transfer.packet(Transfer.tStart, 0, start), 0, timeoutData)
            val answeredAfter = nowSeconds() - t
            mutate { startAnswered = answeredAfter }
            if (status != 0) throw TransferError("START: ${Transfer.text(Transfer.statusText, status)}")
            var n = 0
            var losses = 0
            val slow = if (sendAhead == null) emptySet() else Transfer.cardWrites(stream, data.size, packed)
            while (n < pkts.size) {
                if (sendAhead != null && losses < Transfer.aheadLosses) {
                    n = runAhead(pkts, n, slow, sendAhead)
                    if (n == pkts.size) break
                    losses += 1                            // the packet it stopped at, by itself, then ahead again
                }
                val (s, next) = ask(pkts[n], n, timeoutData)
                if (s == 2) {
                    mutate { resync += 1 }
                    n = next
                    continue
                }
                if (s != 0) throw TransferError("packet $n: ${Transfer.text(Transfer.statusText, s)}")
                n += 1
                done = minOf(total, n * Transfer.maxPayload)
            }
            val (endStatus, info) = ask(Transfer.packet(Transfer.tEnd, pkts.size), pkts.size, timeoutEnd, isEnd = true)
            status = endStatus
            if (status == 0x14 || status == 0x15) {
                throw TransferError(
                    "${Transfer.statusText.getValue(status)}: the card holds the old EEVBlog.bin untouched or none at all; " +
                        "do not use the update keys, send the file again",
                )
            }
            if (status != 0) throw TransferError("END: ${Transfer.text(Transfer.statusText, status)}")
            return info
        } finally {
            val elapsed = nowSeconds() - t0
            mutate { seconds = elapsed }
        }
    }

    /** The version of the bootloader when the meter is in its update mode, else null. */
    suspend fun bootVersion(timeout: Double = 1.5): Version? {
        answers.clear()
        send(Transfer.packet(Transfer.tStatus, 0, bytesOf(Transfer.bootVersionIndex)))
        val a = answers.get(timeout)
        if (a == null || a.status != 0) return null
        return Version(a.next shr 8, (a.next shr 4) and 0xF, a.next and 0xF)
    }

    /**
     * The bootloader's update protocol: START (erase, then answer), DATA with two packets in flight (with our module
     * firmware, [sendAhead] given: Transfer.bootAheadPackets, sent without confirmation), END (the meter
     * checks the flash and restarts half a second after its answer).  The DATA wait follows the answer times seen
     * as TCP's does (RFC 6298), Karn's rule for packets sent again.
     */
    suspend fun runBoot(
        data: ByteArray, kind: Int = Transfer.kindFirmware, version: Int? = null, deflate: Deflate? = null,
    ) {
        hint = ""                                     // the bootloader shows -IAP-: there is no page to keep shown
        val packed = deflate != null
        val stream = if (packed) Transfer.packStream(data, deflate) else data
        val pkts = Transfer.dataPackets(stream)
        total = stream.size
        done = 0
        resetStats()
        mutate {
            packets = pkts.size + 2
            file = data.size
            sent = stream.size
        }
        val t0 = nowSeconds()
        try {
            var start = le32(data.size) + le32(CRC32.checksum(data)) + (kind or (if (packed) Transfer.packedFlag else 0)).toByte()
            if (version != null) start += le32(version)
            val t = nowSeconds()
            val (status, _) = ask(Transfer.packet(Transfer.tStart, 0, start), 0, timeoutStart)
            val answeredAfter = nowSeconds() - t
            mutate { startAnswered = answeredAfter }
            if (status != 0) throw TransferError("START: ${Transfer.text(Transfer.bootStatusText, status)}")
            var acked = 0
            var srtt: Double? = null
            var rttvar = 0.0
            var rto = timeoutData
            var resent = 0
            val window = if (sendAhead != null) Transfer.bootAheadPackets else 2
            val put = sendAhead ?: send
            while (acked < pkts.size) {
                answers.clear()
                var nextSend = acked
                var inflight = 0
                var stalled = false
                while (acked < pkts.size && !stalled) {
                    while (inflight < window && nextSend < pkts.size) {
                        put(pkts[nextSend])
                        mutate { sends += 1 }
                        nextSend += 1
                        inflight += 1
                    }
                    val waiting = nowSeconds()
                    val got = answers.get(timeout = rto, cancelled = { cancelled })
                    if (got == null) {
                        if (cancelled) throw TransferError("cancelled")
                        val waitedFor = rto
                        mutate {
                            timeouts += 1
                            waited += waitedFor
                        }
                        rto = minOf(timeoutData, 2 * rto)
                        resent = nextSend
                        stalled = true
                        break
                    }
                    val took = nowSeconds() - waiting
                    mutate { slowest = maxOf(slowest, took) }
                    if (got.seq >= resent) {
                        val s = srtt
                        if (s != null) {
                            rttvar = 0.75 * rttvar + 0.25 * Math.abs(s - took)
                            srtt = 0.875 * s + 0.125 * took
                        } else {
                            srtt = took
                            rttvar = took / 2
                        }
                        rto = minOf(timeoutData, maxOf(minOf(Transfer.rtoMin, timeoutData), srtt!! + 4 * rttvar))
                    }
                    if (got.status == 0 && got.seq >= acked) {
                        val new = maxOf(acked + 1, minOf(got.next, nextSend))
                        inflight = maxOf(0, inflight - (new - acked))
                        acked = new
                        done = minOf(total, acked * Transfer.maxPayload)
                    } else if (got.status == 0) {
                        mutate { stray += 1 }
                        inflight = maxOf(0, inflight - 1)
                    } else if (got.status == 1 || got.status == 2) {
                        if (got.status == 1) mutate { crcWrong += 1 } else mutate { resync += 1 }
                        stalled = true
                        if (got.status == 2) acked = got.next
                    } else {
                        throw TransferError("packet ${got.seq}: ${Transfer.text(Transfer.bootStatusText, got.status)}")
                    }
                }
                if (stalled) delay(300)
            }
            val (endStatus, _) = ask(Transfer.packet(Transfer.tEnd, pkts.size), pkts.size, timeoutStart, isEnd = true)
            if (endStatus != 0) throw TransferError("END: ${Transfer.text(Transfer.bootStatusText, endStatus)}")
        } finally {
            val elapsed = nowSeconds() - t0
            mutate { seconds = elapsed }
        }
    }
}

/** The four bytes of v, least significant first (the low 32 bits of v). */
fun le32(v: Long): ByteArray = ByteArray(4) { ((v shr (8 * it)) and 0xFF).toByte() }

/** The four bytes of v, least significant first. */
fun le32(v: Int): ByteArray = le32(v.toLong())

/** CRC-32 (IEEE 802.3, as zlib.crc32); values are 0..0xFFFFFFFF in a Long. */
object CRC32 {
    private val table: IntArray = IntArray(256) { i ->
        var c = i
        for (k in 0 until 8) c = if ((c and 1) != 0) (0xEDB88320.toInt() xor (c ushr 1)) else (c ushr 1)
        c
    }

    fun checksum(data: ByteArray, start: Long = 0, from: Int = 0, to: Int = data.size): Long {
        var c = start.toInt().inv()
        for (i in from until to) c = table[(c xor data[i].u8) and 0xFF] xor (c ushr 8)
        return c.inv().toLong() and 0xFFFF_FFFFL
    }
}
