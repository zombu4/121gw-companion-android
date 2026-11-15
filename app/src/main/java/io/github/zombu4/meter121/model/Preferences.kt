// The app's own settings (App settings page), stored in SharedPreferences as one JSON text (ports Model/Preferences.swift,
// which uses UserDefaults); the meter's SETUP settings are on the meter (companion app.py PREF_DEFAULTS).  Every key is
// optional when reading: a setting added in a later version keeps the others of an older file.

package io.github.zombu4.meter121.model

import android.content.Context
import io.github.zombu4.meter121.kit.CSVFormat
import io.github.zombu4.meter121.kit.DerivedOptions
import io.github.zombu4.meter121.kit.Limit
import io.github.zombu4.meter121.kit.LogTrigger
import io.github.zombu4.meter121.kit.LogTriggerMode
import io.github.zombu4.meter121.kit.LoopRange
import io.github.zombu4.meter121.kit.MeterClock
import io.github.zombu4.meter121.kit.PtType
import org.json.JSONObject

/** The colour choice of the App settings (the iPhone code calls the type Theme). */
enum class AppTheme { SYSTEM, DARK, LIGHT }

enum class UpdateCheck(val label: String) {
    CONNECT("at every connection and every 30 min"),
    DAILY("daily"),
    NEVER("never"),
}

data class Preferences(
    val ntpServer: String = MeterClock.defaultServer,
    val clockOnConnect: Boolean = false,
    val updateCheck: UpdateCheck = UpdateCheck.CONNECT,
    val csvFormat: String = "comma",                       // "comma" or "semicolon"
    val theme: AppTheme = AppTheme.SYSTEM,
    val extendedDiagnosis: Boolean = false,
    val offlineWindow: Boolean = true,
    val meter: String? = null,                             // the meter last connected (Bluetooth address), searched first
    val linkPaces: Map<String, Int> = emptyMap(),          // link 2 block pace per meter, as found by this app version
    val linkPacesBy: String = "",
    val derived: DerivedOptions = DerivedOptions(),        // loop range, Pt type, limits of the derived values
    val voiceNotes: Boolean = false,                       // recordings listen and write what is said into a "note" column
    val logTrigger: LogTriggerMode = LogTriggerMode.EVERY, // which readings get a CSV row (LogTrigger.kt of the kit)
    val logInterval: Int? = null,                          // the user's interval (s) and threshold (counts); null: not changed by the user
    val logChange: Int? = null,
    val meterLogInterval: Int? = null,                     // the meter's In and Ch as of the last settings read
    val meterLogChange: Int? = null,
) {
    /** Interval (s) and threshold (counts) of the trigger: the user's value, else the meter's as last read, else the default. */
    val triggerInterval: Int get() = logInterval ?: meterLogInterval ?: LogTrigger.defaultInterval
    val triggerChange: Int get() = logChange ?: meterLogChange ?: LogTrigger.defaultThreshold

    val csv: CSVFormat get() = if (csvFormat == "semicolon") CSVFormat.SEMICOLON else CSVFormat.COMMA

    fun save(context: Context) {
        val o = JSONObject()
        o.put("ntpServer", ntpServer)
        o.put("clockOnConnect", clockOnConnect)
        o.put("updateCheck", updateCheck.name)
        o.put("csvFormat", csvFormat)
        o.put("theme", theme.name)
        o.put("extendedDiagnosis", extendedDiagnosis)
        o.put("offlineWindow", offlineWindow)
        if (meter != null) o.put("meter", meter)
        val paces = JSONObject()
        for ((k, v) in linkPaces) paces.put(k, v)
        o.put("linkPaces", paces)
        o.put("linkPacesBy", linkPacesBy)
        val d = JSONObject()
        d.put("loopRange", derived.loopRange.name)
        derived.ptType?.let { d.put("ptType", it.name) }
        derived.limit?.let { l ->
            val lim = JSONObject()
            l.lo?.let { lim.put("lo", it) }
            l.hi?.let { lim.put("hi", it) }
            lim.put("unit", l.unit)
            d.put("limit", lim)
        }
        o.put("derived", d)
        o.put("voiceNotes", voiceNotes)
        o.put("logTrigger", logTrigger.name)
        logInterval?.let { o.put("logInterval", it) }
        logChange?.let { o.put("logChange", it) }
        meterLogInterval?.let { o.put("meterLogInterval", it) }
        meterLogChange?.let { o.put("meterLogChange", it) }
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, o.toString()).apply()
    }

    companion object {
        private const val FILE = "meter121"
        private const val KEY = "preferences"

        private inline fun <reified E : Enum<E>> enumOf(name: String?, default: E): E =
            enumValues<E>().firstOrNull { it.name == name } ?: default

        private fun JSONObject.intOrNull(k: String): Int? = if (has(k) && !isNull(k)) optInt(k) else null
        private fun JSONObject.doubleOrNull(k: String): Double? = if (has(k) && !isNull(k)) optDouble(k) else null

        /** The saved settings; defaults for what is missing or unreadable. */
        fun load(context: Context): Preferences {
            val text = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null) ?: return Preferences()
            val def = Preferences()
            return try {
                val o = JSONObject(text)
                val paces = HashMap<String, Int>()
                o.optJSONObject("linkPaces")?.let { p -> for (k in p.keys()) paces[k] = p.optInt(k) }
                var derived = DerivedOptions()
                o.optJSONObject("derived")?.let { d ->
                    val limit = d.optJSONObject("limit")?.let { l ->
                        Limit(lo = l.doubleOrNull("lo"), hi = l.doubleOrNull("hi"), unit = l.optString("unit", "V"))
                    }
                    val pt = d.optString("ptType", "").let { n -> PtType.entries.firstOrNull { it.name == n } }
                    derived = DerivedOptions(loopRange = enumOf(d.optString("loopRange"), LoopRange.FOUR_TWENTY), ptType = pt, limit = limit)
                }
                Preferences(
                    ntpServer = o.optString("ntpServer", def.ntpServer),
                    clockOnConnect = o.optBoolean("clockOnConnect", def.clockOnConnect),
                    updateCheck = enumOf(o.optString("updateCheck"), def.updateCheck),
                    csvFormat = o.optString("csvFormat", def.csvFormat),
                    theme = enumOf(o.optString("theme"), def.theme),
                    extendedDiagnosis = o.optBoolean("extendedDiagnosis", def.extendedDiagnosis),
                    offlineWindow = o.optBoolean("offlineWindow", def.offlineWindow),
                    meter = if (o.has("meter")) o.optString("meter") else null,
                    linkPaces = paces,
                    linkPacesBy = o.optString("linkPacesBy", ""),
                    derived = derived,
                    voiceNotes = o.optBoolean("voiceNotes", def.voiceNotes),
                    logTrigger = enumOf(o.optString("logTrigger"), def.logTrigger),
                    logInterval = o.intOrNull("logInterval"),
                    logChange = o.intOrNull("logChange"),
                    meterLogInterval = o.intOrNull("meterLogInterval"),
                    meterLogChange = o.intOrNull("meterLogChange"),
                )
            } catch (_: Exception) {
                Preferences()
            }
        }
    }
}

/** The app's own version (AppInfo.version of the iPhone code reads the bundle's short version string). */
object AppInfo {
    var version: String = "dev"
        private set

    fun init(context: Context) {
        version = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "dev"
        } catch (_: Exception) {
            "dev"
        }
    }
}
