package com.shbridge.app.healthconnect

import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.*
import com.shbridge.app.model.*
import java.time.Instant
import java.time.ZoneOffset

/**
 * Pure mappers from internal Bridge domain models to Android Health Connect 1.1.0 Records.
 * Every record uses deterministic [Metadata.clientRecordId] + [clientRecordVersion]
 * so repeated manual syncs update/deduplicate cleanly without creating duplicates.
 */
object HealthConnectMapper {

    private const val CLIENT_RECORD_VERSION = 1L

    private fun meta(clientId: String, deviceType: Int = Device.TYPE_UNKNOWN): Metadata {
        return Metadata.unknownRecordingMethod(
            clientRecordId = "sh_bridge_$clientId",
            clientRecordVersion = CLIENT_RECORD_VERSION,
            device = Device(type = deviceType)
        )
    }

    // 1. Steps
    fun mapSteps(items: List<BridgeStepBucket>): List<StepsRecord> = items.mapNotNull { item ->
        if (item.count <= 0L || !item.endTime.isAfter(item.startTime)) return@mapNotNull null
        StepsRecord(
            count = item.count,
            startTime = item.startTime,
            startZoneOffset = item.zoneOffset,
            endTime = item.endTime,
            endZoneOffset = item.zoneOffset,
            metadata = meta(item.id)
        )
    }

    // 2. Activity Summary (Active Calories + Total Calories + Distance)
    fun mapActivitySummary(items: List<BridgeActivitySummary>): List<Record> {
        val out = mutableListOf<Record>()
        items.forEach { item ->
            if (!item.endTime.isAfter(item.startTime)) return@forEach
            item.activeCaloriesKcal?.takeIf { it > 0.0 }?.let { kcal ->
                out.add(
                    ActiveCaloriesBurnedRecord(
                        energy = Energy.kilocalories(kcal),
                        startTime = item.startTime,
                        startZoneOffset = item.zoneOffset,
                        endTime = item.endTime,
                        endZoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_active_cal")
                    )
                )
            }
            item.totalCaloriesKcal?.takeIf { it > 0.0 }?.let { kcal ->
                out.add(
                    TotalCaloriesBurnedRecord(
                        energy = Energy.kilocalories(kcal),
                        startTime = item.startTime,
                        startZoneOffset = item.zoneOffset,
                        endTime = item.endTime,
                        endZoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_total_cal")
                    )
                )
            }
            item.distanceMeters?.takeIf { it > 0.0 }?.let { meters ->
                out.add(
                    DistanceRecord(
                        distance = Length.meters(meters),
                        startTime = item.startTime,
                        startZoneOffset = item.zoneOffset,
                        endTime = item.endTime,
                        endZoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_dist")
                    )
                )
            }
        }
        return out
    }

    // 3. Heart Rate
    fun mapHeartRate(items: List<BridgeHeartRateRecord>): List<HeartRateRecord> =
        items.mapNotNull { item ->
            if (!item.endTime.isAfter(item.startTime) || item.samples.isEmpty()) {
                return@mapNotNull null
            }
            val hcSamples = item.samples.mapNotNull { s ->
                if (s.bpm !in 1L..300L) return@mapNotNull null
                val clamped = clampInstant(s.time, item.startTime, item.endTime)
                HeartRateRecord.Sample(time = clamped, beatsPerMinute = s.bpm)
            }
            if (hcSamples.isEmpty()) return@mapNotNull null

            HeartRateRecord(
                startTime = item.startTime,
                startZoneOffset = item.zoneOffset,
                endTime = item.endTime,
                endZoneOffset = item.zoneOffset,
                samples = hcSamples,
                metadata = meta(item.id, Device.TYPE_WATCH)
            )
        }

    // 4. Resting Heart Rate (Estimated from Sleep Heart Rate)
    fun mapRestingHeartRate(items: List<BridgeRestingHeartRate>): List<RestingHeartRateRecord> =
        items.mapNotNull { item ->
            if (item.bpm !in 20L..200L) return@mapNotNull null
            RestingHeartRateRecord(
                beatsPerMinute = item.bpm,
                time = item.time,
                zoneOffset = item.zoneOffset,
                metadata = meta(item.id, Device.TYPE_WATCH)
            )
        }

