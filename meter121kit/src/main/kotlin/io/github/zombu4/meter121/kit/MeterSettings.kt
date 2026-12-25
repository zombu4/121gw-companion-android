// The meter's SETUP settings over the page Ld link: read all, change one (GET / PUT of firmware ble/bftset.s;
// companion settings.py).  Port of MeterSettings.swift of the iPhone app's Meter121Kit.
//
//     0x16 GET    -                   answer: field = count, data = id:u16 value:u8 entries
//     0x17 PUT    id:u16 value:u8     answer: field = id, data = the value now in effect
// F-1.33 on: GET start:u8 max:u8 flags:u8 = 1 answers id:u16 value:u16 entries, and PUT id:u16 value:u16.
// The id 0x020 is one byte with five fields (REL view, trigger, clock, anti-hunting, clamp), shown as rows 0x120..0x520; a
// change of one row is a read-modify-write here.  Every PUT is compared with its answer and read back.

package io.github.zombu4.meter121.kit

import kotlin.coroutines.cancellation.CancellationException

data class SettingDef(
    val id: Int, val wire: Int,
    val code: String, val name: String,
    val min: Int, val max: Int,
    val choices: List<String>?,
    val shift: Int = 0, val mask: Int = 0xFF,
    val wide: Boolean = false,
)

data class SettingItem(
    val id: Int,
    val code: String, val tag: String, val name: String,
    val value: Int, val min: Int, val max: Int,
    val choices: List<String>?,
    val text: String,
    val texts: List<String>?,          // the text of every value min..max (null: too many values)
    val unit: String?,
    val scale: Double,
)

/** The settings of the meter and the logging interval In, which has no row. */
data class SettingsRead(val items: List<SettingItem>, val interval: Int?)

object MeterSettings {
    const val tGet = 0x16
    const val tPut = 0x17
    const val b20 = 0x020
    const val huntID = 0x420
    const val clampID = 0x520
    const val buzzerID = 0x01E
    const val contID = 0x014
    const val intervalID = 0x018                  // logging interval In (not in the table)
    const val changeID = 0x022                    // threshold Ch
    const val intervalMax = 999
    const val getPageFirst = 8
    const val getRetries = 8
    const val getPageWait = 3.0
    const val textsMax = 101
    val units: Map<String, Pair<String, Double>> = mapOf("Ch" to Pair("", 1.0), "th" to Pair("ohm", 1.0), "HY" to Pair("ohm", 0.1))

    private fun s(
        id: Int, code: String, name: String, lo: Int, hi: Int, choices: List<String>? = null,
        wire: Int? = null, shift: Int = 0, mask: Int = 0xFF, wide: Boolean = false,
    ): SettingDef = SettingDef(id, wire ?: id, code, name, lo, hi, choices, shift, mask, wide)

