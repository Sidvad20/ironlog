package com.ironlog.scale.data

import android.content.Context
import com.ironlog.scale.body.Measurement
import com.ironlog.scale.body.Profile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Settings and the weigh-in history, kept on the phone. */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("ironscale", Context.MODE_PRIVATE)
    private val historyFile = File(context.filesDir, "history.json")

    val profile: Profile?
        get() {
            val h = prefs.getInt("height", 0)
            val birthYear = prefs.getInt("birthYear", 0)
            if (h == 0 || birthYear == 0) return null
            val age = java.time.Year.now().value - birthYear
            return Profile(h, age, prefs.getBoolean("male", true))
        }

    val heightCm get() = prefs.getInt("height", 0)
    val birthYear get() = prefs.getInt("birthYear", 0)
    val male get() = prefs.getBoolean("male", true)

    fun saveProfile(heightCm: Int, birthYear: Int, male: Boolean) =
        prefs.edit().putInt("height", heightCm).putInt("birthYear", birthYear).putBoolean("male", male).apply()

    var boundMac: String?
        get() = prefs.getString("mac", null)
        set(v) = prefs.edit().putString("mac", v).apply()

    var boundFamily: String?
        get() = prefs.getString("family", null)
        set(v) = prefs.edit().putString("family", v).apply()

    /** The user turned Bluetooth listening off in the Scale card; stays off until they turn it back on. */
    var scalePaused: Boolean
        get() = prefs.getBoolean("paused", false)
        set(v) = prefs.edit().putBoolean("paused", v).apply()

    var saveToHealthConnect: Boolean
        get() = prefs.getBoolean("hc", true)
        set(v) = prefs.edit().putBoolean("hc", v).apply()

    /** Weigh-ins not yet sent to Health Connect ("hcQueue"), by time. */
    fun queue(name: String): Set<Long> = prefs.getStringSet(name, emptySet())!!.mapNotNull { it.toLongOrNull() }.toSet()

    @Synchronized
    fun enqueue(name: String, t: Long) = prefs.edit().putStringSet(name, queue(name).map { it.toString() }.toSet() + t.toString()).apply()

    @Synchronized
    fun dequeue(name: String, ts: Collection<Long>) =
        prefs.edit().putStringSet(name, (queue(name) - ts.toSet()).map { it.toString() }.toSet()).apply()

    /** A stable id the scale uses to tell this user apart (OKOK V10/V11 scales keep several users). */
    val roleId: Long
        get() {
            var id = prefs.getLong("role", 0)
            if (id == 0L) {
                id = (100_000L..2_000_000_000L).random()
                prefs.edit().putLong("role", id).apply()
            }
            return id
        }

    private val webQueueFile = File(context.filesDir, "iron-log-queue.json")

    /** Weigh-ins waiting to be handed to Iron Log (the WebView), as Iron Log entries. */
    @Synchronized
    fun webQueue(): List<JSONObject> = runCatching {
        val a = JSONArray(webQueueFile.readText())
        (0 until a.length()).map { a.getJSONObject(it) }
    }.getOrDefault(emptyList())

    @Synchronized
    fun pushWeb(entry: JSONObject) = writeWeb(webQueue() + entry)

    /** Drops the first [n] entries once Iron Log has saved them. */
    @Synchronized
    fun dropWeb(n: Int) = writeWeb(webQueue().drop(n))

    private fun writeWeb(list: List<JSONObject>) {
        val a = JSONArray()
        list.forEach { a.put(it) }
        webQueueFile.writeText(a.toString())
    }

    @Synchronized
    fun history(): List<Measurement> {
        if (!historyFile.exists()) return emptyList()
        return runCatching {
            val a = JSONArray(historyFile.readText())
            (0 until a.length()).map { fromJson(a.getJSONObject(it)) }.sortedBy { it.timeMs }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun add(m: Measurement) {
        val list = history().filterNot { it.timeMs == m.timeMs } + m
        write(list)
    }

    @Synchronized
    fun delete(timeMs: Long) = write(history().filterNot { it.timeMs == timeMs })

    private fun write(list: List<Measurement>) {
        val a = JSONArray()
        list.sortedBy { it.timeMs }.forEach { a.put(toJson(it)) }
        val tmp = File(historyFile.path + ".tmp")
        tmp.writeText(a.toString())
        tmp.renameTo(historyFile)
    }

    companion object {
        fun toJson(m: Measurement): JSONObject = JSONObject().apply {
            put("t", m.timeMs); put("kg", m.weightKg); put("z", m.impedance)
            m.bmi?.let { put("bmi", it) }
            m.fatPct?.let { put("fat", it) }
            m.musclePct?.let { put("muscle", it) }
            m.waterPct?.let { put("water", it) }
            m.boneKg?.let { put("bone", it) }
            m.visceral?.let { put("visceral", it) }
            m.proteinPct?.let { put("protein", it) }
            m.leanKg?.let { put("lbm", it) }
            m.bmrKcal?.let { put("bmr", it) }
            m.bodyAge?.let { put("age", it) }
            m.obesityPct?.let { put("obesity", it) }
        }

        private fun JSONObject.d(k: String): Double? = if (has(k)) getDouble(k) else null

        fun fromJson(o: JSONObject) = Measurement(
            timeMs = o.getLong("t"), weightKg = o.getDouble("kg"), impedance = o.optDouble("z", 0.0),
            bmi = o.d("bmi"), fatPct = o.d("fat"), musclePct = o.d("muscle"), waterPct = o.d("water"),
            boneKg = o.d("bone"), visceral = o.d("visceral"), proteinPct = o.d("protein"), leanKg = o.d("lbm"),
            bmrKcal = o.d("bmr"), bodyAge = if (o.has("age")) o.getInt("age") else null, obesityPct = o.d("obesity"),
        )
    }
}
