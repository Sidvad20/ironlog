package com.ironlog.scale.ble

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Decoder for Chipsea ("OKOK") scale messages, worked out from the Leaone app (com.chipsea.btlib).
 *
 * The scales come in families that announce themselves by the first bytes of their manufacturer data:
 *  - 0xCA 0x20 and 0xC0: broadcast scales. Weight and impedance are in the advertisement; no connection.
 *  - 0xCA 0x10 / 0xCA 0x11: "OKOK" connectable scales. Live weight in the advertisement, the full
 *    result over GATT service FFF0 after the phone sends the user's profile.
 *  - 0xFF 0xF0: "OKOK Cloud" scales. Live weight in the advertisement, final weight and impedance over GATT.
 */
enum class Family(val needsConnection: Boolean) {
    BROADCAST_V1(false),
    BROADCAST_V2(false),
    OKOK_V10(true),
    OKOK_V11(true),
    OKOK_CLOUD(true),
}

enum class WeightUnit { KG, JIN, LB, ST }

/** One decoded message from the scale. Body values from the scale itself are only set by OKOK_V10/V11 scales. */
data class ScaleFrame(
    val family: Family,
    val weightKg: Double,
    val shownOnScale: String,
    val unit: WeightUnit,
    val stable: Boolean,
    /** Impedance in ohms, 0 when the scale did not measure it. */
    val impedance: Double = 0.0,
    /** Measurement counter for broadcast scales, so one weigh-in is not saved twice. */
    val seq: Int = -1,
    val canMeasureFat: Boolean = true,
    val productId: Long = 0,
    val time: Instant? = null,
    val scaleBody: ScaleBody? = null,
)

/** Body values a scale computed itself (OKOK V10/V11 scales after receiving the user profile). */
data class ScaleBody(
    val fatPct: Double,
    val waterPct: Double,
    val musclePct: Double,
    val bmrKcal: Double,
    val visceral: Double,
    val boneKg: Double,
)

object ScaleProtocol {
    val SERVICE_FFF0: java.util.UUID = java.util.UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
    val CHAR_NOTIFY_FFF1: java.util.UUID = java.util.UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
    val CHAR_WRITE_FFF2: java.util.UUID = java.util.UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
    val SERVICE_BODY_COMPOSITION: java.util.UUID = java.util.UUID.fromString("0000181b-0000-1000-8000-00805f9b34fb")
    val CHAR_BODY_MEASUREMENT: java.util.UUID = java.util.UUID.fromString("00002a9c-0000-1000-8000-00805f9b34fb")
    val CHAR_BODY_HISTORY: java.util.UUID = java.util.UUID.fromString("0000fa9c-0000-1000-8000-00805f9b34fb")
    val CCCD: java.util.UUID = java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private fun u(b: Byte) = b.toInt() and 0xFF
    private fun be16(a: Byte, b: Byte) = (u(a) shl 8) or u(b)
    private fun be32(p: ByteArray, at: Int): Long =
        (u(p[at]).toLong() shl 24) or (u(p[at + 1]).toLong() shl 16) or (u(p[at + 2]).toLong() shl 8) or u(p[at + 3]).toLong()

    fun hex(bytes: ByteArray?): String = bytes?.joinToString(" ") { "%02X".format(it) } ?: ""

    /** Payloads of the manufacturer-specific (type 0xFF) structures in a raw advertisement, without the type byte. */
    fun manufacturerPayloads(record: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var i = 0
        while (i < record.size) {
            val len = u(record[i])
            if (len == 0 || i + 1 + len > record.size) break
            if (u(record[i + 1]) == 0xFF && len > 1) out += record.copyOfRange(i + 2, i + 1 + len)
            i += 1 + len
        }
        return out
    }

    fun parseAdvertisement(record: ByteArray): ScaleFrame? =
        manufacturerPayloads(record).firstNotNullOfOrNull { runCatching { parseAdvertPayload(it) }.getOrNull() }