    /** bftset.s bfs_tab, in its order. */
    val table: List<SettingDef> = listOf(
        s(0x00F, "tc", "Thermocouple type (TEMP)", 0, 5, listOf("K", "J", "T", "N", "R", "S")),
        s(0x010, "item 0", "Temperature unit", 0, 1, listOf("degF", "degC")),
        s(0x011, "r", "dBm reference (ACV)", 0, 3, listOf("600 ohm", "50 ohm", "75 ohm", "dBV")),
        s(0x013, "dSP", "Display level", 0, 1, listOf("1 (steadiest)", "2 (quicker)")),
        s(0x014, "item 10", "Continuity threshold (BEEP)", 0, 17),
        s(0x015, "bt", "Bluetooth frame rate", 0, 3, listOf("2 per second", "4 per second", "10 per second", "20 per second")),
        s(0x2D8, "btOn", "Bluetooth at power-on", 0, 1, listOf("off", "on")),   // F-1.54 on (issue 51)
        s(0x016, "item 2", "Auto power-off disabled", 0, 1, listOf("no", "yes")),
        s(0x02B, "APO", "Auto power-off time", 0, 3, listOf("30 min", "1 min", "15 min", "60 min")),
        s(0x02C, "CHIrP", "Diode contact chirp (DIODE)", 0, 1, listOf("off", "on")),
        s(0x017, "bL", "Backlight auto-off", 0, 100),
        s(0x01A, "item 4", "LCD contrast", 10, 17),
        s(0x01B, "item 11", "VA burden \"bd\"", 0, 1, listOf("off", "on")),
        s(0x01E, "item 3", "Buzzer", 0, 2, listOf("off", "on", "quiet (keys silent)")),
        s(0x120, "rEL", "REL display", 0, 1, listOf("difference", "percent"), wire = b20, shift = 0, mask = 0x01),
        s(0x220, "tr", "Logging trigger", 0, 2, listOf("interval", "on change", "on limit verdict"), wire = b20, shift = 1, mask = 0x03),
        s(0x320, "CL", "Clock", 0, 1, listOf("24 hour", "12 hour"), wire = b20, shift = 3, mask = 0x01),
        s(0x420, "HUnt", "Capacitance anti-hunting", 0, 1, listOf("off", "on"), wire = b20, shift = 4, mask = 0x01),
        s(
            0x520, "CLP", "Current clamp ratio (DCV, ACV, DCmV, ACmV show amps)", 0, 4,
            listOf("off", "1 mV/A", "10 mV/A", "100 mV/A", "1 V/A"), wire = b20, shift = 5, mask = 0x07,
        ),   // F-1.35 on (issue 39)
        s(0x021, "bH", "Continuity beep hold (BEEP)", 0, 3, listOf("100 ms", "50 ms", "25 ms", "off (15 ms)")),
        s(0x022, "Ch", "Logging change threshold", 1, 255),
        s(0x023, "bAt", "Battery type", 0, 1, listOf("alkaline (4.1 V)", "NiMH (4.7 V)")),
        s(0x028, "LP", "Current loop view (DC mA)", 0, 2, listOf("off", "4-20 mA", "0-20 mA")),
        s(0x029, "Pt", "RTD temperature view (ohm)", 0, 2, listOf("off", "Pt100", "Pt1000")),
        s(0x02A, "BAT", "Battery voltage trim", 50, 150),
        s(0x02F, "HY", "Continuity hysteresis, user codes (BEEP)", 1, 250),
        s(0x02D, "th", "Continuity threshold, user codes (BEEP)", 1, 500, wide = true),
    )
    val byID: Map<Int, SettingDef> = table.associateBy { it.id }

    fun parseGet(count: Int, data: ByteArray, wide: Boolean = false): List<Pair<Int, Int>> {
        val size = if (wide) 4 else 3
        if (data.size != size * count) {
            throw CardError("GET answer: $count entries but ${data.size} bytes of data")
        }
        return (0 until data.size step size).map { i ->
            Pair(
                data[i].u8 or (data[i + 1].u8 shl 8),
                if (wide) data[i + 2].u8 or (data[i + 3].u8 shl 8) else data[i + 2].u8,
            )
        }
    }

    fun getAnswer(pairs: List<Pair<Int, Int>>, wide: Boolean = false): Pair<Int, ByteArray> {
        var data = ByteArray(0)
        for ((i, v) in pairs) {
            data += bytesOf(i and 0xFF, i shr 8) + (if (wide) bytesOf(v and 0xFF, v shr 8) else bytesOf(v))
        }
        return Pair(pairs.size, data)
    }

    fun putRequest(wire: Int, value: Int, wide: Boolean = false): ByteArray =
        bytesOf(wire and 0xFF, wire shr 8) + (if (wide) bytesOf(value and 0xFF, value shr 8) else bytesOf(value))

    fun parsePut(wire: Int, field: Int, data: ByteArray, wide: Boolean = false): Int {
        val n = if (wide) 2 else 1
        if (!(field == wire && data.size == n)) {
            throw CardError(fmt("PUT answer for id 0x%03X with %d bytes of data, expected 0x%03X and %d", field, data.size, wire, n))
        }
        return if (wide) data[0].u8 or (data[1].u8 shl 8) else data[0].u8
    }

    fun field(s: SettingDef, raw: Int): Int = if (s.wide) raw else (raw shr s.shift) and s.mask

    fun merge(s: SettingDef, raw: Int, value: Int): Int =
        if (s.wide) value else (raw and (s.mask shl s.shift).inv() and 0xFF) or ((value and s.mask) shl s.shift)

