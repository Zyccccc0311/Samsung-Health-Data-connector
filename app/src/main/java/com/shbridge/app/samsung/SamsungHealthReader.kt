package com.shbridge.app.samsung

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.samsung.android.sdk.health.data.HealthDataService
import com.samsung.android.sdk.health.data.HealthDataStore
import com.samsung.android.sdk.health.data.data.AggregatedData
import com.samsung.android.sdk.health.data.data.AssociatedDataPoints
import com.samsung.android.sdk.health.data.data.HealthDataPoint
import com.samsung.android.sdk.health.data.permission.AccessType
import com.samsung.android.sdk.health.data.permission.Permission
import com.samsung.android.sdk.health.data.request.AggregateRequest
import com.samsung.android.sdk.health.data.request.DataType
import com.samsung.android.sdk.health.data.request.DataTypes
import com.samsung.android.sdk.health.data.request.IdFilter
import com.samsung.android.sdk.health.data.request.LocalTimeFilter
import com.samsung.android.sdk.health.data.request.LocalTimeGroup
import com.samsung.android.sdk.health.data.request.LocalTimeGroupUnit
import com.samsung.android.sdk.health.data.request.Ordering
import com.samsung.android.sdk.health.data.request.ReadDataRequest
import com.shbridge.app.model.*
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.roundToInt

/**
 * Strongly-typed reader for Samsung Health Data SDK 1.1.0 (Read-only).
 * Verified directly against samsung-health-data-api-1.1.0.aar bytecode.
 * Includes full pageToken pagination so multi-month syncs never truncate.
 */
class SamsungHealthReader(private val context: Context) {

    companion object {
        const val SAMSUNG_HEALTH_PACKAGE = "com.sec.android.app.shealth"

        internal fun stepGroupMinutesForRange(rangeDays: Long): Int = when {
            rangeDays <= 14L -> 1
            rangeDays <= 31L -> 5
            else -> 15
        }

        internal fun buildStepBucketId(startTime: Instant, groupMinutes: Int): String {
            val stepSeconds = groupMinutes.coerceAtLeast(1) * 60L
            val alignedEpochMillis = (startTime.epochSecond / stepSeconds) * stepSeconds * 1000L
            return "steps_${groupMinutes}m_$alignedEpochMillis"
        }

        internal fun computeStepQuerySplit(
            start: LocalDateTime,
            end: LocalDateTime,
            rangeDays: Long
        ): LocalDateTime? {
            if (rangeDays <= 14L) return null
            val recentStart = end.toLocalDate().minusDays(6L).atStartOfDay()
            return recentStart.takeIf { start.isBefore(recentStart) && recentStart.isBefore(end) }
        }
    }

    private val store: HealthDataStore by lazy {
        HealthDataService.getStore(context)
    }

