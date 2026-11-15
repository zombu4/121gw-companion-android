// Values derived from the decoded reading on the phone; the meter is not involved.  Port of Derived.swift of the iPhone
// app's Meter121Kit (companion derived.py).
//
//   relPct    percent change against the value the reading had when REL was switched on
//   loopPct   DC current as percent of a 4-20 mA or 0-20 mA loop
//   ptC       temperature of a Pt100 / Pt1000 sensor from the resistance read (IEC 60751)
//   limit     PASS / HI / LO against a low and a high limit of the user
// Each is null where it cannot be told, never guessed.  The maths is in the SI base unit of the reading.

package io.github.zombu4.meter121.kit

object DerivedUnits {
    /** displayed unit -> (quantity, factor to the SI base unit) */
    val units: Map<String, Pair<String, Double>> = mapOf(
        "V" to Pair("V", 1.0), "mV" to Pair("V", 1e-3), "Hz" to Pair("Hz", 1.0), "kHz" to Pair("Hz", 1e3),
        "ms" to Pair("s", 1e-3), "%" to Pair("%", 1.0),
        "Ω" to Pair("ohm", 1.0), "kΩ" to Pair("ohm", 1e3), "MΩ" to Pair("ohm", 1e6), "nF" to Pair("F", 1e-9),
        "µF" to Pair("F", 1e-6),
        "µVA" to Pair("VA", 1e-6), "mVA" to Pair("VA", 1e-3), "VA" to Pair("VA", 1.0), "µA" to Pair("A", 1e-6),
        "mA" to Pair("A", 1e-3), "A" to Pair("A", 1.0),
        "°C" to Pair("degC", 1.0), "°F" to Pair("degF", 1.0),
    )
    val aliases: Map<String, String> = mapOf(
        "ohm" to "Ω", "kohm" to "kΩ", "mohm" to "MΩ", "uF" to "µF", "uA" to "µA", "uVA" to "µVA",
        "degC" to "°C", "degF" to "°F",
    )

    fun scale(unit: String): Pair<String, Double>? = units[aliases[unit] ?: unit]
}

enum class LoopRange(val rawValue: String) {
    FOUR_TWENTY("4-20"), ZERO_TWENTY("0-20");

    internal val span: Pair<Double, Double> get() = if (this == FOUR_TWENTY) Pair(4.0, 20.0) else Pair(0.0, 20.0)
}

enum class PtType(val rawValue: String) {
    PT100("Pt100"), PT1000("Pt1000");

    val r0: Double get() = if (this == PT100) 100.0 else 1000.0
}

data class Limit(var lo: Double?, var hi: Double?, var unit: String)

data class DerivedOptions(
    var loopRange: LoopRange = LoopRange.FOUR_TWENTY,
    var ptType: PtType? = null,
    var limit: Limit? = null,
)

data class DerivedValues(
    var relPct: Double? = null,
    var loopPct: Double? = null,
    var ptC: Double? = null,
    var verdict: String? = null,          // "PASS", "HI", "LO"
)

class Derived {
    companion object {
        const val cvdA = 3.9083e-3
        const val cvdB = -5.775e-7
        const val cvdC = -4.183e-12
        const val ptMin = -200.0
        const val ptMax = 850.0
        const val modeOhm = 9
        val dcCurrentModes: Set<Int> = setOf(17, 19, 21)

        fun ptResistance(t: Double, r0: Double): Double {
            var r = 1 + cvdA * t + cvdB * t * t
            if (t < 0) r += cvdC * (t - 100) * t * t * t
            return r0 * r
        }

        fun ptTemperature(r: Double, r0: Double): Double? {
            if (!r.isFinite()) return null
            var lo = ptMin
            var hi = ptMax
            if (r < ptResistance(lo, r0) || r > ptResistance(hi, r0)) return null
            for (i in 0 until 100) {
                val mid = (lo + hi) / 2
                if (ptResistance(mid, r0) < r) lo = mid else hi = mid
            }
            return (lo + hi) / 2
        }
    }

    private class Base(val mode: Int, val quantity: String, val value: Double, val clamp: Int)

    /** (mode, quantity, base value, clamp code) of a reading, null where it has no value or a unit this does not know. */
    private fun base(r: Reading): Base? {
        val v = r.value ?: return null
        val s = DerivedUnits.scale(r.unit) ?: return null
        return Base(r.mode, s.first, v * s.second, r.clamp)
    }

    var options = DerivedOptions()
    private var last: Reading? = null
    private var abs: Base? = null                      // (mode, quantity, base value, clamp code)
    private var ref: Base? = null
    private var relOn = false

    /** Track REL from every decoded reading, in order. */
    fun feed(r: Reading) {
        last = r
        val b = base(r)
        if (!r.symbols.contains("REL")) {
            abs = b
            ref = null
            relOn = false
            return
        }
        if (!relOn) {                                  // REL has just gone on: the reference is the reading before
            relOn = true
            val a = abs
            ref = if (a != null && b != null && a.mode == b.mode && a.quantity == b.quantity && a.clamp == b.clamp) a else null
        } else {
            val rf = ref
            if (rf != null && (b == null || rf.mode != b.mode || rf.quantity != b.quantity || rf.clamp != b.clamp)) {
                ref = null                             // mode, quantity or clamp ratio changed while REL stayed on
            }
        }
    }

    fun values(): DerivedValues {
        val out = DerivedValues()
        val r = last ?: return out
        val b = base(r) ?: return out
        val mode = b.mode
        val quantity = b.quantity
        val v = b.value
        val rel = r.symbols.contains("REL")
        val rf = ref
        if (rel && rf != null && rf.value != 0.0) out.relPct = v / rf.value * 100
        if (dcCurrentModes.contains(mode) && !rel) {
            val (lo, hi) = options.loopRange.span
            out.loopPct = (v * 1000 - lo) / (hi - lo) * 100
        }
        val pt = options.ptType
        if (mode == modeOhm && pt != null) out.ptC = ptTemperature(v, pt.r0)
        val lim = options.limit
        if (lim != null && !rel) {
            val s = DerivedUnits.scale(lim.unit)
            if (s != null && s.first == quantity) {
                val lf = s.second
                fun sign(x: Double): Double = if (x >= 0) 1.0 else -1.0
                val lo = lim.lo
                val hi = lim.hi
                out.verdict = if (lo != null && v < lo * lf * (1 - 1e-9 * sign(lo))) {
                    "LO"
                } else if (hi != null && v > hi * lf * (1 + 1e-9 * sign(hi))) {
                    "HI"
                } else {
                    "PASS"
                }
            }
        }
        return out
    }
}