    fun unitOf(prop: Int): WeightUnit = when ((prop shr 3) and 3) {
        1 -> WeightUnit.JIN
        2 -> WeightUnit.LB
        3 -> WeightUnit.ST
        else -> WeightUnit.KG
    }

    /** Number of decimals in the weight. Cloud scales code the same bits differently. */
    fun decimalsOf(prop: Int, cloud: Boolean): Int {
        val b = (prop shr 1) and 3
        return if (!cloud) when (b) { 1 -> 0; 2 -> 2; else -> 1 } else when (b) { 1 -> 0; 2 -> 1; else -> 2 }
    }

    /** Returns kg and the text the scale shows, from the two weight bytes in high, low order. */
    fun weight(hi: Byte, lo: Byte, prop: Int, cloud: Boolean): Pair<Double, String> {
        val unit = unitOf(prop)
        val dec = decimalsOf(prop, cloud)
        val raw = be16(hi, lo)
        val value = raw / Math.pow(10.0, dec.toDouble())
        if (unit == WeightUnit.ST) {
            val st = u(hi)
            val lb = u(lo) / 10.0
            return Pair(round((st * 14 + lb) * 0.4535924, 2), "$st:$lb st")
        }
        val shown = "%.${dec}f".format(java.util.Locale.US, value) + when (unit) {
            WeightUnit.KG -> " kg"; WeightUnit.LB -> " lb"; WeightUnit.JIN -> " jin"; else -> ""
        }
        val kg = when (unit) {
            WeightUnit.JIN -> value * 0.5
            WeightUnit.LB -> value * 0.4535924
            else -> value
        }
        return Pair(round(kg, 2), shown)
    }

    fun parseAdvertPayload(p: ByteArray): ScaleFrame? {
        if (p.size < 2) return null
        when {
            u(p[0]) == 0xCA && u(p[1]) == 0x20 && p.size >= 14 -> {
                val prop = u(p[8])
                val stable = prop and 1 == 1
                val (kg, shown) = weight(p[10], p[11], prop, false)
                return ScaleFrame(
                    family = Family.BROADCAST_V1, weightKg = kg, shownOnScale = shown, unit = unitOf(prop),
                    stable = stable, impedance = be16(p[12], p[13]) / 10.0, seq = u(p[9]),
                    canMeasureFat = p[7].toInt() != 0, productId = be32(p, 3),
                )
            }
            u(p[0]) == 0xC0 && p.size >= 9 -> {
                val prop = u(p[8])
                val (kg, shown) = weight(p[2], p[3], prop, false)
                return ScaleFrame(
                    family = Family.BROADCAST_V2, weightKg = kg, shownOnScale = shown, unit = unitOf(prop),
                    stable = prop and 1 == 1, impedance = be16(p[4], p[5]) / 10.0, seq = u(p[1]),
                    canMeasureFat = (prop shr 5) and 1 == 1, productId = be16(p[6], p[7]).toLong(),
                )
            }
            u(p[0]) == 0xCA && u(p[1]) == 0x10 && p.size >= 10 -> {
                val deviceType = u(p[3])
                val prop = u(p[4])
                val (kg, shown) = if (deviceType != 0) weight(p[5], p[6], prop, false)
                else (be16(p[8], p[9]) / 10.0).let { Pair(it, "%.1f kg".format(java.util.Locale.US, it)) }
                return ScaleFrame(Family.OKOK_V10, kg, shown, unitOf(prop), stable = false,
                    canMeasureFat = deviceType != 0, productId = if (p.size >= 11) be32(p, 7) else 0)
            }
            u(p[0]) == 0xCA && u(p[1]) == 0x11 && p.size >= 7 -> {
                val prop = u(p[3])
                val deviceType = u(p[4])
                val (kg, shown) = weight(p[5], p[6], prop, false)
                return ScaleFrame(Family.OKOK_V11, kg, shown, unitOf(prop), stable = false,
                    canMeasureFat = deviceType != 0, productId = if (p.size >= 11) be32(p, 7) else 0)
            }
            u(p[0]) == 0xFF && u(p[1]) == 0xF0 && p.size >= 10 -> {
                var prop = u(p[3])
                val special = u(p[6]) == 0xFA && u(p[7]) == 0xFB && u(p[8]) == 0xFC && u(p[9]) == 0xFD
                val pid = if (special) 997264800L else be32(p, 6)
                if (special || pid == 1104000001L) prop = 4
                val (kg, shown) = weight(p[5], p[4], prop, true)
                return ScaleFrame(Family.OKOK_CLOUD, kg, shown, unitOf(prop), stable = false, productId = pid)
            }
        }
        return null
    }

