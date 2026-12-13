package dev.marvinbarretto.jimbo.telemetry

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import dev.marvinbarretto.jimbo.HealthConnectReader
import dev.marvinbarretto.jimbo.exerciseTypeName
import dev.marvinbarretto.jimbo.stageTypeName
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val TAG = "HealthCollector"
private const val AGGREGATE_SOURCE = "health_connect_aggregate"
private const val DAILY_SOURCE = "health_connect_daily"
private const val HEART_RATE_SOURCE = "health_connect_hr_10min"
private const val HEART_RATE_MINUTE_SOURCE = "health_connect_hr_1min"

/**
 * The 1-minute stream (13 Dec 2026): the band samples about once a minute, and a 10-minute mean hid a brisk burst
 * inside a slow slice, so jimbo-api's walks undercounted brisk minutes. It is its own type, `heart_rate_1min`, beside
 * the 10-minute `heart_rate` stream, which sleep nights, the resting rate, the day chart and blocks keep reading
 * unchanged. Same 48 h lookback, read in 12 h pieces (720 buckets a request).
 */
internal const val HEART_RATE_MINUTE_TYPE = "heart_rate_1min"
internal val HEART_RATE_MINUTE_SLICE: Duration = Duration.ofMinutes(1)
internal val HEART_RATE_MINUTE_PIECE: Duration = Duration.ofHours(12)

/**
 * A band writes to Health Connect only when its app syncs, often hours after
 * the fact: last night's sleep lands when Gadgetbridge next fetches. So sleep
 * and heart rate are read over a trailing lookback, not the sync window. Heart
 * rate looks back 48 h: on 19 Nov 2026 Gadgetbridge lost the band for 33 h and
 * its backfill wrote slices a 24 h lookback never read again. Event ids
 * are content-derived (TelemetryStore), so re-reading an unchanged session or
 * slice posts nothing new. A slice that gains samples on a late sync posts
 * again with the higher `samples`; readers keep the row with the most.
 */
internal val SLEEP_LOOKBACK: Duration = Duration.ofHours(36)
internal val HEART_RATE_LOOKBACK: Duration = Duration.ofHours(48)
internal val HEART_RATE_SLICE: Duration = Duration.ofMinutes(10)

/** [from, to) of whole heart-rate slices ending at or before [now]: a slice still filling is left for the next run. */
internal fun heartRateRange(now: Instant, slice: Duration = HEART_RATE_SLICE): Pair<Instant, Instant> {
    val sliceSeconds = slice.seconds
    val to = Instant.ofEpochSecond(now.epochSecond - Math.floorMod(now.epochSecond, sliceSeconds))
    return to.minus(HEART_RATE_LOOKBACK) to to
}

/**
 * Start of the logical day, mirroring LOGICAL_DAY_CUTOVER_HOURS in
 * jimbo-api's `coach-tz.ts`. Anchoring the daily totals here rather than at
 * midnight — the way `app_usage_daily` does — is deliberate: the server buckets
 * days on this cutover, so a midnight-anchored row would file the small hours
 * under the wrong day.
 */
private const val LOGICAL_DAY_CUTOVER_HOURS = 4L

