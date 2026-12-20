package com.shbridge.app.model

import java.time.Instant
import java.time.ZoneOffset

/**
 * All transferable metric categories from Samsung Health Data SDK to Android Health Connect.
 */
enum class MetricCategory(
    val title: String,
    val subtitle: String,
    val nativeSyncOftenMissing: Boolean = false
) {
    STEPS(
        title = "步数 (分钟级高精度分桶)",
        subtitle = "StepsType.TOTAL (1/5/15分钟级) → StepsRecord",
        nativeSyncOftenMissing = true
    ),
    ACTIVITY_SUMMARY(
        title = "日常活动消耗与距离",
        subtitle = "ActivitySummary (日级) → ActiveCalories + TotalCalories + Distance",
        nativeSyncOftenMissing = true
    ),
    HEART_RATE(
        title = "心率 (含连续序列)",
        subtitle = "HEART_RATE → HeartRateRecord",
        nativeSyncOftenMissing = false
    ),
    ESTIMATED_RHR(
        title = "静息心率 (睡眠心率推算)",
        subtitle = "基于睡眠期心率第10百分位估算 → RestingHeartRateRecord",
        nativeSyncOftenMissing = true
    ),
    SLEEP(
        title = "睡眠与分期",
        subtitle = "SLEEP (清醒/浅睡/深睡/REM) → SleepSessionRecord",
        nativeSyncOftenMissing = false
    ),
    BLOOD_OXYGEN(
        title = "血氧 SpO2 (含睡眠关联)",
        subtitle = "BLOOD_OXYGEN + Sleep关联 → OxygenSaturationRecord",
        nativeSyncOftenMissing = true
    ),
    SKIN_TEMPERATURE(
        title = "皮肤温度 (含睡眠关联)",
        subtitle = "SKIN_TEMPERATURE + Sleep关联 → SkinTemperatureRecord",
        nativeSyncOftenMissing = true
    ),
    BODY_TEMPERATURE(
        title = "体温",
        subtitle = "BODY_TEMPERATURE → BodyTemperatureRecord",
        nativeSyncOftenMissing = false
    ),
    BODY_COMPOSITION(
        title = "身体成分 (体脂/肌肉/体水分/BMR)",
        subtitle = "BODY_COMPOSITION → Weight/Height/BodyFat/LeanMass/BodyWater/BMR",
        nativeSyncOftenMissing = true
    ),
    BLOOD_PRESSURE(
        title = "血压",
        subtitle = "BLOOD_PRESSURE → BloodPressureRecord",
        nativeSyncOftenMissing = false
    ),
    BLOOD_GLUCOSE(
        title = "血糖 (含 CGM 序列)",
        subtitle = "BLOOD_GLUCOSE → BloodGlucoseRecord",
        nativeSyncOftenMissing = false
    ),
    FLOORS_CLIMBED(
        title = "爬楼层数",
        subtitle = "FLOORS_CLIMBED → FloorsClimbedRecord",
        nativeSyncOftenMissing = true
    ),
    EXERCISE(
        title = "运动记录、GPS路线与进阶指标",
        subtitle = "EXERCISE + Route + VO2Max/爬升/速度/功率 → ExerciseSession 等",
        nativeSyncOftenMissing = true
    ),
    WATER_INTAKE(
        title = "饮水量",
        subtitle = "WATER_INTAKE → HydrationRecord",
        nativeSyncOftenMissing = false
    ),
    NUTRITION(
        title = "饮食与营养素",
        subtitle = "NUTRITION → NutritionRecord",
        nativeSyncOftenMissing = false
    );

    companion object {
        val allSet: Set<MetricCategory> = entries.toSet()
        val gapFillSet: Set<MetricCategory> = entries.filter { it.nativeSyncOftenMissing }.toSet()
    }
}

enum class SyncRangePreset(val label: String, val days: Long) {
    TODAY("今天", 1),
    LAST_7_DAYS("近 7 天", 7),
    LAST_30_DAYS("近 30 天", 30),
    LAST_90_DAYS("近 90 天", 90),
    LAST_180_DAYS("近 180 天", 180)
}

enum class MetricSyncStatus {
    IDLE,
    SYNCING,
    SUCCESS,
    SKIPPED,
    ERROR
}

data class MetricSyncResult(
    val category: MetricCategory,
    val status: MetricSyncStatus = MetricSyncStatus.IDLE,
    val readCount: Int = 0,
    val writtenCount: Int = 0,
    val message: String = ""
)

data class SyncLogEntry(
    val timestampText: String,
    val level: LogLevel,
    val message: String
)

enum class LogLevel {
    INFO, SUCCESS, WARN, ERROR
}

// =============================================================================
// Intermediate Domain Models (Decoupled from Samsung SDK & Health Connect SDK)
// =============================================================================