    // ---------------------------------------------------------------- GATT (connected scales)

    /**
     * OKOK Cloud measurement, from FFF1 (live) or 2A9C/FA9C (final, with time and impedance).
     * Layout: flags(2) year(2, LE) month day hour min sec, impedance(2, LE, x0.1 ohm), weight(2, LE), .., property.
     */
    fun parseCloudFrame(v: ByteArray, final: Boolean, productId: Long, zone: ZoneId = ZoneId.systemDefault()): ScaleFrame? {
        if (v.size < 16) return null
        val f0 = u(v[0]); val f1 = u(v[1])
        val withImpedance = when {
            f0 == 2 && f1 == 0 -> false
            f0 == 6 && (f1 == 3 || f1 == 0x23) -> true
            else -> return null
        }
        val prop = if (productId == 997264800L || productId == 1104000001L) 4 else u(v[15])
        val (kg, shown) = weight(v[12], v[11], prop, true)
        val time = if (final) runCatching {
            LocalDateTime.of(be16(v[3], v[2]), u(v[4]), u(v[5]), u(v[6]), u(v[7]), u(v[8])).atZone(zone).toInstant()
        }.getOrNull() else null
        return ScaleFrame(
            family = Family.OKOK_CLOUD, weightKg = kg, shownOnScale = shown, unit = unitOf(prop), stable = final,
            impedance = if (withImpedance) be16(v[10], v[9]) / 10.0 else 0.0, canMeasureFat = withImpedance,
            productId = productId, time = time,
        )
    }

    /** Reassembles the multi-packet results that OKOK V11 scales send on FFF1. */
    class V11Assembler {
        private val parts = sortedMapOf<Int, ByteArray>()

        /** Returns a frame when a whole message has arrived, or null while waiting for more packets. */
        fun feed(v: ByteArray): ScaleFrame? {
            if (v.size < 5 || u(v[0]) != 0xCA) return null
            if (u(v[1]) == 0x10) return parseV10(v)
            if (u(v[1]) != 0x11) return null
            val kind = u(v[3])
            if ((kind == 0 || kind == 1) && v.size >= 12) {
                val prop = u(v[11])
                val (kg, shown) = weight(v[5], v[6], prop, false)
                return ScaleFrame(Family.OKOK_V11, kg, shown, unitOf(prop), stable = false)
            }
            if (kind != 0x12 && kind != 0x13) return null
            val len = u(v[2]) - 2
            val index = u(v[4]) shr 4
            val total = u(v[4]) and 0x0F
            if (index == 1) parts.clear()
            if (len <= 0 || v.size < 5 + len) return null
            parts[index] = v.copyOfRange(5, 5 + len)
            if (index != total || parts.size != total) return null
            val d = parts.values.fold(ByteArray(0)) { a, b -> a + b }
            parts.clear()
            if (d.size < 23) return null
            val prop = u(d[4])
            val (kg, shown) = weight(d[10], d[11], prop, false)
            val muscleRaw = be16(d[16], d[17]).toDouble()
            // The scale sends muscle as a mass in 0.1 kg; the Leaone app turns it into a share of weight.
            var musclePct = if (kg > 0) (muscleRaw / 10.0) / kg * 100 else 0.0
            if (musclePct >= 50) musclePct = minOf(muscleRaw / 10.0, 50.0)
            val time = if (kind == 0x13) Instant.ofEpochSecond(be32(d, 0)) else null
            return ScaleFrame(
                Family.OKOK_V11, kg, shown, unitOf(prop), stable = true, time = time,
                scaleBody = ScaleBody(
                    fatPct = be16(d[12], d[13]) / 10.0,
                    waterPct = be16(d[14], d[15]) / 10.0,
                    musclePct = round(musclePct, 1),
                    bmrKcal = be16(d[18], d[19]).toDouble(),
                    visceral = be16(d[20], d[21]) / 10.0,
                    boneKg = u(d[22]) / 10.0,
                ).takeIf { it.fatPct > 0 },
            )
        }

