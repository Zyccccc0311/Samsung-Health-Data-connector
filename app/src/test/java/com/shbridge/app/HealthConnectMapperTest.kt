package com.shbridge.app

import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.SleepSessionRecord
import com.shbridge.app.healthconnect.HealthConnectMapper
import com.shbridge.app.model.*
import com.shbridge.app.samsung.SamsungHealthReader
import com.shbridge.app.sync.BridgeSyncManager
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class HealthConnectMapperTest {

    private val baseNow: Instant = Instant.parse("2026-12-19T12:00:00Z")
    private val utc: ZoneOffset = ZoneOffset.UTC

    @Test
    fun skinTemperature_withSampleAtEndTime_andSinglePoint_succeedsAndPreservesAbsoluteValues() {
        val start = Instant.parse("2026-12-19T01:00:00Z")
        val mid = Instant.parse("2026-12-19T03:00:00Z")
        val end = Instant.parse("2026-12-19T06:00:00Z")

        val multiPoint = BridgeSkinTempWindow(
            id = "skin_multi",
            startTime = start,
            endTime = end, // Last sample timestamp == endTime
            zoneOffset = utc,
            samples = listOf(
                BridgeSkinTempSample(time = start, tempCelsius = 33.2),
                BridgeSkinTempSample(time = mid, tempCelsius = 33.6),
                BridgeSkinTempSample(time = end, tempCelsius = 33.4)
            )
        )

        val singlePointTime = Instant.parse("2026-12-19T07:00:00Z")
        val singlePoint = BridgeSkinTempWindow(
            id = "skin_single",
            startTime = singlePointTime,
            endTime = singlePointTime,
            zoneOffset = utc,
            samples = listOf(
                BridgeSkinTempSample(time = singlePointTime, tempCelsius = 34.1)
            )
        )

        val warnings = mutableListOf<String>()
        val records = HealthConnectMapper.mapSkinTemperature(
            items = listOf(multiPoint, singlePoint),
            now = baseNow,
            clientRecordVersion = 100L,
            onWarning = { warnings.add(it) }
        )

        assertTrue("Expected no warnings, got: $warnings", warnings.isEmpty())
        assertEquals(2, records.size)

        val rMulti = records[0]
        assertTrue(rMulti.deltas.maxOf { it.time }.isBefore(rMulti.endTime))
        assertEquals(3, rMulti.deltas.size)
        val expectedTemps = listOf(33.2, 33.6, 33.4)
        val baseline = rMulti.baseline!!.inCelsius
        rMulti.deltas.forEachIndexed { idx, delta ->
            val reconstructed = baseline + delta.delta.inCelsius
            assertEquals(expectedTemps[idx], reconstructed, 1e-6)
        }

        val rSingle = records[1]
        assertTrue(rSingle.deltas.maxOf { it.time }.isBefore(rSingle.endTime))
        assertEquals(1, rSingle.deltas.size)
        assertEquals(34.1, rSingle.baseline!!.inCelsius + rSingle.deltas[0].delta.inCelsius, 1e-6)
    }

    @Test
    fun exerciseRoute_withPointAtEndTime_andDuplicateTimestamps_succeeds() {
        val start = Instant.parse("2026-12-19T08:00:00Z")
        val mid = Instant.parse("2026-12-19T08:15:00Z")
        val end = Instant.parse("2026-12-19T08:30:00Z")

        val session = BridgeExerciseSession(
            id = "ex_route_test",
            startTime = start,
            endTime = end,
            zoneOffset = utc,
            exerciseTypeName = "RUNNING",
            customTitle = "Morning Run",
            route = listOf(
                BridgeExerciseLocation(start, 37.7749, -122.4194, altitudeMeters = 10.0, accuracyMeters = 5.0),
                // Duplicate timestamp at mid
                BridgeExerciseLocation(mid, 37.7755, -122.4180, altitudeMeters = 12.0, accuracyMeters = 4.0),
                BridgeExerciseLocation(mid.plusNanos(500_000L), 37.7756, -122.4179, altitudeMeters = 12.5, accuracyMeters = 4.0),
                // Point exactly at session endTime
                BridgeExerciseLocation(end, 37.7760, -122.4170, altitudeMeters = 15.0, accuracyMeters = 6.0),
                // Out-of-bounds far-future point should be excluded rather than collapsed
                BridgeExerciseLocation(end.plusSeconds(60L), 37.7800, -122.4100, altitudeMeters = Double.NaN, accuracyMeters = 5.0)
            )
        )

        val warnings = mutableListOf<String>()
        val records = HealthConnectMapper.mapExercises(
            items = listOf(session),
            includeRoute = true,
            includeCalories = false,
            includeDistance = false,
            includeVo2Max = false,
            includeElevation = false,
            includeSpeed = false,
            includePower = false,
            now = baseNow,
            clientRecordVersion = 101L,
            onWarning = { warnings.add(it) }
        )

        assertTrue("Expected no warnings, got: $warnings", warnings.isEmpty())
        assertEquals(1, records.size)
        val exRecord = records[0] as ExerciseSessionRecord
        val routeResult = exRecord.exerciseRouteResult
        assertTrue("Expected ExerciseRouteResult.Data, got $routeResult", routeResult is ExerciseRouteResult.Data)
        val routePoints = (routeResult as ExerciseRouteResult.Data).exerciseRoute.route
        assertEquals(3, routePoints.size)
        assertTrue(routePoints.last().time.isBefore(exRecord.endTime))
        assertTrue(routePoints.zipWithNext().all { (a, b) -> a.time.isBefore(b.time) })
    }

    @Test
    fun futureTimestamps_clampsMinorClockSkew_andSkipsFarFuture() {
        val validPast = BridgeBodyTemperature("bt_past", baseNow.minusSeconds(60L), utc, 36.6)
        val minorSkew = BridgeBodyTemperature("bt_skew", baseNow.plusSeconds(3L), utc, 36.7)
        val farFuture = BridgeBodyTemperature("bt_future", baseNow.plusSeconds(4 * 3600L), utc, 36.8)

        val warnings = mutableListOf<String>()
        val records = HealthConnectMapper.mapBodyTemperature(
            items = listOf(validPast, minorSkew, farFuture),
            now = baseNow,
            clientRecordVersion = 200L,
            onWarning = { warnings.add(it) }
        )

        assertEquals(2, records.size)
        assertFalse(records[0].time.isAfter(baseNow))
        assertFalse(records[1].time.isAfter(baseNow))
        assertEquals(baseNow, records[1].time)
        assertTrue("Expected warning for far-future timestamp", warnings.isNotEmpty())
    }

    @Test
    fun faultIsolation_skipsMalformedRecordWithoutAbortingBatch() {
        val valid1 = BridgeBloodPressure("bp_1", baseNow.minusSeconds(120L), utc, 118.0, 76.0)
        // Systolic 299 / Diastolic 199 passes Samsung reader bounds (300/200) and tests BloodPressureRecord validation
        // Use an extreme invalid Hydration/Steps or NaN/out-of-range record that throws inside HC constructor:
        // StepsRecord throws on count > 1_000_000L; here pass NutritionRecord/Sleep or BloodPressure
        val badBp = BridgeBloodPressure("bp_bad", baseNow.minusSeconds(60L), utc, 295.0, 195.0)
        val valid2 = BridgeBloodPressure("bp_2", baseNow.minusSeconds(30L), utc, 122.0, 80.0)

        val warnings = mutableListOf<String>()
        val records = HealthConnectMapper.mapBloodPressure(
            items = listOf(valid1, badBp, valid2),
            now = baseNow,
            clientRecordVersion = 300L,
            onWarning = { warnings.add(it) }
        )

        assertEquals(2, records.size)
        assertEquals("sh_bridge_bp_1", records[0].metadata.clientRecordId)
        assertEquals("sh_bridge_bp_2", records[1].metadata.clientRecordId)
        assertTrue("Expected warning for malformed BP record", warnings.isNotEmpty())
    }

    @Test
    fun clientRecordVersion_andClientRecordId_areDeterministicAndMonotonic() {
        val start = Instant.parse("2026-12-19T09:00:00Z")
        val end = Instant.parse("2026-12-19T10:00:00Z")
        val bucket = BridgeStepBucket("steps_1h_${start.toEpochMilli()}", start, end, utc, 1234L)

        val v1Records = HealthConnectMapper.mapSteps(
            items = listOf(bucket),
            now = baseNow,
            clientRecordVersion = 1000L
        )
        val v2Records = HealthConnectMapper.mapSteps(
            items = listOf(bucket),
            now = baseNow,
            clientRecordVersion = 2000L
        )

        assertEquals(1, v1Records.size)
        assertEquals(1, v2Records.size)
        assertTrue(v1Records[0].metadata.clientRecordId!!.startsWith("sh_bridge_"))
        assertEquals(v1Records[0].metadata.clientRecordId, v2Records[0].metadata.clientRecordId)
        assertEquals(1000L, v1Records[0].metadata.clientRecordVersion)
        assertEquals(2000L, v2Records[0].metadata.clientRecordVersion)
        assertTrue(v2Records[0].metadata.clientRecordVersion > v1Records[0].metadata.clientRecordVersion)
    }

    @Test
    fun estimateDailyRestingHeartRate_usesPerDayFallbackAndIgnoresShortNapsWhenMainSleepExists() {
        val day1SleepStart = Instant.parse("2026-12-17T23:00:00Z")
        val day1SleepEnd = Instant.parse("2026-12-18T06:00:00Z") // 7h main sleep
        val day1NapStart = Instant.parse("2026-12-18T13:00:00Z")
        val day1NapEnd = Instant.parse("2026-12-18T13:30:00Z") // 30m afternoon nap

        val sleeps = listOf(
            BridgeSleepSession("s1", "p1", day1SleepStart, day1SleepEnd, utc, emptyList()),
            BridgeSleepSession("s1_nap", "p1_nap", day1NapStart, day1NapEnd, utc, emptyList())
        )

        val day1SleepSamples = listOf(50L, 51L, 52L, 53L, 54L, 55L, 56L, 57L, 58L, 59L).mapIndexed { i, bpm ->
            BridgeHeartRateSample(day1SleepStart.plusSeconds((i + 1) * 600L), bpm)
        }
        val day1NapSamples = listOf(82L, 84L, 85L, 86L, 88L).mapIndexed { i, bpm ->
            BridgeHeartRateSample(day1NapStart.plusSeconds((i + 1) * 180L), bpm)
        }
        // Day 2 has NO sleep session, only overnight 02:00-05:00 HR samples
        val day2OvernightSamples = listOf(54L, 55L, 56L, 57L, 58L, 60L).mapIndexed { i, bpm ->
            BridgeHeartRateSample(Instant.parse("2026-12-19T02:00:00Z").plusSeconds(i * 1800L), bpm)
        }

        val heartRates = listOf(
            BridgeHeartRateRecord("hr_d1_s", day1SleepStart, day1SleepEnd, utc, day1SleepSamples),
            BridgeHeartRateRecord("hr_d1_n", day1NapStart, day1NapEnd, utc, day1NapSamples),
            BridgeHeartRateRecord("hr_d2", Instant.parse("2026-12-19T02:00:00Z"), Instant.parse("2026-12-19T05:00:00Z"), utc, day2OvernightSamples)
        )

        val rhrs = BridgeSyncManager.estimateDailyRestingHeartRate(
            sleeps = sleeps,
            heartRates = heartRates,
            zone = utc,
            nowInstant = baseNow
        )

        assertEquals(2, rhrs.size)
        val day1Rhr = rhrs.first { it.id == "est_rhr_${LocalDate.of(2026, 12, 18)}" }
        val day2Rhr = rhrs.first { it.id == "est_rhr_${LocalDate.of(2026, 12, 19)}" }

        assertEquals(day1SleepEnd, day1Rhr.time)
        assertTrue("Expected Day 1 RHR from main sleep (~51), got ${day1Rhr.bpm}", day1Rhr.bpm in 50L..53L)
        assertTrue("Expected Day 2 RHR from overnight fallback (~55), got ${day2Rhr.bpm}", day2Rhr.bpm in 54L..56L)
    }

    @Test
    fun sleepStages_clampsAndRemovesOverlaps() {
        val start = Instant.parse("2026-12-19T00:00:00Z")
        val end = Instant.parse("2026-12-19T07:00:00Z")

        val sleep = BridgeSleepSession(
            id = "sleep_overlap",
            parentUid = "p_sleep",
            startTime = start,
            endTime = end,
            zoneOffset = utc,
            stages = listOf(
                // Starts before session
                BridgeSleepStage(start.minusSeconds(600L), start.plusSeconds(3600L), "LIGHT"),
                // Overlaps previous stage
                BridgeSleepStage(start.plusSeconds(1800L), start.plusSeconds(7200L), "DEEP"),
                // Ends after session
                BridgeSleepStage(start.plusSeconds(7200L), end.plusSeconds(600L), "REM"),
                // Completely contained inside previous stage -> should be dropped
                BridgeSleepStage(start.plusSeconds(3000L), start.plusSeconds(3300L), "AWAKE")
            )
        )

        val records = HealthConnectMapper.mapSleep(
            items = listOf(sleep),
            now = baseNow,
            clientRecordVersion = 400L
        )

        assertEquals(1, records.size)
        val sRecord = records[0]
        assertEquals(3, sRecord.stages.size)
        assertEquals(start, sRecord.stages.first().startTime)
        assertEquals(end, sRecord.stages.last().endTime)
        assertEquals(SleepSessionRecord.STAGE_TYPE_LIGHT, sRecord.stages[0].stage)
        assertEquals(SleepSessionRecord.STAGE_TYPE_DEEP, sRecord.stages[1].stage)
        assertEquals(SleepSessionRecord.STAGE_TYPE_REM, sRecord.stages[2].stage)
        assertTrue(sRecord.stages.zipWithNext().all { (a, b) -> !a.endTime.isAfter(b.startTime) })
    }

    @Test
    fun stepBucketing_selectsAdaptiveGranularityAndDeterministicMinuteAlignedIds() {
        assertEquals(1, SamsungHealthReader.stepGroupMinutesForRange(1L))
        assertEquals(1, SamsungHealthReader.stepGroupMinutesForRange(7L))
        assertEquals(5, SamsungHealthReader.stepGroupMinutesForRange(30L))
        assertEquals(15, SamsungHealthReader.stepGroupMinutesForRange(90L))

        val sampleTime = Instant.parse("2026-12-20T09:17:42Z")
        assertEquals(
            "steps_1m_${Instant.parse("2026-12-20T09:17:00Z").toEpochMilli()}",
            SamsungHealthReader.buildStepBucketId(sampleTime, 1)
        )
        assertEquals(
            "steps_5m_${Instant.parse("2026-12-20T09:15:00Z").toEpochMilli()}",
            SamsungHealthReader.buildStepBucketId(sampleTime, 5)
        )

        val bucketStart = Instant.parse("2026-12-20T09:17:00Z")
        val bucketEnd = Instant.parse("2026-12-20T09:18:00Z")
        val bucket = BridgeStepBucket(
            id = SamsungHealthReader.buildStepBucketId(bucketStart, 1),
            startTime = bucketStart,
            endTime = bucketEnd,
            zoneOffset = utc,
            count = 123L
        )
        val mapped = HealthConnectMapper.mapSteps(
            items = listOf(bucket),
            now = Instant.parse("2026-12-20T12:00:00Z"),
            clientRecordVersion = 500L
        )
        assertEquals(1, mapped.size)
        assertEquals(123L, mapped[0].count)
        assertTrue(mapped[0].startTime.toEpochMilli() < mapped[0].endTime.toEpochMilli())
        assertEquals("sh_bridge_steps_1m_${bucketStart.toEpochMilli()}", mapped[0].metadata.clientRecordId)
    }

    @Test
    fun stepQuerySplit_usesSingle1MinuteTierForShortRanges_andSplitsRecent7DaysForLongRanges() {
        val end = LocalDateTime.of(2026, 12, 20, 18, 14)
        assertNull(SamsungHealthReader.computeStepQuerySplit(LocalDateTime.of(2026, 12, 20, 0, 0), end, 1L))
        assertNull(SamsungHealthReader.computeStepQuerySplit(LocalDateTime.of(2026, 12, 14, 0, 0), end, 7L))
        assertEquals(
            LocalDateTime.of(2026, 12, 14, 0, 0),
            SamsungHealthReader.computeStepQuerySplit(LocalDateTime.of(2026, 9, 22, 0, 0), end, 90L)
        )
    }
}
