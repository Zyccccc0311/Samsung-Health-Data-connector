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
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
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
        val now = LocalDateTime.now()
        val start = if (rangeDays <= 1L) {
            LocalDate.now().atStartOfDay()
        } else {
            LocalDate.now().minusDays(rangeDays - 1L).atStartOfDay()
        }

        onLog(LogLevel.INFO, "开始同步：时间范围 $start → $now，已选 ${selectedCategories.size} 类指标")

        val grantedHc = runCatching { hcWriter.getGrantedPermissions() }.getOrElse {
            onLog(LogLevel.ERROR, "无法获取 Health Connect 权限状态: ${it.message}")
            emptySet()
        }

        // Shared intermediate caches to avoid reading Sleep or Heart Rate twice
        var cachedSleepSessions: List<BridgeSleepSession>? = null
        var cachedHeartRates: List<BridgeHeartRateRecord>? = null

        suspend fun loadSleepOnce(): List<BridgeSleepSession> {
            cachedSleepSessions?.let { return it }
            return samsungReader.readSleep(start, now).also { cachedSleepSessions = it }
        }

        suspend fun loadHeartRateOnce(): List<BridgeHeartRateRecord> {
            cachedHeartRates?.let { return it }
            return samsungReader.readHeartRate(start, now).also { cachedHeartRates = it }
        }

        // Process in deterministic display order, ensuring SLEEP & HEART_RATE populate caches naturally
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
                    end = now,
                    grantedHc = grantedHc,
                    loadSleepOnce = ::loadSleepOnce,
                    loadHeartRateOnce = ::loadHeartRateOnce,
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
        grantedHc: Set<String>,
        loadSleepOnce: suspend () -> List<BridgeSleepSession>,
        loadHeartRateOnce: suspend () -> List<BridgeHeartRateRecord>,
        onLog: (LogLevel, String) -> Unit
    ): MetricSyncResult {
        fun hasHcPerm(recordClass: kotlin.reflect.KClass<out Record>): Boolean {
            return HealthPermission.getWritePermission(recordClass) in grantedHc
        }

        when (category) {
            MetricCategory.STEPS -> {
                if (!hasHcPerm(StepsRecord::class)) {
                    return skipped(category, "缺少 Health Connect 步数写入权限")
                }
                val raw = samsungReader.readHourlySteps(start, end)
                val mapped = HealthConnectMapper.mapSteps(raw)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[步数] 读取 ${raw.size} 小时桶，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.ACTIVITY_SUMMARY -> {
                val canActiveCal = hasHcPerm(ActiveCaloriesBurnedRecord::class)
                val canTotalCal = hasHcPerm(TotalCaloriesBurnedRecord::class)
                val canDist = hasHcPerm(DistanceRecord::class)
                if (!canActiveCal && !canTotalCal && !canDist) {
                    return skipped(category, "缺少活动卡路里/总卡路里/距离写入权限")
                }
                val raw = samsungReader.readDailyActivitySummary(start, end)
                val mapped = HealthConnectMapper.mapActivitySummary(raw).filter { rec ->
                    (rec is ActiveCaloriesBurnedRecord && canActiveCal) ||
                        (rec is TotalCaloriesBurnedRecord && canTotalCal) ||
                        (rec is DistanceRecord && canDist)
                }
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[活动汇总] 读取 ${raw.size} 天，写入 $written 条记录")
                return success(category, raw.size, written)
            }

            MetricCategory.HEART_RATE -> {
                if (!hasHcPerm(HeartRateRecord::class)) {
                    return skipped(category, "缺少 Health Connect 心率写入权限")
                }
                val raw = loadHeartRateOnce()
                val mapped = HealthConnectMapper.mapHeartRate(raw)
                val totalSamples = raw.sumOf { it.samples.size }
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[心率] 读取 ${raw.size} 段（$totalSamples 采样点），写入 $written 条")
                return success(category, totalSamples, written)
            }

            MetricCategory.ESTIMATED_RHR -> {
                if (!hasHcPerm(RestingHeartRateRecord::class)) {
                    return skipped(category, "缺少 Health Connect 静息心率写入权限")
                }
                val sleeps = runCatching { loadSleepOnce() }.getOrDefault(emptyList())
                val hrs = loadHeartRateOnce()
                val estimated = estimateDailyRestingHeartRate(sleeps, hrs)
                val mapped = HealthConnectMapper.mapRestingHeartRate(estimated)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[静息心率推算] 推算 ${estimated.size} 天，写入 $written 条")
                return success(category, estimated.size, written)
            }

            MetricCategory.SLEEP -> {
                if (!hasHcPerm(SleepSessionRecord::class)) {
                    return skipped(category, "缺少 Health Connect 睡眠写入权限")
                }
                val raw = loadSleepOnce()
                val mapped = HealthConnectMapper.mapSleep(raw)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[睡眠] 读取 ${raw.size} 次睡眠，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.BLOOD_OXYGEN -> {
                if (!hasHcPerm(OxygenSaturationRecord::class)) {
                    return skipped(category, "缺少 Health Connect 血氧写入权限")
                }
                val sleepUids = runCatching { loadSleepOnce().map { it.parentUid }.toSet() }
                    .getOrDefault(emptySet())
                val raw = samsungReader.readBloodOxygen(start, end, sleepUids)
                val mapped = HealthConnectMapper.mapBloodOxygen(raw)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[血氧] 读取 ${raw.size} 条（含睡眠关联），写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.SKIN_TEMPERATURE -> {
                if (!hcWriter.isSkinTemperatureSupported()) {
                    return skipped(category, "当前设备 Health Connect 版本暂不支持皮肤温度")
                }
                if (!hasHcPerm(SkinTemperatureRecord::class)) {
                    return skipped(category, "缺少 Health Connect 皮肤温度写入权限")
                }
                val sleepUids = runCatching { loadSleepOnce().map { it.parentUid }.toSet() }
                    .getOrDefault(emptySet())
                val raw = samsungReader.readSkinTemperature(start, end, sleepUids)
                val mapped = HealthConnectMapper.mapSkinTemperature(raw)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[皮肤温度] 读取 ${raw.size} 段（含睡眠关联），写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.BODY_TEMPERATURE -> {
                if (!hasHcPerm(BodyTemperatureRecord::class)) {
                    return skipped(category, "缺少 Health Connect 体温写入权限")
                }
                val raw = samsungReader.readBodyTemperature(start, end)
                val mapped = HealthConnectMapper.mapBodyTemperature(raw)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[体温] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.BODY_COMPOSITION -> {
                val raw = samsungReader.readBodyComposition(start, end)
                val mapped = HealthConnectMapper.mapBodyComposition(raw).filter { rec ->
                    when (rec) {
                        is WeightRecord -> hasHcPerm(WeightRecord::class)
                        is HeightRecord -> hasHcPerm(HeightRecord::class)
                        is BodyFatRecord -> hasHcPerm(BodyFatRecord::class)
                        is LeanBodyMassRecord -> hasHcPerm(LeanBodyMassRecord::class)
                        is BodyWaterMassRecord -> hasHcPerm(BodyWaterMassRecord::class)
                        is BasalMetabolicRateRecord -> hasHcPerm(BasalMetabolicRateRecord::class)
                        else -> false
                    }
                }
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[身体成分] 读取 ${raw.size} 次测量，拆分写入 $written 条指标")
                return success(category, raw.size, written)
            }

            MetricCategory.BLOOD_PRESSURE -> {
                if (!hasHcPerm(BloodPressureRecord::class)) {
                    return skipped(category, "缺少 Health Connect 血压写入权限")
                }
                val raw = samsungReader.readBloodPressure(start, end)
                val mapped = HealthConnectMapper.mapBloodPressure(raw)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[血压] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.BLOOD_GLUCOSE -> {
                if (!hasHcPerm(BloodGlucoseRecord::class)) {
                    return skipped(category, "缺少 Health Connect 血糖写入权限")
                }
                val raw = samsungReader.readBloodGlucose(start, end)
                val mapped = HealthConnectMapper.mapBloodGlucose(raw)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[血糖] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.FLOORS_CLIMBED -> {
                if (!hasHcPerm(FloorsClimbedRecord::class)) {
                    return skipped(category, "缺少 Health Connect 爬楼写入权限")
                }
                val raw = samsungReader.readFloorsClimbed(start, end)
                val mapped = HealthConnectMapper.mapFloorsClimbed(raw)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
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
                val canVo2 = hasHcPerm(Vo2MaxRecord::class)
                val canElev = hasHcPerm(ElevationGainedRecord::class)
                val canSpeed = hasHcPerm(SpeedRecord::class)
                val canPower = hasHcPerm(PowerRecord::class)
                val mapped = HealthConnectMapper.mapExercises(
                    items = raw,
                    includeRoute = canRoute,
                    includeCalories = canCal,
                    includeDistance = canDist,
                    includeVo2Max = canVo2,
                    includeElevation = canElev,
                    includeSpeed = canSpeed,
                    includePower = canPower
                )
                val routeCount = raw.count { it.route.isNotEmpty() }
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(
                    LogLevel.SUCCESS,
                    "[运动] 读取 ${raw.size} 次（含 GPS 路线 $routeCount 次），写入 $written 条记录"
                )
                return success(category, raw.size, written)
            }

            MetricCategory.WATER_INTAKE -> {
                if (!hasHcPerm(HydrationRecord::class)) {
                    return skipped(category, "缺少 Health Connect 饮水写入权限")
                }
                val raw = samsungReader.readWaterIntake(start, end)
                val mapped = HealthConnectMapper.mapWaterIntake(raw)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[饮水] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }

            MetricCategory.NUTRITION -> {
                if (!hasHcPerm(NutritionRecord::class)) {
                    return skipped(category, "缺少 Health Connect 饮食营养写入权限")
                }
                val raw = samsungReader.readNutrition(start, end)
                val mapped = HealthConnectMapper.mapNutrition(raw)
                val written = hcWriter.insertRecordsChunked(mapped) { onLog(LogLevel.WARN, it) }
                onLog(LogLevel.SUCCESS, "[饮食营养] 读取 ${raw.size} 条，写入 $written 条")
                return success(category, raw.size, written)
            }
        }
    }

    /**
     * Samsung Health Data SDK does not expose Resting Heart Rate directly.
     * As a practical fallback for Muse, estimates daily RHR as the 10th percentile
     * of heart rate samples recorded during each day's sleep sessions (or overnight 00:00–06:00
     * if no sleep sessions were found).
     */
    private fun estimateDailyRestingHeartRate(
        sleeps: List<BridgeSleepSession>,
        heartRates: List<BridgeHeartRateRecord>
    ): List<BridgeRestingHeartRate> {
        val allSamples = heartRates.flatMap { it.samples }
        if (allSamples.isEmpty()) return emptyList()

        val zone = ZoneId.systemDefault()
        val results = mutableListOf<BridgeRestingHeartRate>()

        if (sleeps.isNotEmpty()) {
            // Group sleep sessions by wake-up local date
            val sleepsByDay = sleeps.groupBy { it.endTime.atZone(zone).toLocalDate() }
            for ((date, daySleeps) in sleepsByDay) {
                val sleepSamples = allSamples.filter { sample ->
                    daySleeps.any { s ->
                        !sample.time.isBefore(s.startTime) && !sample.time.isAfter(s.endTime)
                    }
                }.map { it.bpm }.filter { it in 30L..120L }.sorted()

                if (sleepSamples.size >= 3) {
                    val p10Idx = ((sleepSamples.size - 1) * 0.10).roundToLong().toInt()
                        .coerceIn(0, sleepSamples.lastIndex)
                    val rhrBpm = sleepSamples[p10Idx]
                    val wakeInstant = daySleeps.maxOf { it.endTime }
                    results.add(
                        BridgeRestingHeartRate(
                            id = "est_rhr_$date",
                            time = wakeInstant,
                            zoneOffset = zone.rules.getOffset(wakeInstant),
                            bpm = rhrBpm
                        )
                    )
                }
            }
        } else {
            // Fallback: overnight 00:00..06:00 local samples per day
            val overnightByDay = allSamples
                .filter { it.time.atZone(zone).hour in 0..5 }
                .groupBy { it.time.atZone(zone).toLocalDate() }

            for ((date, daySamples) in overnightByDay) {
                val bpms = daySamples.map { it.bpm }.filter { it in 30L..120L }.sorted()
                if (bpms.size >= 3) {
                    val p10Idx = ((bpms.size - 1) * 0.10).roundToLong().toInt()
                        .coerceIn(0, bpms.lastIndex)
                    val ts = daySamples.maxOf { it.time }
                    results.add(
                        BridgeRestingHeartRate(
                            id = "est_rhr_$date",
                            time = ts,
                            zoneOffset = zone.rules.getOffset(ts),
                            bpm = bpms[p10Idx]
                        )
                    )
                }
            }
        }

        return results.sortedBy { it.time }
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
}