        private fun parseV10(v: ByteArray): ScaleFrame? {
            if (v.size < 18) return null
            val prop = u(v[4])
            val (kg, shown) = weight(v[5], v[6], prop, false)
            val stable = prop and 1 == 1
            val body = if (stable) ScaleBody(
                fatPct = be16(v[7], v[8]) / 10.0,
                waterPct = be16(v[9], v[10]) / 10.0,
                musclePct = be16(v[11], v[12]) / 10.0,
                bmrKcal = be16(v[13], v[14]).toDouble(),
                visceral = be16(v[15], v[16]) / 10.0,
                boneKg = u(v[17]) / 10.0,
            ).takeIf { it.fatPct > 0 } else null
            return ScaleFrame(Family.OKOK_V10, kg, shown, unitOf(prop), stable, scaleBody = body)
        }
    }

    private fun xor(b: ByteArray, from: Int, to: Int): Byte {
        var x = 0
        for (i in from..to) x = x xor u(b[i])
        return x.toByte()
    }

    private fun putInt(b: ByteArray, v: Long, at: Int) {
        b[at] = (v shr 24).toByte(); b[at + 1] = (v shr 16).toByte(); b[at + 2] = (v shr 8).toByte(); b[at + 3] = v.toByte()
    }

    private fun sexAge(male: Boolean, age: Int): Byte = (if (male) (age or 0x80) else (age and 0x7F)).toByte()

    /** The user profile sent to OKOK V11 scales so they can compute body fat. */
    fun userInfoV11(roleId: Long, male: Boolean, age: Int, heightCm: Int, weightKg: Double, nowSec: Long): ByteArray {
        val b = ByteArray(20)
        b[0] = 0xCA.toByte(); b[1] = 0x11; b[2] = 0x10; b[3] = 0x10
        b[4] = 0x11 // packet 1 of 1
        putInt(b, nowSec, 5)
        putInt(b, roleId, 11)
        b[15] = sexAge(male, age)
        b[16] = heightCm.toByte()
        val w = (weightKg * 10).toInt()
        b[17] = (w shr 8).toByte(); b[18] = w.toByte()
        b[19] = xor(b, 1, 18)
        return b
    }

    /** The user profile sent to OKOK V10 scales. */
    fun userInfoV10(roleId: Long, male: Boolean, age: Int, heightCm: Int, now: LocalDateTime): ByteArray {
        val b = ByteArray(20)
        b[0] = 0xCA.toByte(); b[1] = 0x10; b[2] = 0x0E; b[3] = 0x01
        b[4] = (now.year % 100).toByte(); b[5] = now.monthValue.toByte(); b[6] = now.dayOfMonth.toByte()
        b[7] = now.hour.toByte(); b[8] = now.minute.toByte(); b[9] = now.second.toByte()
        putInt(b, roleId, 10)
        b[14] = (if (male) 1 else 0).toByte()
        b[15] = age.toByte()
        b[16] = heightCm.toByte()
        b[17] = xor(b, 1, 16)
        return b
    }

    fun round(v: Double, places: Int): Double {
        val f = Math.pow(10.0, places.toDouble())
        return Math.round(v * f) / f
    }
}