    fun text(s: SettingDef, v: Int): String {
        if (!(v >= s.min && v <= s.max)) return "invalid ($v)"
        val c = s.choices
        if (c != null) return c[v]
        if (s.code == "bL") return if (v == 0) "off" else if (v == 1) "30 s" else "${v - 1} min"
        if (s.id == contID) return Display.beepText[v]
        if (s.id == 0x01A) return "Lcd-${v - 10}"
        if (s.code == "BAT") return formatFixed((v - 100).toDouble() * 0.2, 1, plus = true) + " %"
        if (s.code == "HY") return formatFixed(v.toDouble() / 10, 1) + " ohm"
        if (s.code == "th") return "$v ohm"
        return v.toString()
    }

    fun tag(s: SettingDef): String = if (s.code.startsWith("item ")) "page " + s.code.drop(5) else s.code

    fun texts(s: SettingDef): List<String>? {
        if (s.max - s.min + 1 > textsMax || units[s.code] != null) return null
        return (s.min..s.max).map { text(s, it) }
    }

    fun item(s: SettingDef, raw: Int): SettingItem {
        val v = field(s, raw)
        val u = units[s.code]
        return SettingItem(
            id = s.id, code = s.code, tag = tag(s), name = s.name, value = v, min = s.min, max = s.max,
            choices = s.choices, text = text(s, v), texts = texts(s), unit = u?.first, scale = u?.second ?: 1.0,
        )
    }
}

/**
 * Read and change the meter's settings.  `hunt` (F-1.16), `quiet` (F-1.24), `paged` (old module, F-1.25),
 * `userCont` (F-1.33), `clamp` (F-1.35): what the connected firmware knows.
 */
