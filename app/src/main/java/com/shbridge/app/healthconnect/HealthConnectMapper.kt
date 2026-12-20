package com.shbridge.app.healthconnect

import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.*
import com.shbridge.app.model.*
import kotlinx.coroutines.CancellationException
import java.time.Duration
import java.time.Instant

/**
 * Pure mappers from internal Bridge domain models to Android Health Connect 1.1.0 Records.
 * Every record uses deterministic [Metadata.clientRecordId] + monotonic [clientRecordVersion]
 * so repeated manual syncs update/deduplicate cleanly across Android 10-16.
 *
 * All [Record] constructors execute inside per-record fault isolation so a single malformed
 * sample never aborts the entire metric category.
 */
object HealthConnectMapper {

    private const val MAX_WARNINGS_PER_CATEGORY = 5
    private const val MAX_CLOCK_SKEW_SECONDS = 300L

    private fun meta(
        clientId: String,
        clientRecordVersion: Long,
        deviceType: Int = Device.TYPE_UNKNOWN
    ): Metadata {
        return Metadata.unknownRecordingMethod(
            clientRecordId = "sh_bridge_$clientId",
            clientRecordVersion = clientRecordVersion.coerceAtLeast(1L),
            device = Device(type = deviceType)
        )
    }

    private class RecordBuildTracker(
        private val label: String,
        private val onWarning: ((String) -> Unit)?
    ) {
        private var failures = 0
        private var warnings = 0

        fun warn(message: String) {
            warnings++
            if (warnings <= MAX_WARNINGS_PER_CATEGORY) {
                onWarning?.invoke("[$label] $message")
            }
        }

        inline fun <T> build(block: () -> T): T? {
            return try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                failures++
                if (failures <= MAX_WARNINGS_PER_CATEGORY) {
                    onWarning?.invoke("[$label] 跳过异常记录: ${t.message ?: t::class.java.simpleName}")
                }
                null
            }
        }

