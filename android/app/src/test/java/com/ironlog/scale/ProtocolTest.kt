package com.ironlog.scale

import com.ironlog.scale.ble.Family
import com.ironlog.scale.ble.ScaleProtocol
import com.ironlog.scale.ble.WeightUnit
import com.ironlog.scale.body.BodyComposition
import com.ironlog.scale.body.Measurement
import com.ironlog.scale.body.Profile
import com.ironlog.scale.drive.IronLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class ProtocolTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** Wraps a manufacturer payload in a full advertisement with a flags structure in front. */
    private fun ad(payload: ByteArray) = bytes(2, 0x01, 0x06) + byteArrayOf((payload.size + 1).toByte(), 0xFF.toByte()) + payload

    @Test fun broadcastV1StableWithImpedance() {
        // CA 20 len, product id 4 bytes, fat-capable, property 0x01 (kg, 1 decimal, stable), seq 7, 72.4 kg, 512.3 ohm
        val p = bytes(0xCA, 0x20, 0x0B, 0x41, 0xB2, 0x6C, 0x00, 0x01, 0x01, 0x07, 0x02, 0xD4, 0x14, 0x03)
        val f = ScaleProtocol.parseAdvertisement(ad(p))!!
        assertEquals(Family.BROADCAST_V1, f.family)
        assertEquals(72.4, f.weightKg, 1e-9)
        assertTrue(f.stable)
        assertEquals(512.3, f.impedance, 1e-9)
        assertEquals(7, f.seq)
        assertTrue(f.canMeasureFat)
    }

    @Test fun broadcastV2Pounds() {
        // C0, seq 3, 1600 (lb, 1 decimal => 160.0 lb), impedance 0, product 0x0001, property: lb (bits 4-3 = 10), stable, fat bit 5
        val prop = 0b0011_0001
        val p = bytes(0xC0, 0x03, 0x06, 0x40, 0x00, 0x00, 0x00, 0x01, prop)
        val f = ScaleProtocol.parseAdvertisement(ad(p))!!
        assertEquals(Family.BROADCAST_V2, f.family)
        assertEquals(WeightUnit.LB, f.unit)
        assertEquals(72.57, f.weightKg, 0.01)
        assertTrue(f.stable)
        assertTrue(f.canMeasureFat)
    }

    @Test fun twoDecimalsAndJin() {
        // property bits 2-1 = 10 => two decimals; bits 4-3 = 01 => jin
        val (kg, shown) = ScaleProtocol.weight(0x38.toByte(), 0x7C.toByte(), 0b0000_1100, false)
        assertEquals(72.30, kg, 1e-9) // 14460 / 100 = 144.60 jin = 72.30 kg
        assertEquals("144.60 jin", shown)
    }

    @Test fun cloudAdvertisementAndFrame() {
        val p = bytes(0xFF, 0xF0, 0x01, 0x00, 0x48, 0x1C, 0x11, 0x22, 0x33, 0x44) // 0x1C48 = 7240, 2 decimals => 72.40
        val f = ScaleProtocol.parseAdvertisement(ad(p))!!
        assertEquals(Family.OKOK_CLOUD, f.family)
        assertEquals(72.4, f.weightKg, 1e-9)
        assertTrue(f.family.needsConnection)

        // Final measurement on 2A9C: flags 06 03, 2026-12-20 08:30:15, impedance 5123 (=512.3), weight 7240, property 0
        val v = bytes(0x06, 0x03, 0xEA, 0x07, 12, 20, 8, 30, 15, 0x03, 0x14, 0x48, 0x1C, 0, 0, 0x00)
        val m = ScaleProtocol.parseCloudFrame(v, final = true, productId = 0, zone = ZoneOffset.UTC)!!
        assertEquals(72.4, m.weightKg, 1e-9)
        assertEquals(512.3, m.impedance, 1e-9)
        assertEquals(LocalDateTime.of(2026, 12, 20, 8, 30, 15).toInstant(ZoneOffset.UTC), m.time)
        assertTrue(m.stable)
    }

    @Test fun v11MultiPacketResult() {
        val a = ScaleProtocol.V11Assembler()
        // Body: 4 unused + property + 1 + role(4) + weight 724 + fat 225 + water 551 + muscle 300 (30.0 kg) + bmr 1650 + visceral 80 + bone 31
        val body = bytes(0, 0, 0, 0, 0x01, 0, 0, 0, 0, 1, 0x02, 0xD4, 0x00, 0xE1, 0x02, 0x27, 0x01, 0x2C, 0x06, 0x72, 0x00, 0x50, 0x1F)
        val p1 = bytes(0xCA, 0x11, 14 + 2, 0x12, 0x12) + body.copyOfRange(0, 14)
        val p2 = bytes(0xCA, 0x11, 9 + 2, 0x12, 0x22) + body.copyOfRange(14, 23)
        assertNull(a.feed(p1))
        val f = a.feed(p2)!!
        assertEquals(72.4, f.weightKg, 1e-9)
        val b = f.scaleBody!!
        assertEquals(22.5, b.fatPct, 1e-9)
        assertEquals(55.1, b.waterPct, 1e-9)
        assertEquals(41.4, b.musclePct, 0.05)
        assertEquals(1650.0, b.bmrKcal, 1e-9)
        assertEquals(3.1, b.boneKg, 1e-9)
    }

    @Test fun userInfoChecksum() {
        val b = ScaleProtocol.userInfoV11(123456, true, 30, 178, 72.4, 1_700_000_000)
        assertEquals(20, b.size)
        var x = 0
        for (i in 1..18) x = x xor (b[i].toInt() and 0xFF)
        assertEquals(x.toByte(), b[19])
        assertEquals((30 or 0x80).toByte(), b[15])
    }

    @Test fun unrelatedAdvertIgnored() {
        assertNull(ScaleProtocol.parseAdvertisement(ad(bytes(0x4C, 0x00, 0x02, 0x15))))
    }

    @Test fun bodyCompositionIsPlausible() {
        val m = BodyComposition.measure(0, 72.4, 512.3, Profile(178, 30, true), null)
        assertNotNull(m.fatPct)
        assertTrue("fat ${m.fatPct}", m.fatPct!! in 10.0..25.0)
        assertTrue("water ${m.waterPct}", m.waterPct!! in 45.0..70.0)
        assertTrue("bone ${m.boneKg}", m.boneKg!! in 1.0..4.0)
        assertEquals(22.9, m.bmi!!, 0.05)
        assertEquals(1744.0, m.bmrKcal!!, 1.0)
        // No impedance: weight, BMI and BMR only.
        val w = BodyComposition.measure(0, 72.4, 0.0, Profile(178, 30, true), null)
        assertNull(w.fatPct)
        assertNotNull(w.bmi)
    }

    @Test fun ironLogEntryUsesIronLogFields() {
        val t = LocalDateTime.of(2026, 12, 20, 23, 30).toInstant(ZoneOffset.UTC).toEpochMilli()
        val m = Measurement(t, 72.4, 512.3, bmi = 22.9, fatPct = 18.2, leanKg = 59.22, bmrKcal = 1744.0, bodyAge = 28)
        val e = IronLog.entry(m, ZoneOffset.UTC)
        assertEquals("2026-12-20", e.getString("d"))
        val v = e.getJSONObject("v")
        assertEquals(72.4, v.getDouble("kg"), 1e-9)
        assertEquals(18.2, v.getDouble("fat"), 1e-9)
        assertEquals(59.22, v.getDouble("lbm"), 1e-9)
        assertEquals(1744, v.getLong("bmr"))
        assertEquals(28, v.getInt("age"))
        assertFalse(v.has("muscle")) // not measured, so Iron Log keeps whatever it had
        // The day follows the phone's time zone, not UTC.
        assertEquals("2026-12-21", IronLog.entry(m, ZoneOffset.ofHoursMinutes(5, 30)).getString("d"))
    }
}