class SettingsClient(
    private val c: CardClient,
    private val hunt: Boolean = true,
    private val quiet: Boolean = true,
    private val paged: Boolean = false,
    private val userCont: Boolean = true,
    private val clamp: Boolean = true,
) {
    fun rows(): List<SettingDef> =
        MeterSettings.table.mapNotNull { d ->
            var s = d
            if (s.id == MeterSettings.huntID && !hunt) return@mapNotNull null
            if (s.id == MeterSettings.clampID && !clamp) return@mapNotNull null   // older firmware refuses 0x020 values above 31
            if (s.id == MeterSettings.buzzerID && !quiet) {
                s = s.copy(max = 1, choices = s.choices!!.take(2))
            }
            if (!userCont) {
                if (s.wide) return@mapNotNull null
                if (s.id == MeterSettings.contID) s = s.copy(max = 15)
            }
            s
        }

    /**
     * wire id -> value as the meter reports; ids the table does not know are dropped, except the logging interval (the
     * two-byte answer of F-1.33 on carries it, `read()` hands it on; there is no row for it).
     */
    suspend fun rawAll(): Map<Int, Int> {
        val known = (MeterSettings.table.map { it.wire } + MeterSettings.intervalID).toSet()
        val pairs: List<Pair<Int, Int>>
        if (paged) {
            pairs = pagedGet()
        } else if (userCont) {
            val (field, data) = c.ok(MeterSettings.tGet, bytesOf(0, 255, 1))
            if ((field and 0x8000) == 0) {
                throw CardError(fmt("GET: the meter did not answer every setting (field 0x%04X)", field))
            }
            pairs = MeterSettings.parseGet(field and 0x7FFF, data, wide = true)
        } else {
            val (field, data) = c.ok(MeterSettings.tGet)
            pairs = MeterSettings.parseGet(field, data)
        }
        val out = LinkedHashMap<Int, Int>()
        for ((i, v) in pairs) if (known.contains(i)) out[i] = v
        return out
    }

    private suspend fun pagedGet(): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        var start = 0
        var most = MeterSettings.getPageFirst
        for (page in 0 until 64) {
            var answer: Triple<Int, Int, ByteArray>? = null
            for (attempt in 0 until MeterSettings.getRetries) {
                try {
                    answer = c.request(
                        MeterSettings.tGet, bytesOf(start, most) + (if (userCont) bytesOf(1) else ByteArray(0)),
                        timeout = MeterSettings.getPageWait, retries = 1,
                        answer = CardProtocol.answerHead + most * (if (userCont) 4 else 3),
                    )
                    break
                } catch (e: Exception) {
                    if (e is CancellationException || c.cancelled) throw e
                    most = maxOf(1, most / 2)
                }
            }
            if (answer == null) {
                throw CardError("no answer from the meter (is \"Ld-bt\" still shown on it?)")
            }
            val (status, field, data) = answer
            if (status != 0) throw CardError(CardProtocol.describe(status, field), status = status)
            val count = field and 0x7FFF
            val end = (field and 0x8000) != 0
            out += MeterSettings.parseGet(count, data, wide = userCont)
            start += count
            if (end || count == 0) return out
        }
        throw CardError("GET: the settings did not end after 64 pages")
    }

    suspend fun getAll(): List<SettingItem> = read().items

    /** getAll() with the logging interval In in seconds (null: the meter did not report it, or not as a two-byte value). */
    suspend fun read(): SettingsRead {
        val raw = rawAll()
        val items = rows().mapNotNull { s -> raw[s.wire]?.let { MeterSettings.item(s, it) } }
        val interval = if (userCont) raw[MeterSettings.intervalID]?.takeIf { it <= MeterSettings.intervalMax } else null
        return SettingsRead(items, interval)
    }

    /** Change one setting (range checked first, written, answer and read-back compared); returns getAll(). */
    suspend fun put(id: Int, value: Int): List<SettingItem> {
        val def = MeterSettings.byID[id] ?: throw CardError("setting $id is not one the app changes")
        if (!(value >= def.min && value <= def.max)) throw CardError("${def.code}: the value must be ${def.min}..${def.max}")
        val s = rows().firstOrNull { it.id == id }
            ?: throw CardError("${def.code} needs firmware ${if (def.wide) "F-1.33" else "F-1.16"} or newer")
        if (value > s.max) {
            throw CardError(
                "${s.code} ${def.choices?.get(value) ?: value.toString()} needs firmware " +
                    "${if (id == MeterSettings.contID) "F-1.33" else "F-1.24"} or newer",
            )
        }
        val raw = rawAll()
        val cur = raw[s.wire] ?: throw CardError("the meter does not report ${s.code}")
        // the firmware refuses a clamp code above 4 (F-1.35) or any bit above bit 4 (older): checked before the merge,
        // except for CLP itself, whose merge replaces the code
        if (s.wire == MeterSettings.b20 && ((s.id != MeterSettings.clampID && (cur shr 5) > (if (clamp) 4 else 0)) ||
                (s.code != "tr" && ((cur shr 1) and 3) == 3))
        ) {
            throw CardError(
                fmt(
                    "%s: the meter reports the value 0x%02X of its shared setting, which it would refuse; set the logging trigger (tr) first",
                    s.code, cur,
                ),
            )
        }
        val send = MeterSettings.merge(s, cur, value)
        val (status, field, data) = c.request(MeterSettings.tPut, MeterSettings.putRequest(s.wire, send, wide = s.wide))
        if (status != 0) throw CardError("${s.code}: ${CardProtocol.describe(status, field)}", status = status)
        val applied = MeterSettings.parsePut(s.wire, field, data, wide = s.wide)
        if (applied != send) throw CardError("${s.code}: the meter applied $applied instead of $send")
        val after = rawAll()
        val a = after[s.wire]
        if (a == null || MeterSettings.field(s, a) != value) {
            throw CardError(
                "${s.code}: the meter did not keep the value (read back " +
                    "${after[s.wire]?.let { MeterSettings.field(s, it).toString() } ?: "nothing"})",
            )
        }
        return rows().mapNotNull { t -> after[t.wire]?.let { MeterSettings.item(t, it) } }
    }
}

/**
 * Diagnosis values of the file transfer (STATUS 0..25, ble/bft.s bft_diag_tab) and their readable text
 * (companion diag.py).
 */
object TransferDiagnosis {
    const val count = 26
    const val baseCount = 21
    private val cardStep = mapOf(1 to "open", 2 to "seek", 3 to "write", 4 to "short write (card full?)", 5 to "close", 6 to "read back")

    fun cardDiag(v: Int): String = "step ${cardStep[v shr 8] ?: (v shr 8).toString()}, FatFs result ${v and 0xFF}"

    /** STATUS 56 (F-1.39): card read stalls ended with CMD12 (firmware sd/diskio.s). */
    const val stallIndex = 56