        fun reportOverflow() {
            if (failures > MAX_WARNINGS_PER_CATEGORY) {
                onWarning?.invoke("[$label] 另有 ${failures - MAX_WARNINGS_PER_CATEGORY} 条异常记录被跳过")
            }
            if (warnings > MAX_WARNINGS_PER_CATEGORY) {
                onWarning?.invoke("[$label] 另有 ${warnings - MAX_WARNINGS_PER_CATEGORY} 条校验警告未逐条显示")
            }
        }
    }

    private fun sanitizeInstant(
        time: Instant,
        now: Instant,
        tracker: RecordBuildTracker
    ): Instant? {
        if (!time.isAfter(now)) return time
        val skewSeconds = Duration.between(now, time).seconds
        return if (skewSeconds <= MAX_CLOCK_SKEW_SECONDS) {
            now
        } else {
            tracker.warn("跳过未来时间戳记录 ($time > $now)")
            null
        }
    }

    private fun sanitizeInterval(
        start: Instant,
        end: Instant,
        now: Instant,
        tracker: RecordBuildTracker
    ): Pair<Instant, Instant>? {
        val effectiveStart = if (start.isAfter(now)) {
            val skewSeconds = Duration.between(now, start).seconds
            if (skewSeconds <= MAX_CLOCK_SKEW_SECONDS) {
                now.minusMillis(2L)
            } else {
                tracker.warn("跳过未来时间段记录 ($start -> $end)")
                return null
            }
        } else {
            start
        }
        val effectiveEnd = minOf(end, now)
        // Health Connect platform IPC truncates timestamps to epoch milliseconds.
        if (effectiveEnd.toEpochMilli() <= effectiveStart.toEpochMilli()) {
            return null
        }
        return effectiveStart to effectiveEnd
    }

    // 1. Steps
    fun mapSteps(
        items: List<BridgeStepBucket>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<StepsRecord> {
        val tracker = RecordBuildTracker("步数", onWarning)
        return items.mapNotNull { item ->
            if (item.count !in 1L..1_000_000L) return@mapNotNull null
            val (sTime, eTime) = sanitizeInterval(item.startTime, item.endTime, now, tracker)
                ?: return@mapNotNull null
            tracker.build {
                StepsRecord(
                    count = item.count,
                    startTime = sTime,
                    startZoneOffset = item.zoneOffset,
                    endTime = eTime,
                    endZoneOffset = item.zoneOffset,
                    metadata = meta(item.id, clientRecordVersion)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 2. Activity Summary (Active Calories + Total Calories + Distance)
    fun mapActivitySummary(
        items: List<BridgeActivitySummary>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<Record> {
        val tracker = RecordBuildTracker("活动汇总", onWarning)
        val out = mutableListOf<Record>()
        items.forEach { item ->
            val (sTime, eTime) = sanitizeInterval(item.startTime, item.endTime, now, tracker)
                ?: return@forEach
            item.activeCaloriesKcal?.takeIf { it.isFinite() && it in 0.001..1_000_000.0 }?.let { kcal ->
                tracker.build {
                    ActiveCaloriesBurnedRecord(
                        energy = Energy.kilocalories(kcal),
                        startTime = sTime,
                        startZoneOffset = item.zoneOffset,
                        endTime = eTime,
                        endZoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_active_cal", clientRecordVersion)
                    )
                }?.let { out.add(it) }
            }
            item.totalCaloriesKcal?.takeIf { it.isFinite() && it in 0.001..1_000_000.0 }?.let { kcal ->
                tracker.build {
                    TotalCaloriesBurnedRecord(
                        energy = Energy.kilocalories(kcal),
                        startTime = sTime,
                        startZoneOffset = item.zoneOffset,
                        endTime = eTime,
                        endZoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_total_cal", clientRecordVersion)
                    )
                }?.let { out.add(it) }
            }
            item.distanceMeters?.takeIf { it.isFinite() && it in 0.001..1_000_000.0 }?.let { meters ->
                tracker.build {
                    DistanceRecord(
                        distance = Length.meters(meters),
                        startTime = sTime,
                        startZoneOffset = item.zoneOffset,
                        endTime = eTime,
                        endZoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_dist", clientRecordVersion)
                    )
                }?.let { out.add(it) }
            }
        }
        tracker.reportOverflow()
        return out
    }

    // 3. Heart Rate
    fun mapHeartRate(
        items: List<BridgeHeartRateRecord>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<HeartRateRecord> {
        val tracker = RecordBuildTracker("心率", onWarning)
        return items.mapNotNull { item ->
            if (item.samples.isEmpty()) return@mapNotNull null
            val (sTime, eTime) = sanitizeInterval(item.startTime, item.endTime, now, tracker)
                ?: return@mapNotNull null
            val hcSamples = item.samples
                .mapNotNull { s ->
                    if (s.bpm !in 1L..300L) return@mapNotNull null
                    val clamped = clampInstant(s.time, sTime, eTime)
                    HeartRateRecord.Sample(time = clamped, beatsPerMinute = s.bpm)
                }
                .sortedBy { it.time }
                .distinctBy { it.time.toEpochMilli() }
            if (hcSamples.isEmpty()) return@mapNotNull null

            tracker.build {
                HeartRateRecord(
                    startTime = sTime,
                    startZoneOffset = item.zoneOffset,
                    endTime = eTime,
                    endZoneOffset = item.zoneOffset,
                    samples = hcSamples,
                    metadata = meta(item.id, clientRecordVersion, Device.TYPE_WATCH)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 4. Resting Heart Rate (Estimated from Sleep Heart Rate)
    fun mapRestingHeartRate(
        items: List<BridgeRestingHeartRate>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<RestingHeartRateRecord> {
        val tracker = RecordBuildTracker("静息心率推算", onWarning)
        return items.mapNotNull { item ->
            if (item.bpm !in 20L..200L) return@mapNotNull null
            val ts = sanitizeInstant(item.time, now, tracker) ?: return@mapNotNull null
            tracker.build {
                RestingHeartRateRecord(
                    beatsPerMinute = item.bpm,
                    time = ts,
                    zoneOffset = item.zoneOffset,
                    metadata = meta(item.id, clientRecordVersion, Device.TYPE_WATCH)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 5. Sleep Sessions & Stages
    fun mapSleep(
        items: List<BridgeSleepSession>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<SleepSessionRecord> {
        val tracker = RecordBuildTracker("睡眠", onWarning)
        return items.mapNotNull { item ->
            val (sTime, eTime) = sanitizeInterval(item.startTime, item.endTime, now, tracker)
                ?: return@mapNotNull null

            // Health Connect strictly requires all stages to be within [startTime, endTime] and non-overlapping.
            val cleanedStages = item.stages
                .mapNotNull { st ->
                    val s = maxOf(st.startTime, sTime)
                    val e = minOf(st.endTime, eTime)
                    if (e.toEpochMilli() <= s.toEpochMilli()) return@mapNotNull null
                    SleepSessionRecord.Stage(
                        startTime = s,
                        endTime = e,
                        stage = mapSleepStageType(st.stageName)
                    )
                }
                .sortedBy { it.startTime }

            val nonOverlapping = mutableListOf<SleepSessionRecord.Stage>()
            var cursor = sTime
            for (st in cleanedStages) {
                val adjStart = maxOf(st.startTime, cursor)
                if (st.endTime.toEpochMilli() > adjStart.toEpochMilli()) {
                    nonOverlapping.add(
                        SleepSessionRecord.Stage(
                            startTime = adjStart,
                            endTime = st.endTime,
                            stage = st.stage
                        )
                    )
                    cursor = st.endTime
                }
            }

            tracker.build {
                SleepSessionRecord(
                    startTime = sTime,
                    startZoneOffset = item.zoneOffset,
                    endTime = eTime,
                    endZoneOffset = item.zoneOffset,
                    stages = nonOverlapping,
                    metadata = meta(item.id, clientRecordVersion, Device.TYPE_WATCH)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 6. Blood Oxygen (SpO2)
    fun mapBloodOxygen(
        items: List<BridgeBloodOxygen>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<OxygenSaturationRecord> {
        val tracker = RecordBuildTracker("血氧", onWarning)
        return items.mapNotNull { item ->
            if (!item.percentage.isFinite() || item.percentage !in 0.0..100.0) return@mapNotNull null
            val ts = sanitizeInstant(item.time, now, tracker) ?: return@mapNotNull null
            tracker.build {
                OxygenSaturationRecord(
                    percentage = Percentage(item.percentage),
                    time = ts,
                    zoneOffset = item.zoneOffset,
                    metadata = meta(item.id, clientRecordVersion, Device.TYPE_WATCH)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 7. Skin Temperature (Baseline + Deltas, half-open [startTime, endTime))
    fun mapSkinTemperature(
        items: List<BridgeSkinTempWindow>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<SkinTemperatureRecord> {
        val tracker = RecordBuildTracker("皮肤温度", onWarning)
        return items.mapNotNull { item ->
            val validSamples = item.samples.filter {
                it.tempCelsius.isFinite() && it.tempCelsius in 15.0..45.0
            }
            if (validSamples.isEmpty()) return@mapNotNull null

            // HC 1.1.0 SkinTemperatureRecord enforces strictly half-open [startTime, endTime):
            // maxDelta.time MUST be strictly before endTime (at millisecond resolution).
            val desiredEnd = maxOf(item.endTime, validSamples.maxOf { it.time }.plusMillis(1L))
            val (sTime, eTime) = sanitizeInterval(item.startTime, desiredEnd, now, tracker)
                ?: return@mapNotNull null
            val maxSampleInstant = Instant.ofEpochMilli(eTime.toEpochMilli() - 1L)
            if (maxSampleInstant.isBefore(sTime)) return@mapNotNull null

            val dedupedSamples = validSamples
                .map { sample ->
                    val clampedTime = clampInstant(sample.time, sTime, maxSampleInstant)
                    BridgeSkinTempSample(time = clampedTime, tempCelsius = sample.tempCelsius)
                }
                .sortedBy { it.time }
                .distinctBy { it.time.toEpochMilli() }

            if (dedupedSamples.isEmpty()) return@mapNotNull null

            val baselineC = dedupedSamples.map { it.tempCelsius }.average()
            if (!baselineC.isFinite() || baselineC !in 15.0..45.0) return@mapNotNull null

            val deltas = dedupedSamples.mapNotNull { sample ->
                val deltaC = sample.tempCelsius - baselineC
                if (!deltaC.isFinite() || deltaC !in -30.0..30.0) return@mapNotNull null
                SkinTemperatureRecord.Delta(
                    time = sample.time,
                    delta = TemperatureDelta.celsius(deltaC)
                )
            }
            if (deltas.isEmpty()) return@mapNotNull null

            tracker.build {
                SkinTemperatureRecord(
                    startTime = sTime,
                    startZoneOffset = item.zoneOffset,
                    endTime = eTime,
                    endZoneOffset = item.zoneOffset,
                    baseline = Temperature.celsius(baselineC),
                    deltas = deltas,
                    measurementLocation = SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST,
                    metadata = meta(item.id, clientRecordVersion, Device.TYPE_WATCH)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 8. Body Temperature
    fun mapBodyTemperature(
        items: List<BridgeBodyTemperature>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<BodyTemperatureRecord> {
        val tracker = RecordBuildTracker("体温", onWarning)
        return items.mapNotNull { item ->
            if (!item.tempCelsius.isFinite() || item.tempCelsius !in 0.0..100.0) return@mapNotNull null
            val ts = sanitizeInstant(item.time, now, tracker) ?: return@mapNotNull null
            tracker.build {
                BodyTemperatureRecord(
                    temperature = Temperature.celsius(item.tempCelsius),
                    time = ts,
                    zoneOffset = item.zoneOffset,
                    metadata = meta(item.id, clientRecordVersion)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 9. Body Composition (Expands to up to 6 Health Connect Record Types)
    fun mapBodyComposition(
        items: List<BridgeBodyComposition>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<Record> {
        val tracker = RecordBuildTracker("身体成分", onWarning)
        val out = mutableListOf<Record>()
        items.forEach { item ->
            val ts = sanitizeInstant(item.time, now, tracker) ?: return@forEach
            item.weightKg?.takeIf { it.isFinite() && it in 1.0..1000.0 }?.let { kg ->
                tracker.build {
                    WeightRecord(
                        weight = Mass.kilograms(kg),
                        time = ts,
                        zoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_weight", clientRecordVersion)
                    )
                }?.let { out.add(it) }
            }
            item.heightCm?.takeIf { it.isFinite() }?.let { cm ->
                val meters = cm / 100.0
                if (meters in 0.1..3.0) {
                    tracker.build {
                        HeightRecord(
                            height = Length.meters(meters),
                            time = ts,
                            zoneOffset = item.zoneOffset,
                            metadata = meta("${item.id}_height", clientRecordVersion)
                        )
                    }?.let { out.add(it) }
                }
            }
            item.bodyFatPercent?.takeIf { it.isFinite() && it in 0.0..100.0 }?.let { pct ->
                tracker.build {
                    BodyFatRecord(
                        percentage = Percentage(pct),
                        time = ts,
                        zoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_bodyfat", clientRecordVersion)
                    )
                }?.let { out.add(it) }
            }
            // Prefer fat-free mass; fall back to skeletal muscle mass if fat-free mass is absent
            val leanMassKg = item.fatFreeMassKg ?: item.skeletalMuscleMassKg
            leanMassKg?.takeIf { it.isFinite() && it in 0.1..1000.0 }?.let { kg ->
                tracker.build {
                    LeanBodyMassRecord(
                        mass = Mass.kilograms(kg),
                        time = ts,
                        zoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_leanmass", clientRecordVersion)
                    )
                }?.let { out.add(it) }
            }
            item.totalBodyWaterLiters?.takeIf { it.isFinite() && it in 0.1..1000.0 }?.let { liters ->
                // 1 liter of body water ≈ 1 kilogram
                tracker.build {
                    BodyWaterMassRecord(
                        mass = Mass.kilograms(liters),
                        time = ts,
                        zoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_watermass", clientRecordVersion)
                    )
                }?.let { out.add(it) }
            }
            item.basalMetabolicRateKcalPerDay?.takeIf { it.isFinite() && it in 1.0..10_000.0 }?.let { kcalPerDay ->
                tracker.build {
                    BasalMetabolicRateRecord(
                        basalMetabolicRate = Power.kilocaloriesPerDay(kcalPerDay),
                        time = ts,
                        zoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_bmr", clientRecordVersion)
                    )
                }?.let { out.add(it) }
            }
        }
        tracker.reportOverflow()
        return out
    }

    // 10. Blood Pressure
    fun mapBloodPressure(
        items: List<BridgeBloodPressure>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<BloodPressureRecord> {
        val tracker = RecordBuildTracker("血压", onWarning)
        return items.mapNotNull { item ->
            if (!item.systolicMmHg.isFinite() || !item.diastolicMmHg.isFinite()) return@mapNotNull null
            if (item.systolicMmHg !in 20.0..300.0 || item.diastolicMmHg !in 10.0..200.0) return@mapNotNull null
            val ts = sanitizeInstant(item.time, now, tracker) ?: return@mapNotNull null
            tracker.build {
                BloodPressureRecord(
                    systolic = Pressure.millimetersOfMercury(item.systolicMmHg),
                    diastolic = Pressure.millimetersOfMercury(item.diastolicMmHg),
                    time = ts,
                    zoneOffset = item.zoneOffset,
                    metadata = meta(item.id, clientRecordVersion)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 11. Blood Glucose
    fun mapBloodGlucose(
        items: List<BridgeBloodGlucose>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<BloodGlucoseRecord> {
        val tracker = RecordBuildTracker("血糖", onWarning)
        return items.mapNotNull { item ->
            if (!item.levelMmolPerL.isFinite() || item.levelMmolPerL !in 0.0..50.0) return@mapNotNull null
            val ts = sanitizeInstant(item.time, now, tracker) ?: return@mapNotNull null
            tracker.build {
                BloodGlucoseRecord(
                    level = BloodGlucose.millimolesPerLiter(item.levelMmolPerL),
                    specimenSource = mapSpecimenSource(item.measurementTypeName, item.sampleSourceName),
                    mealType = MealType.MEAL_TYPE_UNKNOWN,
                    relationToMeal = mapRelationToMeal(item.mealStatusName),
                    time = ts,
                    zoneOffset = item.zoneOffset,
                    metadata = meta(item.id, clientRecordVersion)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 12. Floors Climbed
    fun mapFloorsClimbed(
        items: List<BridgeFloorsClimbed>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<FloorsClimbedRecord> {
        val tracker = RecordBuildTracker("爬楼", onWarning)
        return items.mapNotNull { item ->
            if (!item.floors.isFinite() || item.floors !in 0.001..1_000_000.0) return@mapNotNull null
            val (sTime, eTime) = sanitizeInterval(item.startTime, item.endTime, now, tracker)
                ?: return@mapNotNull null
            tracker.build {
                FloorsClimbedRecord(
                    floors = item.floors,
                    startTime = sTime,
                    startZoneOffset = item.zoneOffset,
                    endTime = eTime,
                    endZoneOffset = item.zoneOffset,
                    metadata = meta(item.id, clientRecordVersion, Device.TYPE_WATCH)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 13. Exercise Sessions + Optional GPS Routes + VO2Max/Elevation/Speed/Power/Calories/Distance
    fun mapExercises(
        items: List<BridgeExerciseSession>,
        includeRoute: Boolean,
        includeCalories: Boolean,
        includeDistance: Boolean,
        includeVo2Max: Boolean,
        includeElevation: Boolean,
        includeSpeed: Boolean,
        includePower: Boolean,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<Record> {
        val tracker = RecordBuildTracker("运动", onWarning)
        val out = mutableListOf<Record>()
        items.forEach { item ->
            val (sTime, eTime) = sanitizeInterval(item.startTime, item.endTime, now, tracker)
                ?: return@forEach

            val exerciseRoute = if (includeRoute && item.route.isNotEmpty()) {
                val maxRouteTime = Instant.ofEpochMilli(eTime.toEpochMilli() - 1L)
                val locs = if (!maxRouteTime.isBefore(sTime)) {
                    item.route
                        .filter { loc ->
                            loc.latitude.isFinite() && loc.latitude in -90.0..90.0 &&
                                loc.longitude.isFinite() && loc.longitude in -180.0..180.0 &&
                                !loc.timestamp.isBefore(sTime) &&
                                !loc.timestamp.isAfter(eTime.plusSeconds(1L))
                        }
                        .map { loc ->
                            // HC 1.1.0 ExerciseSessionRecord enforces route.last.time < endTime strictly.
                            val safeTime = if (loc.timestamp.toEpochMilli() >= eTime.toEpochMilli()) {
                                maxRouteTime
                            } else {
                                loc.timestamp
                            }
                            ExerciseRoute.Location(
                                time = safeTime,
                                latitude = loc.latitude,
                                longitude = loc.longitude,
                                altitude = loc.altitudeMeters?.takeIf { it.isFinite() }?.let { Length.meters(it) },
                                horizontalAccuracy = loc.accuracyMeters
                                    ?.takeIf { it.isFinite() && it >= 0.0 }
                                    ?.let { Length.meters(it) }
                            )
                        }
                        .sortedBy { it.time }
                        .distinctBy { it.time.toEpochMilli() }
                } else {
                    emptyList()
                }

                val routeValid = locs.isNotEmpty() &&
                    !locs.first().time.isBefore(sTime) &&
                    locs.last().time.toEpochMilli() < eTime.toEpochMilli() &&
                    locs.zipWithNext().all { (a, b) -> a.time.isBefore(b.time) }

                if (routeValid) {
                    try {
                        ExerciseRoute(locs)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        tracker.warn("运动 ${item.id} 的 GPS 路线校验失败，已保留运动记录本身: ${t.message}")
                        null
                    }
                } else {
                    null
                }
            } else {
                null
            }

            tracker.build {
                ExerciseSessionRecord(
                    startTime = sTime,
                    startZoneOffset = item.zoneOffset,
                    endTime = eTime,
                    endZoneOffset = item.zoneOffset,
                    exerciseType = mapExerciseType(item.exerciseTypeName),
                    title = item.customTitle,
                    exerciseRoute = exerciseRoute,
                    metadata = meta(item.id, clientRecordVersion, Device.TYPE_WATCH)
                )
            }?.let { out.add(it) }

            if (includeCalories) {
                item.caloriesKcal?.takeIf { it.isFinite() && it in 0.001..1_000_000.0 }?.let { kcal ->
                    tracker.build {
                        TotalCaloriesBurnedRecord(
                            energy = Energy.kilocalories(kcal),
                            startTime = sTime,
                            startZoneOffset = item.zoneOffset,
                            endTime = eTime,
                            endZoneOffset = item.zoneOffset,
                            metadata = meta("${item.id}_cal", clientRecordVersion, Device.TYPE_WATCH)
                        )
                    }?.let { out.add(it) }
                }
            }

            if (includeDistance) {
                item.distanceMeters?.takeIf { it.isFinite() && it in 0.001..1_000_000.0 }?.let { meters ->
                    tracker.build {
                        DistanceRecord(
                            distance = Length.meters(meters),
                            startTime = sTime,
                            startZoneOffset = item.zoneOffset,
                            endTime = eTime,
                            endZoneOffset = item.zoneOffset,
                            metadata = meta("${item.id}_dist", clientRecordVersion, Device.TYPE_WATCH)
                        )
                    }?.let { out.add(it) }
                }
            }

            if (includeVo2Max) {
                item.vo2Max?.takeIf { it.isFinite() && it in 0.0..100.0 }?.let { vo2 ->
                    tracker.build {
                        Vo2MaxRecord(
                            vo2MillilitersPerMinuteKilogram = vo2,
                            measurementMethod = Vo2MaxRecord.MEASUREMENT_METHOD_OTHER,
                            time = eTime,
                            zoneOffset = item.zoneOffset,
                            metadata = meta("${item.id}_vo2max", clientRecordVersion, Device.TYPE_WATCH)
                        )
                    }?.let { out.add(it) }
                }
            }

            if (includeElevation) {
                item.altitudeGainMeters?.takeIf { it.isFinite() && it in 0.001..1_000_000.0 }?.let { gain ->
                    tracker.build {
                        ElevationGainedRecord(
                            elevation = Length.meters(gain),
                            startTime = sTime,
                            startZoneOffset = item.zoneOffset,
                            endTime = eTime,
                            endZoneOffset = item.zoneOffset,
                            metadata = meta("${item.id}_elev", clientRecordVersion, Device.TYPE_WATCH)
                        )
                    }?.let { out.add(it) }
                }
            }

            if (includeSpeed && item.speedSamples.isNotEmpty()) {
                val samples = item.speedSamples
                    .filter { it.metersPerSecond.isFinite() && it.metersPerSecond in 0.0..100.0 }
                    .map { s ->
                        SpeedRecord.Sample(
                            time = clampInstant(s.timestamp, sTime, eTime),
                            speed = Velocity.metersPerSecond(s.metersPerSecond)
                        )
                    }
                    .sortedBy { it.time }
                    .distinctBy { it.time.toEpochMilli() }
                if (samples.isNotEmpty()) {
                    tracker.build {
                        SpeedRecord(
                            startTime = sTime,
                            startZoneOffset = item.zoneOffset,
                            endTime = eTime,
                            endZoneOffset = item.zoneOffset,
                            samples = samples,
                            metadata = meta("${item.id}_speed", clientRecordVersion, Device.TYPE_WATCH)
                        )
                    }?.let { out.add(it) }
                }
            }

            if (includePower && item.powerSamples.isNotEmpty()) {
                val samples = item.powerSamples
                    .filter { it.watts.isFinite() && it.watts in 0.0..10_000.0 }
                    .map { p ->
                        PowerRecord.Sample(
                            time = clampInstant(p.timestamp, sTime, eTime),
                            power = Power.watts(p.watts)
                        )
                    }
                    .sortedBy { it.time }
                    .distinctBy { it.time.toEpochMilli() }
                if (samples.isNotEmpty()) {
                    tracker.build {
                        PowerRecord(
                            startTime = sTime,
                            startZoneOffset = item.zoneOffset,
                            endTime = eTime,
                            endZoneOffset = item.zoneOffset,
                            samples = samples,
                            metadata = meta("${item.id}_power", clientRecordVersion, Device.TYPE_WATCH)
                        )
                    }?.let { out.add(it) }
                }
            }
        }
        tracker.reportOverflow()
        return out
    }

    // 14. Water Intake
    fun mapWaterIntake(
        items: List<BridgeWaterIntake>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<HydrationRecord> {
        val tracker = RecordBuildTracker("饮水", onWarning)
        return items.mapNotNull { item ->
            if (!item.amountMl.isFinite() || item.amountMl !in 0.1..100_000.0) return@mapNotNull null
            val (sTime, eTime) = sanitizeInterval(item.startTime, item.endTime, now, tracker)
                ?: return@mapNotNull null
            tracker.build {
                HydrationRecord(
                    volume = Volume.milliliters(item.amountMl),
                    startTime = sTime,
                    startZoneOffset = item.zoneOffset,
                    endTime = eTime,
                    endZoneOffset = item.zoneOffset,
                    metadata = meta(item.id, clientRecordVersion)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // 15. Nutrition
    fun mapNutrition(
        items: List<BridgeNutrition>,
        now: Instant = Instant.now(),
        clientRecordVersion: Long = now.toEpochMilli().coerceAtLeast(2L),
        onWarning: ((String) -> Unit)? = null
    ): List<NutritionRecord> {
        val tracker = RecordBuildTracker("饮食营养", onWarning)
        return items.mapNotNull { item ->
            val (sTime, eTime) = sanitizeInterval(item.startTime, item.endTime, now, tracker)
                ?: return@mapNotNull null
            tracker.build {
                NutritionRecord(
                    startTime = sTime,
                    startZoneOffset = item.zoneOffset,
                    endTime = eTime,
                    endZoneOffset = item.zoneOffset,
                    name = item.title,
                    mealType = mapMealType(item.mealTypeName),
                    energy = item.caloriesKcal?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Energy.kilocalories(it) },
                    protein = item.proteinGrams?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.grams(it) },
                    totalCarbohydrate = item.carbohydrateGrams?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.grams(it) },
                    totalFat = item.totalFatGrams?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.grams(it) },
                    saturatedFat = item.saturatedFatGrams?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.grams(it) },
                    transFat = item.transFatGrams?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.grams(it) },
                    polyunsaturatedFat = item.polyunsaturatedFatGrams?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.grams(it) },
                    monounsaturatedFat = item.monounsaturatedFatGrams?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.grams(it) },
                    dietaryFiber = item.dietaryFiberGrams?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.grams(it) },
                    sugar = item.sugarGrams?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.grams(it) },
                    cholesterol = item.cholesterolMg?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.milligrams(it) },
                    sodium = item.sodiumMg?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.milligrams(it) },
                    potassium = item.potassiumMg?.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { Mass.milligrams(it) },
                    metadata = meta(item.id, clientRecordVersion)
                )
            }
        }.also { tracker.reportOverflow() }
    }

    // =========================================================================
    // Enum / Helper Mappings
    // =========================================================================

    private fun clampInstant(value: Instant, min: Instant, max: Instant): Instant {
        return when {
            value.isBefore(min) -> min
            value.isAfter(max) -> max
            else -> value
        }
    }

    private fun mapSleepStageType(name: String): Int = when (name.uppercase()) {
        "AWAKE" -> SleepSessionRecord.STAGE_TYPE_AWAKE
        "LIGHT" -> SleepSessionRecord.STAGE_TYPE_LIGHT
        "DEEP" -> SleepSessionRecord.STAGE_TYPE_DEEP
        "REM" -> SleepSessionRecord.STAGE_TYPE_REM
        else -> SleepSessionRecord.STAGE_TYPE_UNKNOWN
    }

    private fun mapSpecimenSource(measurementTypeName: String?, sampleSourceName: String?): Int {
        if (sampleSourceName?.uppercase() == "CAPILLARY") {
            return BloodGlucoseRecord.SPECIMEN_SOURCE_CAPILLARY_BLOOD
        }
        return when (measurementTypeName?.uppercase()) {
            "WHOLE_BLOOD" -> BloodGlucoseRecord.SPECIMEN_SOURCE_WHOLE_BLOOD
            "PLASMA" -> BloodGlucoseRecord.SPECIMEN_SOURCE_PLASMA
            "SERUM" -> BloodGlucoseRecord.SPECIMEN_SOURCE_SERUM
            else -> BloodGlucoseRecord.SPECIMEN_SOURCE_UNKNOWN
        }
    }

    private fun mapRelationToMeal(name: String?): Int = when (name?.uppercase()) {
        "FASTING" -> BloodGlucoseRecord.RELATION_TO_MEAL_FASTING
        "BEFORE_MEAL", "BEFORE_BREAKFAST", "BEFORE_LUNCH", "BEFORE_DINNER" ->
            BloodGlucoseRecord.RELATION_TO_MEAL_BEFORE_MEAL
        "AFTER_MEAL", "AFTER_BREAKFAST", "AFTER_LUNCH", "AFTER_DINNER", "AFTER_SNACK" ->
            BloodGlucoseRecord.RELATION_TO_MEAL_AFTER_MEAL
        "GENERAL" -> BloodGlucoseRecord.RELATION_TO_MEAL_GENERAL
        else -> BloodGlucoseRecord.RELATION_TO_MEAL_UNKNOWN
    }

    private fun mapMealType(name: String?): Int = when (name?.uppercase()) {
        "BREAKFAST" -> MealType.MEAL_TYPE_BREAKFAST
        "LUNCH" -> MealType.MEAL_TYPE_LUNCH
        "DINNER" -> MealType.MEAL_TYPE_DINNER
        "MORNING_SNACK", "AFTERNOON_SNACK", "EVENING_SNACK", "SNACK" -> MealType.MEAL_TYPE_SNACK
        else -> MealType.MEAL_TYPE_UNKNOWN
    }

    private fun mapExerciseType(name: String): Int = when (name.uppercase()) {
        "WALKING" -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING
        "RUNNING", "TRACK_RUNNING" -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        "TREADMILL" -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL
        "CYCLING", "BIKING", "MOUNTAIN_BIKING" -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
        "STATIONARY_BIKING", "INDOOR_CYCLING", "EXERCISE_BIKE" ->
            ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY
        "HIKING", "BACKPACKING", "ORIENTEERING" -> ExerciseSessionRecord.EXERCISE_TYPE_HIKING
        "SWIMMING", "POOL_SWIMMING", "AQUA_AEROBICS" -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL
        "OPEN_WATER_SWIMMING", "SNORKELING" -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER
        "YOGA" -> ExerciseSessionRecord.EXERCISE_TYPE_YOGA
        "PILATES" -> ExerciseSessionRecord.EXERCISE_TYPE_PILATES
        "STRETCHING", "WARM_UP", "COOL_DOWN" -> ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING
        "WEIGHT_MACHINE", "WEIGHT_MACHINES", "WEIGHT_TRAINING", "BENCH_PRESS", "SQUATS",
        "DEADLIFTS", "CIRCUIT_TRAINING", "LEG_PRESSES", "LEG_EXTENSIONS", "LEG_CURLS",
        "BACK_EXTENSIONS", "LAT_PULLDOWNS", "SHOULDER_PRESSES", "FRONT_RAISES", "LATERAL_RAISES",
        "ARM_CURLS", "ARM_EXTENSIONS" -> ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING
        "ELLIPTICAL" -> ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL
        "ROWING_MACHINE" -> ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE
        "ROWING" -> ExerciseSessionRecord.EXERCISE_TYPE_ROWING
        "STAIR_CLIMBING" -> ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING
        "STAIR_CLIMBING_MACHINE", "STEP_MACHINE" ->
            ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE
        "BADMINTON" -> ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON
        "BASEBALL" -> ExerciseSessionRecord.EXERCISE_TYPE_BASEBALL
        "BASKETBALL" -> ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL
        "BOXING" -> ExerciseSessionRecord.EXERCISE_TYPE_BOXING
        "CRICKET" -> ExerciseSessionRecord.EXERCISE_TYPE_CRICKET
        "DANCING", "AEROBICS", "BALLET", "BALLROOM_DANCING", "ZUMBA", "ICE_DANCING" ->
            ExerciseSessionRecord.EXERCISE_TYPE_DANCING
        "FENCING" -> ExerciseSessionRecord.EXERCISE_TYPE_FENCING
        "AMERICAN_FOOTBALL" -> ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AMERICAN
        "SOCCER", "FOOTBALL" -> ExerciseSessionRecord.EXERCISE_TYPE_SOCCER
        "GOLF" -> ExerciseSessionRecord.EXERCISE_TYPE_GOLF
        "GYMNASTICS" -> ExerciseSessionRecord.EXERCISE_TYPE_GYMNASTICS
        "HANDBALL" -> ExerciseSessionRecord.EXERCISE_TYPE_HANDBALL
        "HIGH_INTENSITY_INTERVAL_TRAINING", "HIIT", "JUMP_ROPE" ->
            ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING
        "ICE_SKATING" -> ExerciseSessionRecord.EXERCISE_TYPE_ICE_SKATING
        "ICE_HOCKEY", "HOCKEY" -> ExerciseSessionRecord.EXERCISE_TYPE_ICE_HOCKEY
        "MARTIAL_ARTS" -> ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS
        "PADDLING", "KAYAKING", "CANOEING", "RAFTING" -> ExerciseSessionRecord.EXERCISE_TYPE_PADDLING
        "RACQUETBALL" -> ExerciseSessionRecord.EXERCISE_TYPE_RACQUETBALL
        "ROCK_CLIMBING" -> ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING
        "ROLLER_HOCKEY" -> ExerciseSessionRecord.EXERCISE_TYPE_ROLLER_HOCKEY
        "RUGBY" -> ExerciseSessionRecord.EXERCISE_TYPE_RUGBY
        "SAILING", "YACHTING" -> ExerciseSessionRecord.EXERCISE_TYPE_SAILING
        "SCUBA_DIVING" -> ExerciseSessionRecord.EXERCISE_TYPE_SCUBA_DIVING
        "SKATING", "INLINE_SKATING", "ROLLER_SKATING" -> ExerciseSessionRecord.EXERCISE_TYPE_SKATING
        "SKIING", "CROSS_COUNTRY_SKIING", "ALPINE_SKIING" -> ExerciseSessionRecord.EXERCISE_TYPE_SKIING
        "SNOWBOARDING" -> ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING
        "SNOWSHOEING" -> ExerciseSessionRecord.EXERCISE_TYPE_SNOWSHOEING
        "SOFTBALL" -> ExerciseSessionRecord.EXERCISE_TYPE_SOFTBALL
        "SQUASH" -> ExerciseSessionRecord.EXERCISE_TYPE_SQUASH
        "SURFING", "WINDSURFING", "KITESURFING", "WATER_SKIING" ->
            ExerciseSessionRecord.EXERCISE_TYPE_SURFING
        "TABLE_TENNIS" -> ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS
        "TENNIS" -> ExerciseSessionRecord.EXERCISE_TYPE_TENNIS
        "VOLLEYBALL", "BEACH_VOLLEYBALL" -> ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL
        "WATER_POLO" -> ExerciseSessionRecord.EXERCISE_TYPE_WATER_POLO
        "WHEELCHAIR" -> ExerciseSessionRecord.EXERCISE_TYPE_WHEELCHAIR
        "CALISTHENICS", "PUSH_UPS", "PULL_UPS", "SIT_UPS", "CRUNCH", "CRUNCHES", "PLANK",
        "BURPEES", "JUMPING_JACKS", "MOUNTAIN_CLIMBERS", "LUNGES", "LEG_RAISES", "HIGH_KNEES",
        "SKATERS", "HULA_HOOPING" -> ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS
        "FRISBEE", "FLYING_DISC" -> ExerciseSessionRecord.EXERCISE_TYPE_FRISBEE_DISC
        else -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
    }
}
