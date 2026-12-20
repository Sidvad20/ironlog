package com.ironlog.scale.body

import com.ironlog.scale.ble.ScaleBody
import com.ironlog.scale.ble.ScaleProtocol.round

data class Profile(val heightCm: Int, val age: Int, val male: Boolean) {
    val valid get() = heightCm in 90..230 && age in 6..99
}

/** One finished weigh-in with everything worked out. Null fields were not measured. */
data class Measurement(
    val timeMs: Long,
    val weightKg: Double,
    val impedance: Double = 0.0,
    val bmi: Double? = null,
    val fatPct: Double? = null,
    val musclePct: Double? = null,
    val waterPct: Double? = null,
    val boneKg: Double? = null,
    val visceral: Double? = null,
    val proteinPct: Double? = null,
    val leanKg: Double? = null,
    val bmrKcal: Double? = null,
    val bodyAge: Int? = null,
    val obesityPct: Double? = null,
) {
    val fatKg get() = fatPct?.let { round(weightKg * it / 100, 2) }
    val waterKg get() = waterPct?.let { round(weightKg * it / 100, 2) }
}

/**
 * Body composition formulas, the same ones the Leaone app uses on the phone (com.chipsea.code.algorithm.CsAlgoBuilder).
 * Z is the impedance in ohms that the scale reports. The formulas are for adults; under 18 only BMI and BMR are given.
 */
class BodyComposition(private val h: Float, private val wt: Float, private val male: Boolean, private val age: Int, private val z: Float) {
    private val sex = if (male) 1 else 0

    val bmi get() = wt / (h * h) * 10000f

    private fun bfrRaw(): Float = if (male)
        ((h * -0.3315f + 0.6216f * wt + age * 0.0183f + z * 0.0085f) + 22.554f) / wt * 100f
    else
        ((h * -0.3332f + 0.7509f * wt + age * 0.0196f + z * 0.0072f) + 22.7193f) / wt * 100f

    val fatPct get() = bfrRaw().coerceIn(5f, 45f)
    val fatKg get() = fatPct * wt / 100f

    val visceral: Float
        get() {
            val v = if (male) h * -0.2675f + wt * 0.42f + age * 0.1462f + z * 0.0123f + 13.9871f
            else h * -0.1651f + wt * 0.2628f + age * 0.0649f + z * 0.0024f + 12.3445f
            var r = v.toInt().toFloat()
            if (v - r >= 0.5f) r += 0.5f
            return r.coerceIn(1f, 59f)
        }

    val waterPct: Float
        get() {
            val v = if (male) (h * 0.0939f + 0.3758f * wt - age * 0.0032f - z * 0.006925f + 0.097f) / wt * 100f
            else (h * 0.0877f + 0.2973f * wt + age * 0.0128f - z * 0.00603f + 0.5175f) / wt * 100f
            return v.coerceIn(20f, 85f)
        }

    private fun slmRaw(): Float {
        val b = bfrRaw()
        if (b > 45f) return wt - 0.05f * wt - 4f
        if (b < 5f) return wt - 0.05f * wt - 1f
        val v = if (male) h * 0.2867f + wt * 0.3894f - age * 0.0408f - z * 0.01235f - 15.7665f
        else h * 0.3186f + wt * 0.1934f - age * 0.0206f - z * 0.0132f - 16.4556f
        return v.coerceIn(20f, 70f)
    }

    /** Skeletal muscle mass in kg. */
    val muscleKg get() = (h * 0.2573f + wt * 0.1745f - age * 0.0161f + sex * 2.4269f - z * 0.017f - 20.2165f).coerceIn(20f, 70f)
    val musclePct get() = muscleKg / wt * 100f

    /** Bone (mineral) mass in kg. */
    val boneKg get() = (wt - fatKg - slmRaw()).coerceIn(1f, 4f)

    val proteinPct get() = (slmRaw() - waterPct * wt / 100f) / wt * 100f

    val bmr get() = if (male) wt * 13.7f + h * 5f - age * 6.8f + 66f else wt * 9.6f + h * 1.8f - age * 4.7f + 655f

    val bodyAge: Int
        get() {
            val v = if (male) h * -0.7471f + wt * 0.9161f + age * 0.4184f + z * 0.0517f + 54.2267f
            else h * -1.1165f + wt * 1.5784f + age * 0.4615f + z * 0.0415f + 83.2548f
            return v.toInt().coerceIn(18, 80)
        }

    /** How far the weight is from the standard weight, in percent. */
    val obesityPct: Float
        get() {
            val bw = if (male) (h - 80f) * 0.7f else (h - 70f) * 0.6f
            return (wt - bw) / bw * 100f
        }

    companion object {
        /** Builds a measurement from what the scale sent, adding the computed values the scale did not provide. */
        fun measure(timeMs: Long, weightKg: Double, impedance: Double, profile: Profile?, fromScale: ScaleBody?): Measurement {
            if (profile == null || !profile.valid) return Measurement(timeMs, round(weightKg, 2), impedance)
            val c = BodyComposition(profile.heightCm.toFloat(), weightKg.toFloat(), profile.male, profile.age, impedance.toFloat())
            val bmi = round(c.bmi.toDouble(), 1)
            val bmr = round(c.bmr.toDouble(), 0)
            if (fromScale != null) {
                val lean = weightKg * (1 - fromScale.fatPct / 100)
                return Measurement(
                    timeMs, round(weightKg, 2), impedance, bmi = bmi,
                    fatPct = fromScale.fatPct, musclePct = fromScale.musclePct.takeIf { it > 0 },
                    waterPct = fromScale.waterPct.takeIf { it > 0 }, boneKg = fromScale.boneKg.takeIf { it > 0 },
                    visceral = fromScale.visceral.takeIf { it > 0 }, leanKg = round(lean, 2),
                    bmrKcal = fromScale.bmrKcal.takeIf { it > 0 } ?: bmr,
                )
            }
            val adult = profile.age > 17
            if (impedance <= 0 || !adult) {
                return Measurement(timeMs, round(weightKg, 2), impedance, bmi = bmi, bmrKcal = bmr)
            }
            return Measurement(
                timeMs = timeMs,
                weightKg = round(weightKg, 2),
                impedance = impedance,
                bmi = bmi,
                fatPct = round(c.fatPct.toDouble(), 1),
                musclePct = round(c.musclePct.toDouble(), 1),
                waterPct = round(c.waterPct.toDouble(), 1),
                boneKg = round(c.boneKg.toDouble(), 1),
                visceral = round(c.visceral.toDouble(), 1),
                proteinPct = round(c.proteinPct.toDouble(), 1),
                leanKg = round((weightKg - c.fatKg).toDouble(), 2),
                bmrKcal = bmr,
                bodyAge = c.bodyAge,
                obesityPct = round(c.obesityPct.toDouble(), 1),
            )
        }
    }
}