class HealthConnectCollector(
    private val context: Context
) : Collector {
    override val id: String = "health_connect"
    override val defaultEnabled: Boolean = true
    override val cadence: CollectorCadence = CollectorCadence.Periodic(Duration.ofHours(1))

    override suspend fun collect(window: TimeWindow): List<RawEvent> {
        Log.d(TAG, "Collecting Health Connect telemetry from ${window.start} to ${window.end}")
        val client = HealthConnectClient.getOrCreate(context)
        val filter = TimeRangeFilter.between(window.start, window.end)
        val events = mutableListOf<RawEvent>()

        // Failures used to die in logcat, making server-side gaps (hours of
        // missing steps while every other collector flowed) undiagnosable.
        // Missing permissions and read errors now ship as events themselves,
        // so the DB can always answer "why is HC quiet here?".
        reportMissingPermissions(client, window, events)

        collectAggregateMetrics(client, filter, window, events)
        collectDailyTotals(client, window, events)
        collectMissedDays(client, window, events)
        collectFloors(client, filter, window, events)
        collectExerciseSessions(client, filter, window, events)
        collectSleepSessions(client, window, events)
        collectHeartRate(client, window, events)
        collectHeartRateMinutes(client, window, events)

        Log.d(TAG, "Collected ${events.size} Health Connect events")
        return events
    }

    private suspend fun reportMissingPermissions(
        client: HealthConnectClient,
        window: TimeWindow,
        events: MutableList<RawEvent>
    ): Set<String>? {
        return try {
            val granted = client.permissionController.getGrantedPermissions()
            val expected = HealthConnectReader.PERMISSIONS +
                HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
            val missing = (expected - granted).sorted()
            if (missing.isNotEmpty()) {
                events += RawEvent(
                    collector = id,
                    type = "hc_diagnostic",
                    ts = window.end,
                    payload = mapOf("missing_permissions" to missing)
                )
            }
            granted
        } catch (e: Exception) {
            events += errorEvent("permission_probe", e, window)
            null
        }
    }

    private fun errorEvent(phase: String, e: Exception, window: TimeWindow): RawEvent = RawEvent(
        collector = id,
        type = "hc_error",
        ts = window.end,
        payload = mapOf(
            "phase" to phase,
            "exception" to (e::class.simpleName ?: "Exception"),
            "message" to e.message?.take(200)
        )
    )

    private suspend fun collectAggregateMetrics(
        client: HealthConnectClient,
        filter: TimeRangeFilter,
        window: TimeWindow,
        events: MutableList<RawEvent>
    ) {
        try {
            val aggregate = client.aggregate(
                AggregateRequest(
                    metrics = setOf(
                        StepsRecord.COUNT_TOTAL,
                        DistanceRecord.DISTANCE_TOTAL,
                        ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL,
                        androidx.health.connect.client.records.TotalCaloriesBurnedRecord.ENERGY_TOTAL
                    ),
                    timeRangeFilter = filter
                )
            )

            aggregate[StepsRecord.COUNT_TOTAL]?.let {
                events += scalarEvent("steps", window, it.toDouble(), "count")
            }
            aggregate[DistanceRecord.DISTANCE_TOTAL]?.let {
                events += scalarEvent("distance", window, it.inMeters, "meters")
            }
            aggregate[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL]?.let {
                events += scalarEvent("calories_active", window, it.inKilocalories, "kcal")
            }
            aggregate[androidx.health.connect.client.records.TotalCaloriesBurnedRecord.ENERGY_TOTAL]?.let {
                events += scalarEvent("calories_total", window, it.inKilocalories, "kcal")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Aggregate metrics failed", e)
            events += errorEvent("aggregate", e, window)
        }
    }

    /**
     * Steps, distance and calories for the whole logical day so far — not just
     * the sync window.
     *
     * The windowed rows above cannot answer "how much today": they are trailing
     * two-hour aggregates posted every half hour, so they overlap each other and,
     * worse, any hour the worker fails to run is never asked about again. A day
     * that lost seven hours to doze read 2,028 steps against the phone's own
     * 5,224 on 13 Aug 2026.
     *
     * A since-cutover total is immune to both problems: each post carries the
     * entire day, so overlap is meaningless and a missed run costs nothing but
     * freshness. Health Connect is queried for the range every time, so the
     * figure self-heals the moment the worker runs again.
     *
     * The windowed rows stay — they are what intra-day shape is derived from.
     */
    private suspend fun collectDailyTotals(
        client: HealthConnectClient,
        window: TimeWindow,
        events: MutableList<RawEvent>
    ) {
        val dayStart = startOfLogicalDay(window.end)
        if (!window.end.isAfter(dayStart)) return

        try {
            events += dailyEvents(client, dayStart, window.end)
        } catch (e: Exception) {
            Log.e(TAG, "Daily totals failed", e)
            events += errorEvent("daily_totals", e, window)
        }
    }

    /**
     * Closed days the server has not been sent `*_daily` rows for, oldest first,
     * at most [MAX_BACKFILL_DAYS] back. A phone that could not sync for days
     * (Wi-Fi-only abroad, 17-23 Sep 2026) otherwise never posts those days:
     * [collectDailyTotals] only ever covers today. Health Connect keeps the
     * history, so each day is simply re-read. Event ids are content-derived, so
     * re-posting a day with the same totals is harmless.
     */
    private suspend fun collectMissedDays(
        client: HealthConnectClient,
        window: TimeWindow,
        events: MutableList<RawEvent>
    ) {
        val state = DailyBackfillState(context)
        val yesterday = startOfLogicalDay(window.end).atZone(ZoneId.systemDefault()).toLocalDate().minusDays(1)
        var reached: LocalDate? = null
        for (day in missedDays(state.lastPosted(), yesterday)) {
            try {
                events += dailyEvents(client, logicalDayStart(day), logicalDayStart(day.plusDays(1)))
                reached = day
            } catch (e: Exception) {
                Log.e(TAG, "Backfill of $day failed", e)
                events += errorEvent("daily_backfill", e, window)
                break
            }
        }
        reached?.let(state::stage)
    }

    private suspend fun dailyEvents(client: HealthConnectClient, from: Instant, to: Instant): List<RawEvent> {
        val aggregate = client.aggregate(
            AggregateRequest(
                metrics = setOf(
                    StepsRecord.COUNT_TOTAL,
                    DistanceRecord.DISTANCE_TOTAL,
                    androidx.health.connect.client.records.TotalCaloriesBurnedRecord.ENERGY_TOTAL
                ),
                timeRangeFilter = TimeRangeFilter.between(from, to)
            )
        )
        fun daily(type: String, value: Double, unit: String) = RawEvent(
            collector = id,
            type = type,
            ts = from,
            tsEnd = to,
            value = value,
            unit = unit,
            source = DAILY_SOURCE
        )
        return listOfNotNull(
            aggregate[StepsRecord.COUNT_TOTAL]?.let { daily("steps_daily", it.toDouble(), "count") },
            aggregate[DistanceRecord.DISTANCE_TOTAL]?.let { daily("distance_daily", it.inMeters, "meters") },
            aggregate[androidx.health.connect.client.records.TotalCaloriesBurnedRecord.ENERGY_TOTAL]?.let {
                daily("calories_total_daily", it.inKilocalories, "kcal")
            }
        )
    }

    private fun logicalDayStart(day: LocalDate): Instant =
        day.atStartOfDay(ZoneId.systemDefault()).plusHours(LOGICAL_DAY_CUTOVER_HOURS).toInstant()

    /** The cutover instant on or before [now], in the device's zone. */
    private fun startOfLogicalDay(now: Instant): Instant {
        val zone = ZoneId.systemDefault()
        val local = now.atZone(zone)
        val cutoverToday = local.toLocalDate().atStartOfDay(zone).plusHours(LOGICAL_DAY_CUTOVER_HOURS)
        val start = if (local.isBefore(cutoverToday)) cutoverToday.minusDays(1) else cutoverToday
        return start.toInstant()
    }

    private suspend fun collectFloors(
        client: HealthConnectClient,
        filter: TimeRangeFilter,
        window: TimeWindow,
        events: MutableList<RawEvent>
    ) {
        try {
            val records = client.readRecords(ReadRecordsRequest(FloorsClimbedRecord::class, filter)).records
            if (records.isNotEmpty()) {
                val source = uniqueSourceOrNull(records.map { it.metadata.dataOrigin.packageName })
                events += RawEvent(
                    collector = id,
                    type = "floors",
                    ts = records.minOf { it.startTime },
                    tsEnd = records.maxOf { it.endTime },
                    value = records.sumOf { it.floors.toDouble() },
                    unit = "count",
                    source = source
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Floors collection failed", e)
            events += errorEvent("floors", e, window)
        }
    }

    private suspend fun collectExerciseSessions(
        client: HealthConnectClient,
        filter: TimeRangeFilter,
        window: TimeWindow,
        events: MutableList<RawEvent>
    ) {
        try {
            client.readRecords(ReadRecordsRequest(ExerciseSessionRecord::class, filter)).records.forEach { record ->
                events += RawEvent(
                    collector = id,
                    type = "exercise_session",
                    ts = record.startTime,
                    tsEnd = record.endTime,
                    value = Duration.between(record.startTime, record.endTime).toMinutes().toDouble(),
                    unit = "duration_min",
                    source = record.metadata.dataOrigin.packageName,
                    payload = mapOf(
                        "exercise_type" to exerciseTypeName(record.exerciseType),
                        "hc_uid" to record.metadata.id
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exercise session collection failed", e)
            events += errorEvent("exercise_sessions", e, window)
        }
    }

    /** One `sleep_session` per Health Connect session in the lookback, stages in the payload (empty when the app writes none). */
    private suspend fun collectSleepSessions(
        client: HealthConnectClient,
        window: TimeWindow,
        events: MutableList<RawEvent>
    ) {
        try {
            val filter = TimeRangeFilter.between(window.end.minus(SLEEP_LOOKBACK), window.end)
            client.readRecords(ReadRecordsRequest(SleepSessionRecord::class, filter)).records.forEach { record ->
                events += RawEvent(
                    collector = id,
                    type = "sleep_session",
                    ts = record.startTime,
                    tsEnd = record.endTime,
                    value = Duration.between(record.startTime, record.endTime).toMinutes().toDouble(),
                    unit = "duration_min",
                    source = record.metadata.dataOrigin.packageName,
                    payload = mapOf(
                        "hc_uid" to record.metadata.id,
                        "title" to record.title,
                        "stages" to record.stages.map { stage ->
                            mapOf(
                                "type" to stageTypeName(stage.stage),
                                "start" to stage.startTime.toString(),
                                "end" to stage.endTime.toString()
                            )
                        }
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Sleep session collection failed", e)
            events += errorEvent("sleep_sessions", e, window)
        }
    }

    /** Heart rate as 10-minute slices (avg as value; min, max and sample count in the payload), only slices with samples. */
    private suspend fun collectHeartRate(
        client: HealthConnectClient,
        window: TimeWindow,
        events: MutableList<RawEvent>
    ) {
        try {
            val (from, to) = heartRateRange(window.end)
            val slices = client.aggregateGroupByDuration(
                AggregateGroupByDurationRequest(
                    metrics = setOf(
                        HeartRateRecord.BPM_AVG,
                        HeartRateRecord.BPM_MIN,
                        HeartRateRecord.BPM_MAX,
                        HeartRateRecord.MEASUREMENTS_COUNT
                    ),
                    timeRangeFilter = TimeRangeFilter.between(from, to),
                    timeRangeSlicer = HEART_RATE_SLICE
                )
            )
            slices.forEach { slice ->
                val samples = slice.result[HeartRateRecord.MEASUREMENTS_COUNT] ?: 0L
                val avg = slice.result[HeartRateRecord.BPM_AVG]
                if (samples > 0 && avg != null) {
                    events += RawEvent(
                        collector = id,
                        type = "heart_rate",
                        ts = slice.startTime,
                        tsEnd = slice.endTime,
                        value = avg.toDouble(),
                        unit = "bpm",
                        source = HEART_RATE_SOURCE,
                        payload = mapOf(
                            "min" to slice.result[HeartRateRecord.BPM_MIN],
                            "max" to slice.result[HeartRateRecord.BPM_MAX],
                            "samples" to samples,
                            "origins" to slice.result.dataOrigins.map { it.packageName }.sorted()
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Heart rate collection failed", e)
            events += errorEvent("heart_rate", e, window)
        }
    }

    /** Heart rate as 1-minute slices, type [HEART_RATE_MINUTE_TYPE]: the same shape as [collectHeartRate]'s. */
    private suspend fun collectHeartRateMinutes(
        client: HealthConnectClient,
        window: TimeWindow,
        events: MutableList<RawEvent>
    ) {
        try {
            val (from, to) = heartRateRange(window.end, HEART_RATE_MINUTE_SLICE)
            var start = from
            while (start < to) {
                val end = minOf(start.plus(HEART_RATE_MINUTE_PIECE), to)
                val slices = client.aggregateGroupByDuration(
                    AggregateGroupByDurationRequest(
                        metrics = setOf(
                            HeartRateRecord.BPM_AVG,
                            HeartRateRecord.BPM_MIN,
                            HeartRateRecord.BPM_MAX,
                            HeartRateRecord.MEASUREMENTS_COUNT
                        ),
                        timeRangeFilter = TimeRangeFilter.between(start, end),
                        timeRangeSlicer = HEART_RATE_MINUTE_SLICE
                    )
                )
                slices.forEach { slice ->
                    val samples = slice.result[HeartRateRecord.MEASUREMENTS_COUNT] ?: 0L
                    val avg = slice.result[HeartRateRecord.BPM_AVG]
                    if (samples > 0 && avg != null) {
                        events += RawEvent(
                            collector = id,
                            type = HEART_RATE_MINUTE_TYPE,
                            ts = slice.startTime,
                            tsEnd = slice.endTime,
                            value = avg.toDouble(),
                            unit = "bpm",
                            source = HEART_RATE_MINUTE_SOURCE,
                            payload = mapOf(
                                "min" to slice.result[HeartRateRecord.BPM_MIN],
                                "max" to slice.result[HeartRateRecord.BPM_MAX],
                                "samples" to samples,
                                "origins" to slice.result.dataOrigins.map { it.packageName }.sorted()
                            )
                        )
                    }
                }
                start = end
            }
        } catch (e: Exception) {
            Log.e(TAG, "Heart rate (1 min) collection failed", e)
            events += errorEvent(HEART_RATE_MINUTE_TYPE, e, window)
        }
    }

    private fun scalarEvent(
        type: String,
        window: TimeWindow,
        value: Double,
        unit: String
    ): RawEvent = RawEvent(
        collector = id,
        type = type,
        ts = window.start,
        tsEnd = window.end,
        value = value,
        unit = unit,
        source = AGGREGATE_SOURCE
    )

    private fun uniqueSourceOrNull(sources: List<String>): String? =
        sources.distinct().singleOrNull()
}