    // 5. Sleep Sessions & Stages
    fun mapSleep(items: List<BridgeSleepSession>): List<SleepSessionRecord> =
        items.mapNotNull { item ->
            if (!item.endTime.isAfter(item.startTime)) return@mapNotNull null

            // Health Connect strictly requires all stages to be within [startTime, endTime] and non-overlapping.
            val cleanedStages = item.stages
                .mapNotNull { st ->
                    val s = maxOf(st.startTime, item.startTime)
                    val e = minOf(st.endTime, item.endTime)
                    if (!e.isAfter(s)) return@mapNotNull null
                    SleepSessionRecord.Stage(
                        startTime = s,
                        endTime = e,
                        stage = mapSleepStageType(st.stageName)
                    )
                }
                .sortedBy { it.startTime }

            val nonOverlapping = mutableListOf<SleepSessionRecord.Stage>()
            var cursor = item.startTime
            for (st in cleanedStages) {
                val adjStart = maxOf(st.startTime, cursor)
                if (st.endTime.isAfter(adjStart)) {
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

            SleepSessionRecord(
                startTime = item.startTime,
                startZoneOffset = item.zoneOffset,
                endTime = item.endTime,
                endZoneOffset = item.zoneOffset,
                stages = nonOverlapping,
                metadata = meta(item.id, Device.TYPE_WATCH)
            )
        }

    // 6. Blood Oxygen (SpO2)
    fun mapBloodOxygen(items: List<BridgeBloodOxygen>): List<OxygenSaturationRecord> =
        items.mapNotNull { item ->
            if (item.percentage !in 0.0..100.0) return@mapNotNull null
            OxygenSaturationRecord(
                percentage = Percentage(item.percentage),
                time = item.time,
                zoneOffset = item.zoneOffset,
                metadata = meta(item.id, Device.TYPE_WATCH)
            )
        }

    // 7. Skin Temperature (Baseline + Deltas)
    fun mapSkinTemperature(items: List<BridgeSkinTempWindow>): List<SkinTemperatureRecord> =
        items.mapNotNull { item ->
            if (!item.endTime.isAfter(item.startTime) || item.samples.isEmpty()) {
                return@mapNotNull null
            }
            // Compute window mean as baseline and store each point as delta from baseline,
            // preserving exact absolute values (baseline + delta == original Samsung skin temp).
            val baselineC = item.samples.map { it.tempCelsius }.average()
            val deltas = item.samples.map { sample ->
                val clampedTime = clampInstant(sample.time, item.startTime, item.endTime)
                SkinTemperatureRecord.Delta(
                    time = clampedTime,
                    delta = TemperatureDelta.celsius(sample.tempCelsius - baselineC)
                )
            }

            SkinTemperatureRecord(
                startTime = item.startTime,
                startZoneOffset = item.zoneOffset,
                endTime = item.endTime,
                endZoneOffset = item.zoneOffset,
                baseline = Temperature.celsius(baselineC),
                deltas = deltas,
                measurementLocation = SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST,
                metadata = meta(item.id, Device.TYPE_WATCH)
            )
        }

    // 8. Body Temperature
    fun mapBodyTemperature(items: List<BridgeBodyTemperature>): List<BodyTemperatureRecord> =
        items.mapNotNull { item ->
            if (item.tempCelsius !in 0.0..100.0) return@mapNotNull null
            BodyTemperatureRecord(
                temperature = Temperature.celsius(item.tempCelsius),
                time = item.time,
                zoneOffset = item.zoneOffset,
                metadata = meta(item.id)
            )
        }

    // 9. Body Composition (Expands to 6 Health Connect Record Types)
    fun mapBodyComposition(items: List<BridgeBodyComposition>): List<Record> {
        val out = mutableListOf<Record>()
        items.forEach { item ->
            item.weightKg?.let { kg ->
                out.add(
                    WeightRecord(
                        weight = Mass.kilograms(kg),
                        time = item.time,
                        zoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_weight")
                    )
                )
            }
            item.heightCm?.let { cm ->
                val meters = cm / 100.0
                if (meters in 0.1..3.0) {
                    out.add(
                        HeightRecord(
                            height = Length.meters(meters),
                            time = item.time,
                            zoneOffset = item.zoneOffset,
                            metadata = meta("${item.id}_height")
                        )
                    )
                }
            }
            item.bodyFatPercent?.let { pct ->
                out.add(
                    BodyFatRecord(
                        percentage = Percentage(pct),
                        time = item.time,
                        zoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_bodyfat")
                    )
                )
            }
            // Prefer fat-free mass; fall back to skeletal muscle mass if fat-free mass is absent
            val leanMassKg = item.fatFreeMassKg ?: item.skeletalMuscleMassKg
            leanMassKg?.let { kg ->
                out.add(
                    LeanBodyMassRecord(
                        mass = Mass.kilograms(kg),
                        time = item.time,
                        zoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_leanmass")
                    )
                )
            }
            item.totalBodyWaterLiters?.let { liters ->
                // 1 liter of body water ≈ 1 kilogram
                out.add(
                    BodyWaterMassRecord(
                        mass = Mass.kilograms(liters),
                        time = item.time,
                        zoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_watermass")
                    )
                )
            }
            item.basalMetabolicRateKcalPerDay?.let { kcalPerDay ->
                out.add(
                    BasalMetabolicRateRecord(
                        basalMetabolicRate = Power.kilocaloriesPerDay(kcalPerDay),
                        time = item.time,
                        zoneOffset = item.zoneOffset,
                        metadata = meta("${item.id}_bmr")
                    )
                )
            }
        }
        return out
    }

    // 10. Blood Pressure
    fun mapBloodPressure(items: List<BridgeBloodPressure>): List<BloodPressureRecord> =
        items.map { item ->
            BloodPressureRecord(
                systolic = Pressure.millimetersOfMercury(item.systolicMmHg),
                diastolic = Pressure.millimetersOfMercury(item.diastolicMmHg),
                time = item.time,
                zoneOffset = item.zoneOffset,
                metadata = meta(item.id)
            )
        }

    // 11. Blood Glucose
    fun mapBloodGlucose(items: List<BridgeBloodGlucose>): List<BloodGlucoseRecord> =
        items.map { item ->
            BloodGlucoseRecord(
                level = BloodGlucose.millimolesPerLiter(item.levelMmolPerL),
                specimenSource = mapSpecimenSource(item.measurementTypeName, item.sampleSourceName),
                mealType = MealType.MEAL_TYPE_UNKNOWN,
                relationToMeal = mapRelationToMeal(item.mealStatusName),
                time = item.time,
                zoneOffset = item.zoneOffset,
                metadata = meta(item.id)
            )
        }

    // 12. Floors Climbed
    fun mapFloorsClimbed(items: List<BridgeFloorsClimbed>): List<FloorsClimbedRecord> =
        items.mapNotNull { item ->
            if (!item.endTime.isAfter(item.startTime) || item.floors <= 0.0) return@mapNotNull null
            FloorsClimbedRecord(
                floors = item.floors,
                startTime = item.startTime,
                startZoneOffset = item.zoneOffset,
                endTime = item.endTime,
                endZoneOffset = item.zoneOffset,
                metadata = meta(item.id, Device.TYPE_WATCH)
            )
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
        includePower: Boolean
    ): List<Record> {
        val out = mutableListOf<Record>()
        items.forEach { item ->
            if (!item.endTime.isAfter(item.startTime)) return@forEach

            val exerciseRoute = if (includeRoute && item.route.isNotEmpty()) {
                val locs = item.route.map { loc ->
                    ExerciseRoute.Location(
                        time = clampInstant(loc.timestamp, item.startTime, item.endTime),
                        latitude = loc.latitude,
                        longitude = loc.longitude,
                        altitude = loc.altitudeMeters?.let { Length.meters(it) },
                        horizontalAccuracy = loc.accuracyMeters?.let { Length.meters(it) }
                    )
                }
                ExerciseRoute(locs)
            } else {
                null
            }

            out.add(
                ExerciseSessionRecord(
                    startTime = item.startTime,
                    startZoneOffset = item.zoneOffset,
                    endTime = item.endTime,
                    endZoneOffset = item.zoneOffset,
                    exerciseType = mapExerciseType(item.exerciseTypeName),
                    title = item.customTitle,
                    exerciseRoute = exerciseRoute,
                    metadata = meta(item.id, Device.TYPE_WATCH)
                )
            )

            if (includeCalories) {
                item.caloriesKcal?.takeIf { it > 0.0 }?.let { kcal ->
                    out.add(
                        TotalCaloriesBurnedRecord(
                            energy = Energy.kilocalories(kcal),
                            startTime = item.startTime,
                            startZoneOffset = item.zoneOffset,
                            endTime = item.endTime,
                            endZoneOffset = item.zoneOffset,
                            metadata = meta("${item.id}_cal", Device.TYPE_WATCH)
                        )
                    )
                }
            }

            if (includeDistance) {
                item.distanceMeters?.takeIf { it > 0.0 }?.let { meters ->
                    out.add(
                        DistanceRecord(
                            distance = Length.meters(meters),
                            startTime = item.startTime,
                            startZoneOffset = item.zoneOffset,
                            endTime = item.endTime,
                            endZoneOffset = item.zoneOffset,
                            metadata = meta("${item.id}_dist", Device.TYPE_WATCH)
                        )
                    )
                }
            }

            if (includeVo2Max) {
                item.vo2Max?.let { vo2 ->
                    out.add(
                        Vo2MaxRecord(
                            vo2MillilitersPerMinuteKilogram = vo2,
                            measurementMethod = Vo2MaxRecord.MEASUREMENT_METHOD_OTHER,
                            time = item.endTime,
                            zoneOffset = item.zoneOffset,
                            metadata = meta("${item.id}_vo2max", Device.TYPE_WATCH)
                        )
                    )
                }
            }

            if (includeElevation) {
                item.altitudeGainMeters?.takeIf { it > 0.0 }?.let { gain ->
                    out.add(
                        ElevationGainedRecord(
                            elevation = Length.meters(gain),
                            startTime = item.startTime,
                            startZoneOffset = item.zoneOffset,
                            endTime = item.endTime,
                            endZoneOffset = item.zoneOffset,
                            metadata = meta("${item.id}_elev", Device.TYPE_WATCH)
                        )
                    )
                }
            }

            if (includeSpeed && item.speedSamples.isNotEmpty()) {
                val samples = item.speedSamples.map { s ->
                    SpeedRecord.Sample(
                        time = clampInstant(s.timestamp, item.startTime, item.endTime),
                        speed = Velocity.metersPerSecond(s.metersPerSecond)
                    )
                }
                out.add(
                    SpeedRecord(
                        startTime = item.startTime,
                        startZoneOffset = item.zoneOffset,
                        endTime = item.endTime,
                        endZoneOffset = item.zoneOffset,
                        samples = samples,
                        metadata = meta("${item.id}_speed", Device.TYPE_WATCH)
                    )
                )
            }

            if (includePower && item.powerSamples.isNotEmpty()) {
                val samples = item.powerSamples.map { p ->
                    PowerRecord.Sample(
                        time = clampInstant(p.timestamp, item.startTime, item.endTime),
                        power = Power.watts(p.watts)
                    )
                }
                out.add(
                    PowerRecord(
                        startTime = item.startTime,
                        startZoneOffset = item.zoneOffset,
                        endTime = item.endTime,
                        endZoneOffset = item.zoneOffset,
                        samples = samples,
                        metadata = meta("${item.id}_power", Device.TYPE_WATCH)
                    )
                )
            }
        }
        return out
    }

    // 14. Water Intake
    fun mapWaterIntake(items: List<BridgeWaterIntake>): List<HydrationRecord> =
        items.mapNotNull { item ->
            if (!item.endTime.isAfter(item.startTime) || item.amountMl <= 0.0) return@mapNotNull null
            HydrationRecord(
                volume = Volume.milliliters(item.amountMl),
                startTime = item.startTime,
                startZoneOffset = item.zoneOffset,
                endTime = item.endTime,
                endZoneOffset = item.zoneOffset,
                metadata = meta(item.id)
            )
        }

    // 15. Nutrition
    fun mapNutrition(items: List<BridgeNutrition>): List<NutritionRecord> =
        items.mapNotNull { item ->
            if (!item.endTime.isAfter(item.startTime)) return@mapNotNull null
            NutritionRecord(
                startTime = item.startTime,
                startZoneOffset = item.zoneOffset,
                endTime = item.endTime,
                endZoneOffset = item.zoneOffset,
                name = item.title,
                mealType = mapMealType(item.mealTypeName),
                energy = item.caloriesKcal?.let { Energy.kilocalories(it) },
                protein = item.proteinGrams?.let { Mass.grams(it) },
                totalCarbohydrate = item.carbohydrateGrams?.let { Mass.grams(it) },
                totalFat = item.totalFatGrams?.let { Mass.grams(it) },
                saturatedFat = item.saturatedFatGrams?.let { Mass.grams(it) },
                transFat = item.transFatGrams?.let { Mass.grams(it) },
                polyunsaturatedFat = item.polyunsaturatedFatGrams?.let { Mass.grams(it) },
                monounsaturatedFat = item.monounsaturatedFatGrams?.let { Mass.grams(it) },
                dietaryFiber = item.dietaryFiberGrams?.let { Mass.grams(it) },
                sugar = item.sugarGrams?.let { Mass.grams(it) },
                cholesterol = item.cholesterolMg?.let { Mass.milligrams(it) },
                sodium = item.sodiumMg?.let { Mass.milligrams(it) },
                potassium = item.potassiumMg?.let { Mass.milligrams(it) },
                metadata = meta(item.id)
            )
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