data class BridgeStepBucket(
    val id: String,
    val startTime: Instant,
    val endTime: Instant,
    val zoneOffset: ZoneOffset,
    val count: Long
)

data class BridgeActivitySummary(
    val id: String,
    val startTime: Instant,
    val endTime: Instant,
    val zoneOffset: ZoneOffset,
    val activeCaloriesKcal: Double? = null,
    val totalCaloriesKcal: Double? = null,
    val distanceMeters: Double? = null
)

data class BridgeHeartRateSample(
    val time: Instant,
    val bpm: Long
)

data class BridgeHeartRateRecord(
    val id: String,
    val startTime: Instant,
    val endTime: Instant,
    val zoneOffset: ZoneOffset,
    val samples: List<BridgeHeartRateSample>
)

data class BridgeRestingHeartRate(
    val id: String,
    val time: Instant,
    val zoneOffset: ZoneOffset,
    val bpm: Long
)

data class BridgeSleepStage(
    val startTime: Instant,
    val endTime: Instant,
    val stageName: String
)

data class BridgeSleepSession(
    val id: String,
    val parentUid: String,
    val startTime: Instant,
    val endTime: Instant,
    val zoneOffset: ZoneOffset,
    val stages: List<BridgeSleepStage>
)

data class BridgeBloodOxygen(
    val id: String,
    val time: Instant,
    val zoneOffset: ZoneOffset,
    val percentage: Double
)

data class BridgeSkinTempSample(
    val time: Instant,
    val tempCelsius: Double
)

data class BridgeSkinTempWindow(
    val id: String,
    val startTime: Instant,
    val endTime: Instant,
    val zoneOffset: ZoneOffset,
    val samples: List<BridgeSkinTempSample>
)

data class BridgeBodyTemperature(
    val id: String,
    val time: Instant,
    val zoneOffset: ZoneOffset,
    val tempCelsius: Double
)

data class BridgeBodyComposition(
    val id: String,
    val time: Instant,
    val zoneOffset: ZoneOffset,
    val weightKg: Double? = null,
    val heightCm: Double? = null,
    val bodyFatPercent: Double? = null,
    val fatFreeMassKg: Double? = null,
    val skeletalMuscleMassKg: Double? = null,
    val totalBodyWaterLiters: Double? = null,
    val basalMetabolicRateKcalPerDay: Double? = null
)

data class BridgeBloodPressure(
    val id: String,
    val time: Instant,
    val zoneOffset: ZoneOffset,
    val systolicMmHg: Double,
    val diastolicMmHg: Double,
    val pulseRate: Int? = null
)

data class BridgeBloodGlucose(
    val id: String,
    val time: Instant,
    val zoneOffset: ZoneOffset,
    val levelMmolPerL: Double,
    val mealStatusName: String? = null,
    val measurementTypeName: String? = null,
    val sampleSourceName: String? = null
)

data class BridgeFloorsClimbed(
    val id: String,
    val startTime: Instant,
    val endTime: Instant,
    val zoneOffset: ZoneOffset,
    val floors: Double
)

data class BridgeExerciseLocation(
    val timestamp: Instant,
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double? = null,
    val accuracyMeters: Double? = null
)

data class BridgeSpeedSample(
    val timestamp: Instant,
    val metersPerSecond: Double
)

data class BridgePowerSample(
    val timestamp: Instant,
    val watts: Double
)

data class BridgeExerciseSession(
    val id: String,
    val startTime: Instant,
    val endTime: Instant,
    val zoneOffset: ZoneOffset,
    val exerciseTypeName: String,
    val customTitle: String? = null,
    val caloriesKcal: Double? = null,
    val distanceMeters: Double? = null,
    val vo2Max: Double? = null,
    val altitudeGainMeters: Double? = null,
    val route: List<BridgeExerciseLocation> = emptyList(),
    val speedSamples: List<BridgeSpeedSample> = emptyList(),
    val powerSamples: List<BridgePowerSample> = emptyList()
)

data class BridgeWaterIntake(
    val id: String,
    val startTime: Instant,
    val endTime: Instant,
    val zoneOffset: ZoneOffset,
    val amountMl: Double
)

data class BridgeNutrition(
    val id: String,
    val startTime: Instant,
    val endTime: Instant,
    val zoneOffset: ZoneOffset,
    val title: String? = null,
    val mealTypeName: String? = null,
    val caloriesKcal: Double? = null,
    val proteinGrams: Double? = null,
    val carbohydrateGrams: Double? = null,
    val totalFatGrams: Double? = null,
    val saturatedFatGrams: Double? = null,
    val transFatGrams: Double? = null,
    val polyunsaturatedFatGrams: Double? = null,
    val monounsaturatedFatGrams: Double? = null,
    val dietaryFiberGrams: Double? = null,
    val sugarGrams: Double? = null,
    val cholesterolMg: Double? = null,
    val sodiumMg: Double? = null,
    val potassiumMg: Double? = null
)