    fun isSamsungHealthInstalled(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    SAMSUNG_HEALTH_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(SAMSUNG_HEALTH_PACKAGE, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun getSamsungHealthGrantedHcWritePermissions(permissions: Set<String>): Set<String> {
        if (!isSamsungHealthInstalled()) return emptySet()
        return permissions.filterTo(mutableSetOf()) { perm ->
            context.packageManager.checkPermission(perm, SAMSUNG_HEALTH_PACKAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    fun permissionsFor(categories: Set<MetricCategory>): Set<Permission> {
        val perms = mutableSetOf<Permission>()
        categories.forEach { cat ->
            when (cat) {
                MetricCategory.STEPS ->
                    perms.add(Permission.of(DataTypes.STEPS, AccessType.READ))
                MetricCategory.ACTIVITY_SUMMARY ->
                    perms.add(Permission.of(DataTypes.ACTIVITY_SUMMARY, AccessType.READ))
                MetricCategory.HEART_RATE ->
                    perms.add(Permission.of(DataTypes.HEART_RATE, AccessType.READ))
                MetricCategory.ESTIMATED_RHR -> {
                    perms.add(Permission.of(DataTypes.HEART_RATE, AccessType.READ))
                    perms.add(Permission.of(DataTypes.SLEEP, AccessType.READ))
                }
                MetricCategory.SLEEP ->
                    perms.add(Permission.of(DataTypes.SLEEP, AccessType.READ))
                MetricCategory.BLOOD_OXYGEN -> {
                    perms.add(Permission.of(DataTypes.BLOOD_OXYGEN, AccessType.READ))
                    perms.add(Permission.of(DataTypes.SLEEP, AccessType.READ))
                }
                MetricCategory.SKIN_TEMPERATURE -> {
                    perms.add(Permission.of(DataTypes.SKIN_TEMPERATURE, AccessType.READ))
                    perms.add(Permission.of(DataTypes.SLEEP, AccessType.READ))
                }
                MetricCategory.BODY_TEMPERATURE ->
                    perms.add(Permission.of(DataTypes.BODY_TEMPERATURE, AccessType.READ))
                MetricCategory.BODY_COMPOSITION ->
                    perms.add(Permission.of(DataTypes.BODY_COMPOSITION, AccessType.READ))
                MetricCategory.BLOOD_PRESSURE ->
                    perms.add(Permission.of(DataTypes.BLOOD_PRESSURE, AccessType.READ))
                MetricCategory.BLOOD_GLUCOSE ->
                    perms.add(Permission.of(DataTypes.BLOOD_GLUCOSE, AccessType.READ))
                MetricCategory.FLOORS_CLIMBED ->
                    perms.add(Permission.of(DataTypes.FLOORS_CLIMBED, AccessType.READ))
                MetricCategory.EXERCISE -> {
                    perms.add(Permission.of(DataTypes.EXERCISE, AccessType.READ))
                    perms.add(Permission.of(DataTypes.EXERCISE_LOCATION, AccessType.READ))
                }
                MetricCategory.WATER_INTAKE ->
                    perms.add(Permission.of(DataTypes.WATER_INTAKE, AccessType.READ))
                MetricCategory.NUTRITION ->
                    perms.add(Permission.of(DataTypes.NUTRITION, AccessType.READ))
            }
        }
        return perms
    }

    suspend fun getGrantedPermissions(categories: Set<MetricCategory>): Set<Permission> {
        val required = permissionsFor(categories)
        if (required.isEmpty()) return emptySet()
        return store.getGrantedPermissions(required)
    }

    suspend fun requestPermissions(activity: Activity, categories: Set<MetricCategory>): Set<Permission> {
        val required = permissionsFor(categories)
        if (required.isEmpty()) return emptySet()
        return store.requestPermissions(required, activity)
    }

    // -------------------------------------------------------------------------
    // Pagination Helpers
    // -------------------------------------------------------------------------

    private suspend fun readAllPages(
        buildRequest: (pageToken: String?) -> ReadDataRequest<HealthDataPoint>
    ): List<HealthDataPoint> {
        val all = mutableListOf<HealthDataPoint>()
        var token: String? = null
        do {
            val response = store.readData(buildRequest(token))
            all.addAll(response.dataList)
            token = response.pageToken
        } while (!token.isNullOrEmpty())
        return all
    }

    private suspend fun <T : Any> aggregateAllPages(
        buildRequest: (pageToken: String?) -> AggregateRequest<T>
    ): List<AggregatedData<T>> {
        val all = mutableListOf<AggregatedData<T>>()
        var token: String? = null
        do {
            val response = store.aggregateData(buildRequest(token))
            all.addAll(response.dataList)
            token = response.pageToken
        } while (!token.isNullOrEmpty())
        return all
    }

    private suspend fun readAllAssociatedPages(
        uidBatch: List<String>,
        associateType: DataType.SleepType.Associates
    ): List<AssociatedDataPoints> {
        if (uidBatch.isEmpty()) return emptyList()
        val idFilter = IdFilter.builder().apply {
            uidBatch.forEach { addDataUid(it) }
        }.build()

        val all = mutableListOf<AssociatedDataPoints>()
        var token: String? = null
        do {
            val req = DataTypes.SLEEP.associatedReadRequestBuilder
                .setIdFilter(idFilter)
                .addAssociatedDataType(associateType)
                .apply { if (token != null) setPageToken(token) }
                .build()
            val response = store.readAssociatedData(req)
            all.addAll(response.dataList)
            token = response.pageToken
        } while (!token.isNullOrEmpty())
        return all
    }

    // -------------------------------------------------------------------------
    // 1. Steps (Tiered: recent 7 days always 1-minute; older history 5m/15m)
    // -------------------------------------------------------------------------
    suspend fun readSteps(
        start: LocalDateTime,
        end: LocalDateTime,
        rangeDays: Long = 7L,
        maxInstant: Instant = Instant.now()
    ): List<BridgeStepBucket> {
        val splitLocal = computeStepQuerySplit(start, end, rangeDays)
        if (splitLocal == null) {
            return readStepsSingleTier(
                tierStart = start,
                tierEnd = end,
                groupMinutes = stepGroupMinutesForRange(rangeDays),
                minInstant = null,
                maxInstant = maxInstant
            )
        }
        val zone = ZoneId.systemDefault()
        val splitInstant = minOf(splitLocal.atZone(zone).toInstant(), maxInstant)
        val histGroup = stepGroupMinutesForRange(rangeDays)
        val historical = readStepsSingleTier(
            tierStart = start,
            tierEnd = splitLocal,
            groupMinutes = histGroup,
            minInstant = null,
            maxInstant = splitInstant
        )
        val recent = readStepsSingleTier(
            tierStart = splitLocal,
            tierEnd = end,
            groupMinutes = 1,
            minInstant = splitInstant,
            maxInstant = maxInstant
        )
        return (historical + recent).sortedBy { it.startTime }
    }

    private suspend fun readStepsSingleTier(
        tierStart: LocalDateTime,
        tierEnd: LocalDateTime,
        groupMinutes: Int,
        minInstant: Instant?,
        maxInstant: Instant
    ): List<BridgeStepBucket> {
        val filter = LocalTimeFilter.of(tierStart, tierEnd)
        val group = LocalTimeGroup.of(LocalTimeGroupUnit.MINUTELY, groupMinutes)

        val rows = aggregateAllPages { token ->
            DataType.StepsType.TOTAL.requestBuilder
                .setLocalTimeFilterWithGroup(filter, group)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        val byBucketId = LinkedHashMap<String, BridgeStepBucket>()
        rows.forEach { agg ->
            val count = agg.value ?: return@forEach
            if (count !in 1L..1_000_000L) return@forEach
            val rawStart = agg.startTime
            val sTime = if (minInstant != null && rawStart.isBefore(minInstant)) minInstant else rawStart
            if (!sTime.isBefore(maxInstant)) return@forEach
            val rawEnd = agg.endTime.takeIf { it.isAfter(sTime) } ?: sTime.plusSeconds(groupMinutes * 60L)
            val eTime = minOf(rawEnd, maxInstant)
            if (eTime.toEpochMilli() <= sTime.toEpochMilli()) return@forEach
            val bucketId = buildStepBucketId(sTime, groupMinutes)
            byBucketId[bucketId] = BridgeStepBucket(
                id = bucketId,
                startTime = sTime,
                endTime = eTime,
                zoneOffset = offsetFor(sTime),
                count = count
            )
        }
        return byBucketId.values.sortedBy { it.startTime }
    }

    // -------------------------------------------------------------------------
    // 2. Daily Activity Summary (Active Calories, Total Calories & Distance)
    // -------------------------------------------------------------------------
    suspend fun readDailyActivitySummary(
        start: LocalDateTime,
        end: LocalDateTime,
        maxInstant: Instant = Instant.now()
    ): List<BridgeActivitySummary> {
        val filter = LocalTimeFilter.of(start, end)
        val group = LocalTimeGroup.of(LocalTimeGroupUnit.DAILY, 1)

        data class DayAccum(
            var startTime: Instant,
            var endTime: Instant,
            var activeCaloriesKcal: Double? = null,
            var totalCaloriesKcal: Double? = null,
            var distanceMeters: Double? = null
        )

        val byDate = LinkedHashMap<LocalDate, DayAccum>()

        fun recordDayMetric(
            agg: AggregatedData<*>,
            value: Double,
            apply: DayAccum.(Double) -> Unit
        ) {
            if (!value.isFinite() || value !in 0.001..1_000_000.0) return
            val sTime = agg.startTime
            if (sTime.isAfter(maxInstant)) return
            val rawEnd = agg.endTime.takeIf { it.isAfter(sTime) } ?: sTime.plusSeconds(86400)
            val eTime = minOf(rawEnd, maxInstant)
            if (eTime.toEpochMilli() <= sTime.toEpochMilli()) return

            val date = try {
                agg.getStartLocalDateTime().toLocalDate()
            } catch (_: Throwable) {
                sTime.atZone(ZoneId.systemDefault()).toLocalDate()
            }

            val existing = byDate[date]
            if (existing == null) {
                byDate[date] = DayAccum(startTime = sTime, endTime = eTime).also { it.apply(value) }
            } else {
                existing.startTime = minOf(existing.startTime, sTime)
                existing.endTime = maxOf(existing.endTime, eTime)
                existing.apply(value)
            }
        }

        // Propagate HealthDataException / CancellationException instead of silently reporting SUCCESS (0/0)
        aggregateAllPages { token ->
            DataType.ActivitySummaryType.TOTAL_ACTIVE_CALORIES_BURNED.requestBuilder
                .setLocalTimeFilterWithGroup(filter, group)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }.forEach { agg ->
            val v = agg.value?.toDouble() ?: return@forEach
            recordDayMetric(agg, v) { activeCaloriesKcal = it }
        }

        aggregateAllPages { token ->
            DataType.ActivitySummaryType.TOTAL_CALORIES_BURNED.requestBuilder
                .setLocalTimeFilterWithGroup(filter, group)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }.forEach { agg ->
            val v = agg.value?.toDouble() ?: return@forEach
            recordDayMetric(agg, v) { totalCaloriesKcal = it }
        }

        aggregateAllPages { token ->
            DataType.ActivitySummaryType.TOTAL_DISTANCE.requestBuilder
                .setLocalTimeFilterWithGroup(filter, group)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }.forEach { agg ->
            val v = agg.value?.toDouble() ?: return@forEach
            recordDayMetric(agg, v) { distanceMeters = it }
        }

        return byDate.entries
            .sortedBy { it.key }
            .mapNotNull { (date, accum) ->
                if (accum.endTime.toEpochMilli() <= accum.startTime.toEpochMilli()) return@mapNotNull null
                BridgeActivitySummary(
                    id = "act_1d_$date",
                    startTime = accum.startTime,
                    endTime = accum.endTime,
                    zoneOffset = offsetFor(accum.startTime),
                    activeCaloriesKcal = accum.activeCaloriesKcal,
                    totalCaloriesKcal = accum.totalCaloriesKcal,
                    distanceMeters = accum.distanceMeters
                )
            }
    }

    // -------------------------------------------------------------------------
    // 3. Heart Rate (Continuous Series + Single Samples)
    // -------------------------------------------------------------------------
    suspend fun readHeartRate(start: LocalDateTime, end: LocalDateTime): List<BridgeHeartRateRecord> {
        val filter = LocalTimeFilter.of(start, end)
        val points = readAllPages { token ->
            DataTypes.HEART_RATE.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        return points.mapNotNull { dp ->
            val offset = dp.zoneOffset ?: offsetFor(dp.startTime)
            val series = dp.getValue(DataType.HeartRateType.SERIES_DATA)
            val samples = mutableListOf<BridgeHeartRateSample>()

            if (!series.isNullOrEmpty()) {
                series.forEach { entry ->
                    val bpm = entry.heartRate.toLong()
                    if (bpm in 20L..300L) {
                        samples.add(BridgeHeartRateSample(time = entry.startTime, bpm = bpm))
                    }
                }
            } else {
                val bpm = dp.getValue(DataType.HeartRateType.HEART_RATE)?.toLong()
                if (bpm != null && bpm in 20L..300L) {
                    samples.add(BridgeHeartRateSample(time = dp.startTime, bpm = bpm))
                }
            }

            if (samples.isEmpty()) return@mapNotNull null

            val sortedSamples = samples.sortedBy { it.time }
            val recStart = minOf(dp.startTime, sortedSamples.first().time)
            val rawEnd = maxOf(dp.endTime ?: dp.startTime, sortedSamples.last().time)
            val recEnd = if (rawEnd.isAfter(recStart)) rawEnd else recStart.plusSeconds(1)

            BridgeHeartRateRecord(
                id = "hr_${dp.uid}",
                startTime = recStart,
                endTime = recEnd,
                zoneOffset = offset,
                samples = sortedSamples
            )
        }
    }

    // -------------------------------------------------------------------------
    // 4. Sleep Sessions & Stages
    // -------------------------------------------------------------------------
    suspend fun readSleep(start: LocalDateTime, end: LocalDateTime): List<BridgeSleepSession> {
        val filter = LocalTimeFilter.of(start, end)
        val points = readAllPages { token ->
            DataTypes.SLEEP.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        val out = mutableListOf<BridgeSleepSession>()
        points.forEach { dp ->
            val offset = dp.zoneOffset ?: offsetFor(dp.startTime)
            val sessions = dp.getValue(DataType.SleepType.SESSIONS)
            if (!sessions.isNullOrEmpty()) {
                sessions.forEachIndexed { idx, session ->
                    val sStart = session.startTime
                    val sEnd = session.endTime
                    if (!sEnd.isAfter(sStart)) return@forEachIndexed
                    val stages = session.stages.orEmpty().mapNotNull { st ->
                        if (!st.endTime.isAfter(st.startTime)) return@mapNotNull null
                        BridgeSleepStage(
                            startTime = st.startTime,
                            endTime = st.endTime,
                            stageName = st.stage.name
                        )
                    }
                    out.add(
                        BridgeSleepSession(
                            id = "sleep_${dp.uid}_$idx",
                            parentUid = dp.uid,
                            startTime = sStart,
                            endTime = sEnd,
                            zoneOffset = offset,
                            stages = stages
                        )
                    )
                }
            } else {
                val eTime = dp.endTime
                if (eTime != null && eTime.isAfter(dp.startTime)) {
                    out.add(
                        BridgeSleepSession(
                            id = "sleep_${dp.uid}",
                            parentUid = dp.uid,
                            startTime = dp.startTime,
                            endTime = eTime,
                            zoneOffset = offset,
                            stages = emptyList()
                        )
                    )
                }
            }
        }
        return out
    }

    // -------------------------------------------------------------------------
    // 5. Blood Oxygen (Standalone + Sleep-associated, batched + downsampled)
    // -------------------------------------------------------------------------
    suspend fun readBloodOxygen(
        start: LocalDateTime,
        end: LocalDateTime,
        sleepParentUids: Set<String>,
        onWarning: (String) -> Unit = {}
    ): List<BridgeBloodOxygen> {
        val byKey = LinkedHashMap<String, BridgeBloodOxygen>()
        val filter = LocalTimeFilter.of(start, end)

        // 5a. Standalone Blood Oxygen records (propagate SDK/permission errors)
        readAllPages { token ->
            DataTypes.BLOOD_OXYGEN.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }.forEach { dp ->
            extractBloodOxygenPoints(dp).forEach { item -> byKey[item.id] = item }
        }

        // 5b. Sleep-associated Blood Oxygen records (continuous overnight SpO2, batched by 50 UIDs)
        if (sleepParentUids.isNotEmpty()) {
            try {
                sleepParentUids.chunked(50).forEach { uidBatch ->
                    readAllAssociatedPages(uidBatch, DataType.SleepType.Associates.BLOOD_OXYGEN)
                        .forEach { assoc ->
                            assoc.getDataPointOf(DataTypes.BLOOD_OXYGEN)?.forEach { dp ->
                                extractBloodOxygenPoints(dp).forEach { item -> byKey[item.id] = item }
                            }
                        }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onWarning("读取睡眠关联血氧失败，仅同步独立血氧记录: ${t.message ?: t::class.java.simpleName}")
            }
        }

        return byKey.values.sortedBy { it.time }
    }

    private fun extractBloodOxygenPoints(dp: HealthDataPoint): List<BridgeBloodOxygen> {
        val offset = dp.zoneOffset ?: offsetFor(dp.startTime)
        val out = mutableListOf<BridgeBloodOxygen>()

        val series = dp.getValue(DataType.BloodOxygenType.SERIES_DATA)
        if (!series.isNullOrEmpty()) {
            val validEntries = series.mapNotNull { entry ->
                val pct = entry.oxygenSaturation.toDouble()
                if (pct.isFinite() && pct in 50.0..100.0) {
                    entry.startTime to pct
                } else {
                    null
                }
            }
            if (validEntries.size > 60) {
                // Downsample dense continuous overnight 1 Hz SpO2 series into 1-minute averages
                // to avoid hitting Android 16 Health Connect write rate limits.
                val byMinute = validEntries.groupBy { (ts, _) -> ts.epochSecond / 60L }
                byMinute.entries.sortedBy { it.key }.forEach { (minuteEpoch, entries) ->
                    val minTs = entries.minOf { it.first }
                    val avgPct = (entries.map { it.second }.average() * 10.0).roundToInt() / 10.0
                    if (avgPct.isFinite() && avgPct in 50.0..100.0) {
                        out.add(
                            BridgeBloodOxygen(
                                id = "spo2_${dp.uid}_m_$minuteEpoch",
                                time = minTs,
                                zoneOffset = offset,
                                percentage = avgPct
                            )
                        )
                    }
                }
            } else {
                validEntries
                    .sortedBy { it.first }
                    .distinctBy { it.first.toEpochMilli() }
                    .forEach { (ts, pct) ->
                        out.add(
                            BridgeBloodOxygen(
                                id = "spo2_${dp.uid}_${ts.toEpochMilli()}",
                                time = ts,
                                zoneOffset = offset,
                                percentage = pct
                            )
                        )
                    }
            }
        }

        if (out.isEmpty()) {
            val pct = dp.getValue(DataType.BloodOxygenType.OXYGEN_SATURATION)?.toDouble()
            if (pct != null && pct.isFinite() && pct in 50.0..100.0) {
                out.add(
                    BridgeBloodOxygen(
                        id = "spo2_${dp.uid}",
                        time = dp.startTime,
                        zoneOffset = offset,
                        percentage = pct
                    )
                )
            }
        }
        return out
    }

    // -------------------------------------------------------------------------
    // 6. Skin Temperature (Standalone + Sleep-associated, batched)
    // -------------------------------------------------------------------------
    suspend fun readSkinTemperature(
        start: LocalDateTime,
        end: LocalDateTime,
        sleepParentUids: Set<String>,
        onWarning: (String) -> Unit = {}
    ): List<BridgeSkinTempWindow> {
        val byId = LinkedHashMap<String, BridgeSkinTempWindow>()
        val filter = LocalTimeFilter.of(start, end)

        // 6a. Standalone Skin Temperature records (propagate SDK/permission errors)
        readAllPages { token ->
            DataTypes.SKIN_TEMPERATURE.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }.forEach { dp ->
            extractSkinTempWindow(dp)?.let { byId[it.id] = it }
        }

        // 6b. Sleep-associated Skin Temperature records (Galaxy Watch / Ring overnight skin temp)
        if (sleepParentUids.isNotEmpty()) {
            try {
                sleepParentUids.chunked(50).forEach { uidBatch ->
                    readAllAssociatedPages(uidBatch, DataType.SleepType.Associates.SKIN_TEMPERATURE)
                        .forEach { assoc ->
                            assoc.getDataPointOf(DataTypes.SKIN_TEMPERATURE)?.forEach { dp ->
                                extractSkinTempWindow(dp)?.let { byId[it.id] = it }
                            }
                        }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onWarning("读取睡眠关联皮肤温度失败，仅同步独立皮肤温度记录: ${t.message ?: t::class.java.simpleName}")
            }
        }

        return byId.values.sortedBy { it.startTime }
    }

    private fun extractSkinTempWindow(dp: HealthDataPoint): BridgeSkinTempWindow? {
        val offset = dp.zoneOffset ?: offsetFor(dp.startTime)
        val samples = mutableListOf<BridgeSkinTempSample>()

        val series = dp.getValue(DataType.SkinTemperatureType.SERIES_DATA)
        if (!series.isNullOrEmpty()) {
            series.forEach { entry ->
                val temp = entry.skinTemperature.toDouble()
                if (temp.isFinite() && temp in 15.0..45.0) {
                    samples.add(BridgeSkinTempSample(time = entry.startTime, tempCelsius = temp))
                }
            }
        }

        if (samples.isEmpty()) {
            val scalar = dp.getValue(DataType.SkinTemperatureType.SKIN_TEMPERATURE)?.toDouble()
            if (scalar != null && scalar.isFinite() && scalar in 15.0..45.0) {
                samples.add(BridgeSkinTempSample(time = dp.startTime, tempCelsius = scalar))
            }
        }

        if (samples.isEmpty()) return null

        val sorted = samples.sortedBy { it.time }.distinctBy { it.time.toEpochMilli() }
        val recStart = minOf(dp.startTime, sorted.first().time)
        // Strictly greater than last sample so HC SkinTemperatureRecord [startTime, endTime) succeeds.
        val rawEnd = maxOf(dp.endTime ?: dp.startTime, sorted.last().time.plusSeconds(1L))
        val recEnd = if (rawEnd.isAfter(recStart)) rawEnd else recStart.plusSeconds(60L)

        return BridgeSkinTempWindow(
            id = "skintemp_${dp.uid}",
            startTime = recStart,
            endTime = recEnd,
            zoneOffset = offset,
            samples = sorted
        )
    }

    // -------------------------------------------------------------------------
    // 7. Body Temperature
    // -------------------------------------------------------------------------
    suspend fun readBodyTemperature(
        start: LocalDateTime,
        end: LocalDateTime
    ): List<BridgeBodyTemperature> {
        val filter = LocalTimeFilter.of(start, end)
        val points = readAllPages { token ->
            DataTypes.BODY_TEMPERATURE.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        return points.mapNotNull { dp ->
            val temp = dp.getValue(DataType.BodyTemperatureType.BODY_TEMPERATURE)?.toDouble()
                ?: return@mapNotNull null
            if (!temp.isFinite() || temp !in 30.0..45.0) return@mapNotNull null
            BridgeBodyTemperature(
                id = "bodytemp_${dp.uid}",
                time = dp.startTime,
                zoneOffset = dp.zoneOffset ?: offsetFor(dp.startTime),
                tempCelsius = temp
            )
        }
    }

    // -------------------------------------------------------------------------
    // 8. Body Composition (Weight, Height, Fat%, Lean Mass, Body Water, BMR)
    // -------------------------------------------------------------------------
    suspend fun readBodyComposition(
        start: LocalDateTime,
        end: LocalDateTime
    ): List<BridgeBodyComposition> {
        val filter = LocalTimeFilter.of(start, end)
        val points = readAllPages { token ->
            DataTypes.BODY_COMPOSITION.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        return points.mapNotNull { dp ->
            val weight = dp.getValue(DataType.BodyCompositionType.WEIGHT)?.toDouble()
                ?.takeIf { it.isFinite() && it in 1.0..500.0 }
            val height = dp.getValue(DataType.BodyCompositionType.HEIGHT)?.toDouble()
                ?.takeIf { it.isFinite() && it in 30.0..280.0 }
            val bodyFat = dp.getValue(DataType.BodyCompositionType.BODY_FAT)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.1..99.0 }
            val fatFreeMass = dp.getValue(DataType.BodyCompositionType.FAT_FREE_MASS)?.toDouble()
                ?.takeIf { it.isFinite() && it in 1.0..300.0 }
            val skeletalMuscleMass =
                dp.getValue(DataType.BodyCompositionType.SKELETAL_MUSCLE_MASS)?.toDouble()
                    ?.takeIf { it.isFinite() && it in 1.0..250.0 }
            val totalBodyWater =
                dp.getValue(DataType.BodyCompositionType.TOTAL_BODY_WATER)?.toDouble()
                    ?.takeIf { it.isFinite() && it in 1.0..200.0 }
            val bmr = dp.getValue(DataType.BodyCompositionType.BASAL_METABOLIC_RATE)?.toDouble()
                ?.takeIf { it.isFinite() && it in 200.0..10_000.0 }

            if (weight == null && height == null && bodyFat == null &&
                fatFreeMass == null && skeletalMuscleMass == null &&
                totalBodyWater == null && bmr == null
            ) {
                return@mapNotNull null
            }

            BridgeBodyComposition(
                id = "bc_${dp.uid}",
                time = dp.startTime,
                zoneOffset = dp.zoneOffset ?: offsetFor(dp.startTime),
                weightKg = weight,
                heightCm = height,
                bodyFatPercent = bodyFat,
                fatFreeMassKg = fatFreeMass,
                skeletalMuscleMassKg = skeletalMuscleMass,
                totalBodyWaterLiters = totalBodyWater,
                basalMetabolicRateKcalPerDay = bmr
            )
        }
    }

    // -------------------------------------------------------------------------
    // 9. Blood Pressure
    // -------------------------------------------------------------------------
    suspend fun readBloodPressure(
        start: LocalDateTime,
        end: LocalDateTime
    ): List<BridgeBloodPressure> {
        val filter = LocalTimeFilter.of(start, end)
        val points = readAllPages { token ->
            DataTypes.BLOOD_PRESSURE.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        return points.mapNotNull { dp ->
            val sys = dp.getValue(DataType.BloodPressureType.SYSTOLIC)?.toDouble()
                ?: return@mapNotNull null
            val dia = dp.getValue(DataType.BloodPressureType.DIASTOLIC)?.toDouble()
                ?: return@mapNotNull null
            if (!sys.isFinite() || !dia.isFinite() || sys !in 30.0..300.0 || dia !in 20.0..200.0) {
                return@mapNotNull null
            }
            val pulse = dp.getValue(DataType.BloodPressureType.PULSE_RATE)
            BridgeBloodPressure(
                id = "bp_${dp.uid}",
                time = dp.startTime,
                zoneOffset = dp.zoneOffset ?: offsetFor(dp.startTime),
                systolicMmHg = sys,
                diastolicMmHg = dia,
                pulseRate = pulse
            )
        }
    }

    // -------------------------------------------------------------------------
    // 10. Blood Glucose (Single + CGM Series)
    // -------------------------------------------------------------------------
    suspend fun readBloodGlucose(
        start: LocalDateTime,
        end: LocalDateTime
    ): List<BridgeBloodGlucose> {
        val filter = LocalTimeFilter.of(start, end)
        val points = readAllPages { token ->
            DataTypes.BLOOD_GLUCOSE.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        val byId = LinkedHashMap<String, BridgeBloodGlucose>()
        points.forEach { dp ->
            val offset = dp.zoneOffset ?: offsetFor(dp.startTime)
            val mealStatus = dp.getValue(DataType.BloodGlucoseType.MEAL_STATUS)?.name
            val measType = dp.getValue(DataType.BloodGlucoseType.MEASUREMENT_TYPE)?.name
            val sampleSource = dp.getValue(DataType.BloodGlucoseType.SAMPLE_SOURCE_TYPE)?.name
            val series = dp.getValue(DataType.BloodGlucoseType.SERIES_DATA)

            if (!series.isNullOrEmpty()) {
                series
                    .filter { it.glucose.toDouble().isFinite() && it.glucose.toDouble() in 0.5..50.0 }
                    .distinctBy { it.timestamp.toEpochMilli() }
                    .forEach { entry ->
                        val ts = entry.timestamp
                        val id = "bg_${dp.uid}_${ts.toEpochMilli()}"
                        byId[id] = BridgeBloodGlucose(
                            id = id,
                            time = ts,
                            zoneOffset = offset,
                            levelMmolPerL = entry.glucose.toDouble(),
                            mealStatusName = mealStatus,
                            measurementTypeName = measType,
                            sampleSourceName = sampleSource
                        )
                    }
            } else {
                val level = dp.getValue(DataType.BloodGlucoseType.GLUCOSE_LEVEL)?.toDouble()
                if (level != null && level.isFinite() && level in 0.5..50.0) {
                    val id = "bg_${dp.uid}"
                    byId[id] = BridgeBloodGlucose(
                        id = id,
                        time = dp.startTime,
                        zoneOffset = offset,
                        levelMmolPerL = level,
                        mealStatusName = mealStatus,
                        measurementTypeName = measType,
                        sampleSourceName = sampleSource
                    )
                }
            }
        }
        return byId.values.sortedBy { it.time }
    }

    // -------------------------------------------------------------------------
    // 11. Floors Climbed
    // -------------------------------------------------------------------------
    suspend fun readFloorsClimbed(
        start: LocalDateTime,
        end: LocalDateTime
    ): List<BridgeFloorsClimbed> {
        val filter = LocalTimeFilter.of(start, end)
        val points = readAllPages { token ->
            DataTypes.FLOORS_CLIMBED.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        return points.mapNotNull { dp ->
            val floors = dp.getValue(DataType.FloorsClimbedType.FLOOR)?.toDouble()
                ?: return@mapNotNull null
            if (!floors.isFinite() || floors !in 0.001..1_000_000.0) return@mapNotNull null
            val eTime = dp.endTime?.takeIf { it.isAfter(dp.startTime) }
                ?: dp.startTime.plusSeconds(60L)
            BridgeFloorsClimbed(
                id = "floors_${dp.uid}",
                startTime = dp.startTime,
                endTime = eTime,
                zoneOffset = dp.zoneOffset ?: offsetFor(dp.startTime),
                floors = floors
            )
        }
    }

    // -------------------------------------------------------------------------
    // 12. Exercise Sessions, GPS Routes, VO2Max, Elevation, Speed & Power Logs
    // -------------------------------------------------------------------------
    suspend fun readExercises(
        start: LocalDateTime,
        end: LocalDateTime
    ): List<BridgeExerciseSession> {
        val filter = LocalTimeFilter.of(start, end)
        val points = readAllPages { token ->
            DataTypes.EXERCISE.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        val out = mutableListOf<BridgeExerciseSession>()
        points.forEach { dp ->
            val offset = dp.zoneOffset ?: offsetFor(dp.startTime)
            val parentType = dp.getValue(DataType.ExerciseType.EXERCISE_TYPE)?.name ?: "OTHER"
            val parentTitle = dp.getValue(DataType.ExerciseType.CUSTOM_TITLE)
            val sessions = dp.getValue(DataType.ExerciseType.SESSIONS)

            if (!sessions.isNullOrEmpty()) {
                sessions.forEachIndexed { idx, session ->
                    val sStart = session.startTime
                    val sEnd = session.endTime
                    if (!sEnd.isAfter(sStart)) return@forEachIndexed

                    val exTypeName = session.exerciseType?.name ?: parentType
                    val customTitle = session.customTitle ?: parentTitle
                    val calories = session.calories.toDouble().takeIf { it.isFinite() && it in 0.001..1_000_000.0 }
                    val distance = session.distance?.toDouble()?.takeIf { it.isFinite() && it in 0.001..1_000_000.0 }
                    val vo2Max = session.vo2Max?.toDouble()?.takeIf { it.isFinite() && it in 5.0..100.0 }
                    val altGain = session.altitudeGain?.toDouble()?.takeIf { it.isFinite() && it in 0.001..1_000_000.0 }

                    val route = session.route.orEmpty().mapNotNull { loc ->
                        val lat = loc.latitude.toDouble()
                        val lon = loc.longitude.toDouble()
                        if (!lat.isFinite() || !lon.isFinite()) return@mapNotNull null
                        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return@mapNotNull null
                        // Allow stop points up to sEnd + 1s so mapper can shift them safely inside [sStart, sEnd).
                        if (loc.timestamp.isBefore(sStart) || loc.timestamp.isAfter(sEnd.plusSeconds(1L))) {
                            return@mapNotNull null
                        }
                        BridgeExerciseLocation(
                            timestamp = loc.timestamp,
                            latitude = lat,
                            longitude = lon,
                            altitudeMeters = loc.altitude?.toDouble()?.takeIf { it.isFinite() },
                            accuracyMeters = loc.accuracy?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }
                        )
                    }.sortedBy { it.timestamp }

                    val speedSamples = mutableListOf<BridgeSpeedSample>()
                    val powerSamples = mutableListOf<BridgePowerSample>()
                    session.log.orEmpty().forEach { logEntry ->
                        val ts = logEntry.timestamp
                        if (!ts.isBefore(sStart) && !ts.isAfter(sEnd)) {
                            logEntry.speed?.toDouble()?.takeIf { it.isFinite() && it in 0.0..100.0 }?.let { mps ->
                                speedSamples.add(BridgeSpeedSample(ts, mps))
                            }
                            logEntry.power?.toDouble()?.takeIf { it.isFinite() && it in 0.0..5000.0 }?.let { watts ->
                                powerSamples.add(BridgePowerSample(ts, watts))
                            }
                        }
                    }

                    out.add(
                        BridgeExerciseSession(
                            id = "ex_${dp.uid}_$idx",
                            startTime = sStart,
                            endTime = sEnd,
                            zoneOffset = offset,
                            exerciseTypeName = exTypeName,
                            customTitle = customTitle,
                            caloriesKcal = calories,
                            distanceMeters = distance,
                            vo2Max = vo2Max,
                            altitudeGainMeters = altGain,
                            route = route,
                            speedSamples = speedSamples.sortedBy { it.timestamp },
                            powerSamples = powerSamples.sortedBy { it.timestamp }
                        )
                    )
                }
            } else {
                val eTime = dp.endTime
                if (eTime != null && eTime.isAfter(dp.startTime)) {
                    out.add(
                        BridgeExerciseSession(
                            id = "ex_${dp.uid}",
                            startTime = dp.startTime,
                            endTime = eTime,
                            zoneOffset = offset,
                            exerciseTypeName = parentType,
                            customTitle = parentTitle
                        )
                    )
                }
            }
        }
        return out
    }

    // -------------------------------------------------------------------------
    // 13. Water Intake
    // -------------------------------------------------------------------------
    suspend fun readWaterIntake(
        start: LocalDateTime,
        end: LocalDateTime
    ): List<BridgeWaterIntake> {
        val filter = LocalTimeFilter.of(start, end)
        val points = readAllPages { token ->
            DataTypes.WATER_INTAKE.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        return points.mapNotNull { dp ->
            val amountMl = dp.getValue(DataType.WaterIntakeType.AMOUNT)?.toDouble()
                ?: return@mapNotNull null
            if (!amountMl.isFinite() || amountMl !in 0.1..100_000.0) return@mapNotNull null
            val eTime = dp.endTime?.takeIf { it.isAfter(dp.startTime) }
                ?: dp.startTime.plusSeconds(1L)
            BridgeWaterIntake(
                id = "water_${dp.uid}",
                startTime = dp.startTime,
                endTime = eTime,
                zoneOffset = dp.zoneOffset ?: offsetFor(dp.startTime),
                amountMl = amountMl
            )
        }
    }

    // -------------------------------------------------------------------------
    // 14. Nutrition
    // -------------------------------------------------------------------------
    suspend fun readNutrition(
        start: LocalDateTime,
        end: LocalDateTime
    ): List<BridgeNutrition> {
        val filter = LocalTimeFilter.of(start, end)
        val points = readAllPages { token ->
            DataTypes.NUTRITION.readDataRequestBuilder
                .setLocalTimeFilter(filter)
                .setOrdering(Ordering.ASC)
                .apply { if (token != null) setPageToken(token) }
                .build()
        }

        return points.mapNotNull { dp ->
            val eTime = dp.endTime?.takeIf { it.isAfter(dp.startTime) }
                ?: dp.startTime.plusSeconds(1L)

            val calories = dp.getValue(DataType.NutritionType.CALORIES)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val protein = dp.getValue(DataType.NutritionType.PROTEIN)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val carbs = dp.getValue(DataType.NutritionType.CARBOHYDRATE)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val totalFat = dp.getValue(DataType.NutritionType.TOTAL_FAT)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val satFat = dp.getValue(DataType.NutritionType.SATURATED_FAT)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val transFat = dp.getValue(DataType.NutritionType.TRANS_FAT)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val polyFat = dp.getValue(DataType.NutritionType.POLYSATURATED_FAT)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val monoFat = dp.getValue(DataType.NutritionType.MONOSATURATED_FAT)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val fiber = dp.getValue(DataType.NutritionType.DIETARY_FIBER)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val sugar = dp.getValue(DataType.NutritionType.SUGAR)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val cholesterol = dp.getValue(DataType.NutritionType.CHOLESTEROL)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val sodium = dp.getValue(DataType.NutritionType.SODIUM)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }
            val potassium = dp.getValue(DataType.NutritionType.POTASSIUM)?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..100_000.0 }

            BridgeNutrition(
                id = "nutr_${dp.uid}",
                startTime = dp.startTime,
                endTime = eTime,
                zoneOffset = dp.zoneOffset ?: offsetFor(dp.startTime),
                title = dp.getValue(DataType.NutritionType.TITLE),
                mealTypeName = dp.getValue(DataType.NutritionType.MEAL_TYPE)?.name,
                caloriesKcal = calories,
                proteinGrams = protein,
                carbohydrateGrams = carbs,
                totalFatGrams = totalFat,
                saturatedFatGrams = satFat,
                transFatGrams = transFat,
                polyunsaturatedFatGrams = polyFat,
                monounsaturatedFatGrams = monoFat,
                dietaryFiberGrams = fiber,
                sugarGrams = sugar,
                cholesterolMg = cholesterol,
                sodiumMg = sodium,
                potassiumMg = potassium
            )
        }
    }

    private fun offsetFor(instant: Instant): ZoneOffset {
        return ZoneId.systemDefault().rules.getOffset(instant)
    }
}
