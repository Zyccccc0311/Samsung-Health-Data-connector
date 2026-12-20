package com.shbridge.app.sync

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import com.samsung.android.sdk.health.data.error.HealthDataException
import com.shbridge.app.healthconnect.HealthConnectMapper
import com.shbridge.app.healthconnect.HealthConnectWriter
import com.shbridge.app.model.*
import com.shbridge.app.samsung.SamsungHealthReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.roundToLong

/**
 * Coordinates end-to-end manual sync from Samsung Health Data SDK to Android Health Connect.
 * Isolates errors per metric category so a single missing permission or unsupported type
 * never blocks the remaining metrics.
 */
class BridgeSyncManager(
    private val samsungReader: SamsungHealthReader,
    private val hcWriter: HealthConnectWriter
) {

    suspend fun syncSelected(
        selectedCategories: Set<MetricCategory>,
        rangeDays: Long,
        onMetricUpdate: (MetricSyncResult) -> Unit,
        onLog: (LogLevel, String) -> Unit
    ) = withContext(Dispatchers.IO) {
        // Atomic wall-clock & UTC snapshot prevents midnight rollover mismatches.
        val nowZoned = ZonedDateTime.now()
        val nowLocal = nowZoned.toLocalDateTime()
        val todayLocal = nowZoned.toLocalDate()
        val nowInstant = nowZoned.toInstant()
        val syncVersion = nowInstant.toEpochMilli().coerceAtLeast(2L)
        val start = if (rangeDays <= 1L) {
            todayLocal.atStartOfDay()
        } else {
            todayLocal.minusDays(rangeDays - 1L).atStartOfDay()
        }
        val startInstant = start.atZone(nowZoned.zone).toInstant()

        onLog(LogLevel.INFO, "开始同步：时间范围 $start → $nowLocal，已选 ${selectedCategories.size} 类指标")

        val grantedHc = try {
            hcWriter.getGrantedPermissions()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onLog(LogLevel.ERROR, "无法获取 Health Connect 权限状态: ${t.message ?: t::class.java.simpleName}")
            emptySet()
        }

        // Shared intermediate caches to avoid reading Sleep or Heart Rate twice
        var cachedSleepSessions: List<BridgeSleepSession>? = null
        var cachedHeartRates: List<BridgeHeartRateRecord>? = null
        var cachedHeartRateStart: LocalDateTime? = null

        // Track whether ACTIVITY_SUMMARY already synced daily calories/distance to prevent double-counting in EXERCISE
        var activitySummarySyncedCal = false
        var activitySummarySyncedDist = false

        suspend fun loadSleepOnce(): List<BridgeSleepSession> {
            cachedSleepSessions?.let { return it }
            // Look back 14 hours before start so overnight sleep starting yesterday evening is included on "今天".
            return samsungReader.readSleep(start.minusHours(14L), nowLocal)
                .filter { !it.endTime.isBefore(startInstant) }
                .also { cachedSleepSessions = it }
        }

        suspend fun loadHeartRateOnce(forSleeps: List<BridgeSleepSession>? = null): List<BridgeHeartRateRecord> {
            val earliestSleepLocal = forSleeps?.minOfOrNull {
                LocalDateTime.ofInstant(it.startTime, nowZoned.zone)
            }
            val neededStart = if (earliestSleepLocal != null && earliestSleepLocal.isBefore(start)) {
                earliestSleepLocal
            } else {
                start
            }
            val existing = cachedHeartRates
            val existingStart = cachedHeartRateStart
            if (existing != null && existingStart != null && !neededStart.isBefore(existingStart)) {
                return existing
            }
            return samsungReader.readHeartRate(neededStart, nowLocal).also {
                cachedHeartRates = it
                cachedHeartRateStart = neededStart
            }
        }

        suspend fun tryLoadSleepUids(label: String): Set<String> {
            return try {
                loadSleepOnce().map { it.parentUid }.toSet()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onLog(LogLevel.WARN, "[$label] 未能读取睡眠关联会话，将仅同步独立记录: ${formatError(t)}")
                emptySet()
            }
        }

        // Process in deterministic display order, ensuring ACTIVITY_SUMMARY, SLEEP & HEART_RATE run before dependents
        val ordered = MetricCategory.entries.filter { it in selectedCategories }

        for (category in ordered) {
            onMetricUpdate(
                MetricSyncResult(
                    category = category,
                    status = MetricSyncStatus.SYNCING,
                    message = "同步中..."
                )
            )

            try {
                val result = syncSingleCategory(
                    category = category,
                    start = start,
                    end = nowLocal,
                    rangeDays = rangeDays,
                    startInstant = startInstant,
                    nowInstant = nowInstant,
                    syncVersion = syncVersion,
                    zone = nowZoned.zone,
                    grantedHc = grantedHc,
                    activitySummarySyncedCal = activitySummarySyncedCal,
                    activitySummarySyncedDist = activitySummarySyncedDist,
                    onActivitySummaryCoverage = { coversCal, coversDist ->
                        activitySummarySyncedCal = coversCal
                        activitySummarySyncedDist = coversDist
                    },
                    loadSleepOnce = ::loadSleepOnce,
                    loadHeartRateOnce = ::loadHeartRateOnce,
                    tryLoadSleepUids = ::tryLoadSleepUids,
                    onLog = onLog
                )
                onMetricUpdate(result)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = formatError(t)
                onLog(LogLevel.ERROR, "[${category.title}] 失败: $msg")
                onMetricUpdate(
                    MetricSyncResult(
                        category = category,
                        status = MetricSyncStatus.ERROR,
                        message = msg
                    )
                )
            }
        }

        onLog(LogLevel.SUCCESS, "本次手动同步全部完成。")
    }

    private suspend fun syncSingleCategory(
        category: MetricCategory,
        start: LocalDateTime,
        end: LocalDateTime,
        rangeDays: Long,
        startInstant: Instant,
        nowInstant: Instant,
        syncVersion: Long,
        zone: ZoneId,
        grantedHc: Set<String>,
        activitySummarySyncedCal: Boolean,
        activitySummarySyncedDist: Boolean,
        onActivitySummaryCoverage: (Boolean, Boolean) -> Unit,
        loadSleepOnce: suspend () -> List<BridgeSleepSession>,
        loadHeartRateOnce: suspend (List<BridgeSleepSession>?) -> List<BridgeHeartRateRecord>,
        tryLoadSleepUids: suspend (String) -> Set<String>,
        onLog: (LogLevel, String) -> Unit
    ): MetricSyncResult {
        fun hasHcPerm(recordClass: kotlin.reflect.KClass<out Record>): Boolean {
            return HealthPermission.getWritePermission(recordClass) in grantedHc
        }

        val warnLog: (String) -> Unit = { onLog(LogLevel.WARN, it) }

        when (category) {
            MetricCategory.STEPS -> {
                if (!hasHcPerm(StepsRecord::class)) {
                    return skipped(category, "缺少 Health Connect 步数写入权限")
                }
                val raw = samsungReader.readSteps(
                    start = start,
                    end = end,
                    rangeDays = rangeDays,
                    maxInstant = nowInstant
                )
                val mapped = HealthConnectMapper.mapSteps(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                hcWriter.deleteOwnRecordsInRange(
                    recordClass = StepsRecord::class,
                    startInstant = startInstant,
                    endInstant = nowInstant,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                val totalSteps = raw.sumOf { it.count }
                val histMin = SamsungHealthReader.stepGroupMinutesForRange(rangeDays)
                val bucketDesc = if (histMin == 1) {
                    "${raw.size} 个 1 分钟桶"
                } else {
                    "近 7 天 1 分钟桶 + 历史 $histMin 分钟桶，共 ${raw.size} 条"
                }
                onLog(LogLevel.SUCCESS, "[步数] 读取 $totalSteps 步（$bucketDesc），写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.ACTIVITY_SUMMARY -> {
                val canActiveCal = hasHcPerm(ActiveCaloriesBurnedRecord::class)
                val canTotalCal = hasHcPerm(TotalCaloriesBurnedRecord::class)
                val canDist = hasHcPerm(DistanceRecord::class)
                if (!canActiveCal && !canTotalCal && !canDist) {
                    return skipped(category, "缺少活动卡路里/总卡路里/距离写入权限")
                }
                val raw = samsungReader.readDailyActivitySummary(start, end, maxInstant = nowInstant)
                val mapped = HealthConnectMapper.mapActivitySummary(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                ).filter { rec ->
                    (rec is ActiveCaloriesBurnedRecord && canActiveCal) ||
                        (rec is TotalCaloriesBurnedRecord && canTotalCal) ||
                        (rec is DistanceRecord && canDist)
                }
                if (canActiveCal) {
                    hcWriter.deleteOwnRecordsInRange(
                        recordClass = ActiveCaloriesBurnedRecord::class,
                        startInstant = startInstant,
                        endInstant = nowInstant,
                        onWarning = warnLog
                    )
                }
                if (canTotalCal) {
                    hcWriter.deleteOwnRecordsInRange(
                        recordClass = TotalCaloriesBurnedRecord::class,
                        startInstant = startInstant,
                        endInstant = nowInstant,
                        onWarning = warnLog
                    )
                }
                if (canDist) {
                    hcWriter.deleteOwnRecordsInRange(
                        recordClass = DistanceRecord::class,
                        startInstant = startInstant,
                        endInstant = nowInstant,
                        onWarning = warnLog
                    )
                }
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                val hasCal = raw.any { (it.activeCaloriesKcal ?: 0.0) > 0.0 || (it.totalCaloriesKcal ?: 0.0) > 0.0 }
                val hasDist = raw.any { (it.distanceMeters ?: 0.0) > 0.0 }
                onActivitySummaryCoverage(
                    (canActiveCal || canTotalCal) && hasCal && written > 0,
                    canDist && hasDist && written > 0
                )
                onLog(LogLevel.SUCCESS, "[活动汇总] 读取 ${raw.size} 天，写入 $written 条记录")
                return success(category, raw.size, written)
            }

            MetricCategory.HEART_RATE -> {
                if (!hasHcPerm(HeartRateRecord::class)) {
                    return skipped(category, "缺少 Health Connect 心率写入权限")
                }
                val raw = loadHeartRateOnce(null).filter { !it.endTime.isBefore(startInstant) }
                val mapped = HealthConnectMapper.mapHeartRate(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val totalSamples = raw.sumOf { it.samples.size }
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[心率] 读取 ${raw.size} 段（$totalSamples 采样点），写入 $written 条")
                return success(category, totalSamples, written)
            }

            MetricCategory.ESTIMATED_RHR -> {
                if (!hasHcPerm(RestingHeartRateRecord::class)) {
                    return skipped(category, "缺少 Health Connect 静息心率写入权限")
                }
                val sleeps = try {
                    loadSleepOnce()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    onLog(LogLevel.WARN, "[静息心率推算] 未能读取睡眠会话，将按夜间 00:00–06:00 心率估算: ${formatError(t)}")
                    emptyList()
                }
                val hrs = loadHeartRateOnce(sleeps)
                val estimated = estimateDailyRestingHeartRate(sleeps, hrs, zone = zone, nowInstant = nowInstant)
                val mapped = HealthConnectMapper.mapRestingHeartRate(
                    items = estimated,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[静息心率推算] 推算 ${estimated.size} 天，写入 $written 条")
                return success(category, estimated.size, written)
            }

            MetricCategory.SLEEP -> {
                if (!hasHcPerm(SleepSessionRecord::class)) {
                    return skipped(category, "缺少 Health Connect 睡眠写入权限")
                }
                val raw = loadSleepOnce()
                val mapped = HealthConnectMapper.mapSleep(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[睡眠] 读取 ${raw.size} 次睡眠，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.BLOOD_OXYGEN -> {
                if (!hasHcPerm(OxygenSaturationRecord::class)) {
                    return skipped(category, "缺少 Health Connect 血氧写入权限")
                }
                val sleepUids = tryLoadSleepUids("血氧")
                val raw = samsungReader.readBloodOxygen(start, end, sleepUids, onWarning = warnLog)
                val mapped = HealthConnectMapper.mapBloodOxygen(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[血氧] 读取 ${raw.size} 条（含睡眠关联分钟聚合），写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.SKIN_TEMPERATURE -> {
                if (!hcWriter.isSkinTemperatureSupported()) {
                    return skipped(category, "当前设备 Health Connect 版本暂不支持皮肤温度")
                }
                if (!hasHcPerm(SkinTemperatureRecord::class)) {
                    return skipped(category, "缺少 Health Connect 皮肤温度写入权限")
                }
                val sleepUids = tryLoadSleepUids("皮肤温度")
                val raw = samsungReader.readSkinTemperature(start, end, sleepUids, onWarning = warnLog)
                val mapped = HealthConnectMapper.mapSkinTemperature(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[皮肤温度] 读取 ${raw.size} 段（含睡眠关联），写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.BODY_TEMPERATURE -> {
                if (!hasHcPerm(BodyTemperatureRecord::class)) {
                    return skipped(category, "缺少 Health Connect 体温写入权限")
                }
                val raw = samsungReader.readBodyTemperature(start, end)
                val mapped = HealthConnectMapper.mapBodyTemperature(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[体温] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.BODY_COMPOSITION -> {
                val canWeight = hasHcPerm(WeightRecord::class)
                val canHeight = hasHcPerm(HeightRecord::class)
                val canBodyFat = hasHcPerm(BodyFatRecord::class)
                val canLean = hasHcPerm(LeanBodyMassRecord::class)
                val canWater = hasHcPerm(BodyWaterMassRecord::class)
                val canBmr = hasHcPerm(BasalMetabolicRateRecord::class)
                if (!canWeight && !canHeight && !canBodyFat && !canLean && !canWater && !canBmr) {
                    return skipped(category, "缺少 Health Connect 身体成分写入权限")
                }
                val raw = samsungReader.readBodyComposition(start, end)
                val mapped = HealthConnectMapper.mapBodyComposition(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                ).filter { rec ->
                    when (rec) {
                        is WeightRecord -> canWeight
                        is HeightRecord -> canHeight
                        is BodyFatRecord -> canBodyFat
                        is LeanBodyMassRecord -> canLean
                        is BodyWaterMassRecord -> canWater
                        is BasalMetabolicRateRecord -> canBmr
                        else -> false
                    }
                }
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[身体成分] 读取 ${raw.size} 次测量，拆分写入 $written 条指标")
                return success(category, raw.size, written)
            }

            MetricCategory.BLOOD_PRESSURE -> {
                if (!hasHcPerm(BloodPressureRecord::class)) {
                    return skipped(category, "缺少 Health Connect 血压写入权限")
                }
                val raw = samsungReader.readBloodPressure(start, end)
                val mapped = HealthConnectMapper.mapBloodPressure(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[血压] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.BLOOD_GLUCOSE -> {
                if (!hasHcPerm(BloodGlucoseRecord::class)) {
                    return skipped(category, "缺少 Health Connect 血糖写入权限")
                }
                val raw = samsungReader.readBloodGlucose(start, end)
                val mapped = HealthConnectMapper.mapBloodGlucose(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[血糖] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.FLOORS_CLIMBED -> {
                if (!hasHcPerm(FloorsClimbedRecord::class)) {
                    return skipped(category, "缺少 Health Connect 爬楼写入权限")
                }
                val raw = samsungReader.readFloorsClimbed(start, end)
                val mapped = HealthConnectMapper.mapFloorsClimbed(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[爬楼] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.EXERCISE -> {
                if (!hasHcPerm(ExerciseSessionRecord::class)) {
                    return skipped(category, "缺少 Health Connect 运动写入权限")
                }
                val raw = samsungReader.readExercises(start, end)
                val canRoute = HealthPermission.PERMISSION_WRITE_EXERCISE_ROUTE in grantedHc
                val canCal = hasHcPerm(TotalCaloriesBurnedRecord::class)
                val canDist = hasHcPerm(DistanceRecord::class)
                val includeCal = canCal && !activitySummarySyncedCal
                val includeDist = canDist && !activitySummarySyncedDist
                val canVo2 = hasHcPerm(Vo2MaxRecord::class)
                val canElev = hasHcPerm(ElevationGainedRecord::class)
                val canSpeed = hasHcPerm(SpeedRecord::class)
                val canPower = hasHcPerm(PowerRecord::class)
                val mapped = HealthConnectMapper.mapExercises(
                    items = raw,
                    includeRoute = canRoute,
                    includeCalories = includeCal,
                    includeDistance = includeDist,
                    includeVo2Max = canVo2,
                    includeElevation = canElev,
                    includeSpeed = canSpeed,
                    includePower = canPower,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val routeCount = raw.count { it.route.isNotEmpty() }
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                val dedupNote = if ((canCal && activitySummarySyncedCal) || (canDist && activitySummarySyncedDist)) {
                    "（热量/距离已由日常活动汇总覆盖，自动跳过防重复）"
                } else {
                    ""
                }
                onLog(
                    LogLevel.SUCCESS,
                    "[运动] 读取 ${raw.size} 次（含 GPS 路线 $routeCount 次），写入 $written 条记录$dedupNote"
                )
                return success(category, raw.size, written)
            }

            MetricCategory.WATER_INTAKE -> {
                if (!hasHcPerm(HydrationRecord::class)) {
                    return skipped(category, "缺少 Health Connect 饮水写入权限")
                }
                val raw = samsungReader.readWaterIntake(start, end)
                val mapped = HealthConnectMapper.mapWaterIntake(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[饮水] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.NUTRITION -> {
                if (!hasHcPerm(NutritionRecord::class)) {
                    return skipped(category, "缺少 Health Connect 饮食营养写入权限")
                }
                val raw = samsungReader.readNutrition(start, end)
                val mapped = HealthConnectMapper.mapNutrition(
                    items = raw,
                    now = nowInstant,
                    clientRecordVersion = syncVersion,
                    onWarning = warnLog
                )
                val written = hcWriter.insertRecordsChunked(mapped, warnLog)
                onLog(LogLevel.SUCCESS, "[饮食营养] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }
        }
    }

    private fun formatError(t: Throwable): String {
        if (t is HealthDataException) {
            return "SamsungSDK(code=${t.errorCode}): ${t.errorMessage ?: t.message}"
        }
        return "${t::class.java.simpleName}: ${t.message ?: "unknown"}"
    }

    private fun success(cat: MetricCategory, read: Int, written: Int) = MetricSyncResult(
        category = cat,
        status = MetricSyncStatus.SUCCESS,
        readCount = read,
        writtenCount = written,
        message = "读 $read → 写 $written"
    )

    private fun skipped(cat: MetricCategory, reason: String) = MetricSyncResult(
        category = cat,
        status = MetricSyncStatus.SKIPPED,
        message = reason
    )

    companion object {
        /**
         * Samsung Health Data SDK does not expose Resting Heart Rate directly.
         * Estimates daily RHR as the 10th percentile of heart rate samples recorded during each
         * day's main sleep session (>= 3h when available), falling back per day to overnight
         * 00:00–06:00 samples when a given day has insufficient sleep HR readings.
         */
        internal fun estimateDailyRestingHeartRate(
            sleeps: List<BridgeSleepSession>,
            heartRates: List<BridgeHeartRateRecord>,
            zone: ZoneId = ZoneId.systemDefault(),
            nowInstant: Instant = Instant.now()
        ): List<BridgeRestingHeartRate> {
            val allSamples = heartRates.flatMap { it.samples }
            if (allSamples.isEmpty()) return emptyList()

            val sleepsByDay = sleeps.groupBy { it.endTime.atZone(zone).toLocalDate() }
            val overnightByDay = allSamples
                .filter { it.time.atZone(zone).hour in 0..5 }
                .groupBy { it.time.atZone(zone).toLocalDate() }

            val allDates = (sleepsByDay.keys + overnightByDay.keys).sorted()
            val results = mutableListOf<BridgeRestingHeartRate>()

            for (date in allDates) {
                val daySleeps = sleepsByDay[date].orEmpty()
                val mainSleeps = daySleeps.filter {
                    Duration.between(it.startTime, it.endTime).toMinutes() >= 180L
                }
                val chosenSleeps = if (mainSleeps.isNotEmpty()) mainSleeps else daySleeps

                val sleepBpms = if (chosenSleeps.isNotEmpty()) {
                    allSamples.filter { sample ->
                        chosenSleeps.any { s ->
                            !sample.time.isBefore(s.startTime) && !sample.time.isAfter(s.endTime)
                        }
                    }.map { it.bpm }.filter { it in 30L..120L }.sorted()
                } else {
                    emptyList()
                }

                if (sleepBpms.size >= 3) {
                    val p10Idx = ((sleepBpms.size - 1) * 0.10).roundToLong().toInt()
                        .coerceIn(0, sleepBpms.lastIndex)
                    val wakeInstant = minOf(chosenSleeps.maxOf { it.endTime }, nowInstant)
                    results.add(
                        BridgeRestingHeartRate(
                            id = "est_rhr_$date",
                            time = wakeInstant,
                            zoneOffset = zone.rules.getOffset(wakeInstant),
                            bpm = sleepBpms[p10Idx]
                        )
                    )
                    continue
                }

                val dayOvernightSamples = overnightByDay[date].orEmpty()
                val overnightBpms = dayOvernightSamples.map { it.bpm }.filter { it in 30L..120L }.sorted()
                if (overnightBpms.size >= 3) {
                    val p10Idx = ((overnightBpms.size - 1) * 0.10).roundToLong().toInt()
                        .coerceIn(0, overnightBpms.lastIndex)
                    val ts = minOf(dayOvernightSamples.maxOf { it.time }, nowInstant)
                    results.add(
                        BridgeRestingHeartRate(
                            id = "est_rhr_$date",
                            time = ts,
                            zoneOffset = zone.rules.getOffset(ts),
                            bpm = overnightBpms[p10Idx]
                        )
                    )
                }
            }

            return results.sortedBy { it.time }
        }
    }
}