    /** `stalls`: STATUS 56 of F-1.39 and newer. */
    fun explain(v: List<Int>, stalls: Int? = null): String {
        if (v.size < 7) return ""
        val op = v[3] and 0xFF
        val reason = v[3] shr 8
        val why = mapOf(
            "1/1" to "read: card did not return to the transfer state (F-1.39 on: the same sector stalled twice)","1/2" to "read: SDIO error flag",
            "1/4" to "read: card did not return to the transfer state after the CMD12 of a stall",
            "1/5" to "read: the card refused the read command (error answer to CMD16 / CMD17, F-1.43 on)",
            "1/3" to "read: data end / DMA end not seen in time", "2/1" to "write: card did not return to the transfer state",
            "2/2" to "write: the end-of-write wait ran out of polls (or CMD12 failed)", "2/3" to "write: SDIO error code",
        )
        val sta = v[4]
        val flags = listOf(1 to "DCRCFAIL", 3 to "DTIMEOUT", 4 to "TXUNDERR", 5 to "RXOVERR", 9 to "STBITERR")
            .filter { ((sta shr it.first) and 1) != 0 }.map { it.second }
        var text = fmt(
            "%d failed card sessions in this transfer, last card failure %s; driver: %d failed calls since power-on, last %s, SDIO_STA 0x%04X [%s], transfer error %d, wait result %d",
            v[0], cardDiag(v[1]), v[2], why["$op/$reason"] ?: "op $op reason $reason", sta, flags.joinToString(", "), v[5], v[6],
        )
        if (v.size >= 13) {
            val f = v[7]
            text += fmt(
                "; at the last end-wait timeout: data end flag %d, DMA end flag %d, DMA ch4 flags 0x%X, DMA words left %d, SDIO bytes left %d, SDIO_STA high 0x%04X; %d reads taken on the hardware counters",
                (f shr 1) and 1, f and 1, v[8], v[9], v[10], v[11], v[12],
            )
        }
        if (v.size >= 16) {
            val r1 = v[13].toLong() or (v[14].toLong() shl 16)
            val states = listOf("idle", "ready", "ident", "stby", "tran", "data", "rcv", "prg", "dis")
            val card: String
            if (r1 == 0xFFFF_FFFFL) {
                card = "no CMD13 answer"
            } else {
                val st = ((r1 shr 9) and 0xF).toInt()
                val errs = listOf(
                    31 to "OUT_OF_RANGE", 30 to "ADDRESS_ERROR", 29 to "BLOCK_LEN_ERROR", 28 to "ERASE_SEQ_ERROR",
                    27 to "ERASE_PARAM", 26 to "WP_VIOLATION", 23 to "COM_CRC_ERROR", 22 to "ILLEGAL_COMMAND",
                    21 to "CARD_ECC_FAILED", 20 to "CC_ERROR", 19 to "ERROR", 8 to "READY_FOR_DATA",
                ).filter { ((r1 shr it.first) and 1L) != 0L }.map { it.second }
                card = fmt(
                    "card status 0x%08X: state %s [%s]", r1, if (st < states.size) states[st] else st.toString(),
                    errs.joinToString(", "),
                )
            }
            text += "; last CMD13 before the failure: $card; the polling lasted ${v[15]} ticks of 10 ms"
        }
        if (v.size >= 18) text += "; ${v[16]} failed card start-ups since power-on, last sd_init error ${v[17]}"
        if (v.size >= 21) {
            text += "; ${v[18]} SCR reads since power-on, ${v[19]} of them with no word and ${v[20]} with one word read before the block end"
        }
        if (v.size >= 26) {
            val phase = mapOf(0 to "none", 1 to "wait 1 (DMA / transfer end)", 2 to "wait 2 (the card's busy)")[v[21]] ?: v[21].toString()
            val a22 = v[23]
            val ans = if ((a22 and 0x8000) == 0) "none" else "SD error ${(a22 shr 8) and 0x7F}, ${a22 and 0xFF} block(s) written"
            text += "; last write wait that ran out: $phase after ${v[22]} ticks of 10 ms (the end-wait values above are from that moment); last ACMD22 answer: $ans; ${v[24]} late block(s) confirmed, ${v[25]} block(s) written again"
        }
        if (stalls != null) text += "; $stalls read stall(s) ended with CMD12 and the sector read again"
        return text
    }
}
