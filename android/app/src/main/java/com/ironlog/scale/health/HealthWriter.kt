package com.ironlog.scale.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import com.ironlog.scale.body.Measurement
import java.time.Instant
import java.time.ZoneId

/** Writes weigh-ins to Health Connect. */
class HealthWriter(private val context: Context) {

    val permissions = setOf(
        HealthPermission.getWritePermission(WeightRecord::class),
        HealthPermission.getWritePermission(BodyFatRecord::class),
        HealthPermission.getWritePermission(LeanBodyMassRecord::class),
        HealthPermission.getWritePermission(BoneMassRecord::class),
        HealthPermission.getWritePermission(BodyWaterMassRecord::class),
        HealthPermission.getWritePermission(BasalMetabolicRateRecord::class),
    )

    fun status(): Int = HealthConnectClient.getSdkStatus(context)

    val available get() = status() == HealthConnectClient.SDK_AVAILABLE

    private val client by lazy { HealthConnectClient.getOrCreate(context) }

    suspend fun granted(): Set<String> = client.permissionController.getGrantedPermissions()

    suspend fun hasAll(): Boolean = granted().containsAll(permissions)

    /** Saves one weigh-in. Each record has a fixed id per weigh-in, so saving again updates instead of duplicating. */
    suspend fun write(m: Measurement): Int {
        val granted = granted()
        val time = Instant.ofEpochMilli(m.timeMs)
        val zone = ZoneId.systemDefault().rules.getOffset(time)
        val device = Device(type = Device.TYPE_SCALE, manufacturer = "Chipsea", model = "OKOK scale")
        fun meta(kind: String) = Metadata.autoRecorded(device = device, clientRecordId = "ironscale-$kind-${m.timeMs}", clientRecordVersion = 1)

        val records = mutableListOf<Record>()
        fun ok(cls: kotlin.reflect.KClass<out Record>) = HealthPermission.getWritePermission(cls) in granted

        if (ok(WeightRecord::class)) records += WeightRecord(time, zone, Mass.kilograms(m.weightKg), meta("weight"))
        if (ok(BodyFatRecord::class)) m.fatPct?.let { records += BodyFatRecord(time, zone, Percentage(it), meta("fat")) }
        if (ok(LeanBodyMassRecord::class)) m.leanKg?.let { records += LeanBodyMassRecord(time, zone, Mass.kilograms(it), meta("lean")) }
        if (ok(BoneMassRecord::class)) m.boneKg?.let { records += BoneMassRecord(time, zone, Mass.kilograms(it), meta("bone")) }
        if (ok(BodyWaterMassRecord::class)) m.waterKg?.let { records += BodyWaterMassRecord(time, zone, Mass.kilograms(it), meta("water")) }
        if (ok(BasalMetabolicRateRecord::class)) m.bmrKcal?.let {
            records += BasalMetabolicRateRecord(time, zone, Power.kilocaloriesPerDay(it), meta("bmr"))
        }
        if (records.isEmpty()) return 0
        client.insertRecords(records)
        return records.size
    }
}
