package com.shbridge.app.healthconnect

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import com.shbridge.app.model.MetricCategory
import kotlinx.coroutines.CancellationException

enum class HealthConnectAvailability {
    AVAILABLE,
    UPDATE_REQUIRED,
    UNAVAILABLE
}

/**
 * Manages Health Connect availability, feature checks, write permissions,
 * and resilient chunked insertion of records.
 */
class HealthConnectWriter(private val context: Context) {

    companion object {
        private const val CHUNK_SIZE = 200
    }

    private val client: HealthConnectClient by lazy {
        HealthConnectClient.getOrCreate(context)
    }

    fun getAvailability(): HealthConnectAvailability {
        return when (HealthConnectClient.getSdkStatus(context)) {
            HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.AVAILABLE
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                HealthConnectAvailability.UPDATE_REQUIRED
            else -> HealthConnectAvailability.UNAVAILABLE
        }
    }

    fun isSkinTemperatureSupported(): Boolean {
        return runCatching {
            client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE) ==
                HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        }.getOrDefault(false)
    }

    fun writePermissionsFor(categories: Set<MetricCategory>): Set<String> {
        val perms = mutableSetOf<String>()
        categories.forEach { cat ->
            when (cat) {
                MetricCategory.STEPS ->
                    perms.add(HealthPermission.getWritePermission(StepsRecord::class))
                MetricCategory.ACTIVITY_SUMMARY -> {
                    perms.add(HealthPermission.getWritePermission(ActiveCaloriesBurnedRecord::class))
                    perms.add(HealthPermission.getWritePermission(TotalCaloriesBurnedRecord::class))
                    perms.add(HealthPermission.getWritePermission(DistanceRecord::class))
                }
                MetricCategory.HEART_RATE ->
                    perms.add(HealthPermission.getWritePermission(HeartRateRecord::class))
                MetricCategory.ESTIMATED_RHR ->
                    perms.add(HealthPermission.getWritePermission(RestingHeartRateRecord::class))
                MetricCategory.SLEEP ->
                    perms.add(HealthPermission.getWritePermission(SleepSessionRecord::class))
                MetricCategory.BLOOD_OXYGEN ->
                    perms.add(HealthPermission.getWritePermission(OxygenSaturationRecord::class))
                MetricCategory.SKIN_TEMPERATURE -> {
                    if (isSkinTemperatureSupported()) {
                        perms.add(HealthPermission.getWritePermission(SkinTemperatureRecord::class))
                    }
                }
                MetricCategory.BODY_TEMPERATURE ->
                    perms.add(HealthPermission.getWritePermission(BodyTemperatureRecord::class))
                MetricCategory.BODY_COMPOSITION -> {
                    perms.add(HealthPermission.getWritePermission(WeightRecord::class))
                    perms.add(HealthPermission.getWritePermission(HeightRecord::class))
                    perms.add(HealthPermission.getWritePermission(BodyFatRecord::class))
                    perms.add(HealthPermission.getWritePermission(LeanBodyMassRecord::class))
                    perms.add(HealthPermission.getWritePermission(BodyWaterMassRecord::class))
                    perms.add(HealthPermission.getWritePermission(BasalMetabolicRateRecord::class))
                }
                MetricCategory.BLOOD_PRESSURE ->
                    perms.add(HealthPermission.getWritePermission(BloodPressureRecord::class))
                MetricCategory.BLOOD_GLUCOSE ->
                    perms.add(HealthPermission.getWritePermission(BloodGlucoseRecord::class))
                MetricCategory.FLOORS_CLIMBED ->
                    perms.add(HealthPermission.getWritePermission(FloorsClimbedRecord::class))
                MetricCategory.EXERCISE -> {
                    perms.add(HealthPermission.getWritePermission(ExerciseSessionRecord::class))
                    perms.add(HealthPermission.PERMISSION_WRITE_EXERCISE_ROUTE)
                    perms.add(HealthPermission.getWritePermission(TotalCaloriesBurnedRecord::class))
                    perms.add(HealthPermission.getWritePermission(DistanceRecord::class))
                    perms.add(HealthPermission.getWritePermission(Vo2MaxRecord::class))
                    perms.add(HealthPermission.getWritePermission(ElevationGainedRecord::class))
                    perms.add(HealthPermission.getWritePermission(SpeedRecord::class))
                    perms.add(HealthPermission.getWritePermission(PowerRecord::class))
                }
                MetricCategory.WATER_INTAKE ->
                    perms.add(HealthPermission.getWritePermission(HydrationRecord::class))
                MetricCategory.NUTRITION ->
                    perms.add(HealthPermission.getWritePermission(NutritionRecord::class))
            }
        }
        return perms
    }

    suspend fun getGrantedPermissions(): Set<String> {
        return client.permissionController.getGrantedPermissions()
    }

    /**
     * Inserts records in chunks of [CHUNK_SIZE] to avoid Binder IPC payload limits.
     * If a chunk fails (e.g., due to a single malformed record), retries individually
     * so valid records still succeed and reports skipped failures cleanly.
     */
    suspend fun insertRecordsChunked(
        records: List<Record>,
        onWarning: (String) -> Unit = {}
    ): Int {
        if (records.isEmpty()) return 0
        var written = 0
        for (chunk in records.chunked(CHUNK_SIZE)) {
            try {
                val resp = client.insertRecords(chunk)
                written += resp.recordIdsList.size
            } catch (ce: CancellationException) {
                throw ce
            } catch (chunkErr: Throwable) {
                // Retry record-by-record to isolate any single invalid sample
                var chunkFailures = 0
                for (record in chunk) {
                    try {
                        val resp = client.insertRecords(listOf(record))
                        written += resp.recordIdsList.size
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (singleErr: Throwable) {
                        chunkFailures++
                        if (chunkFailures <= 3) {
                            onWarning(
                                "单条写入失败 (${record::class.simpleName}): ${singleErr.message}"
                            )
                        }
                    }
                }
                if (chunkFailures > 3) {
                    onWarning("同一批次中另有 ${chunkFailures - 3} 条写入失败 (批次原因: ${chunkErr.message})")
                }
            }
        }
        return written
    }
}
