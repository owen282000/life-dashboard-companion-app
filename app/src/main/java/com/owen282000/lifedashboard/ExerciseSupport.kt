package com.owen282000.lifedashboard

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Duration

/**
 * ExerciseSessionRecord to payload mapping. The session's own keys are the ones the app always
 * sent, with a readable `name` next to the type number and the session's `title` when the
 * recording app wrote one; what the source app wrote inside the session goes out as two optional arrays: `segments`
 * (each exercise or set, such as five squats or a rest, with its repetitions) and `laps`. Without
 * them a backend sees that a strength workout happened but not what was lifted. `kcal` and
 * `meters` are what the session's own app recorded during it, see [withTotals]. Kept out of
 * HealthConnectManager and HealthSyncManager so the JSON writer can be unit tested without
 * Android, like NutritionSupport.
 */
object ExerciseSupport {

    /** The keys a segment and a lap can carry, for the schema lockstep test. */
    val SEGMENT_KEYS = listOf("type", "start_time", "end_time", "repetitions")
    val LAP_KEYS = listOf("start_time", "end_time", "meters")

    /** Decimals of a session's `kcal` and `meters` in the payload. */
    const val KCAL_DECIMALS = 2
    const val METERS_DECIMALS = 3

    /**
     * A readable name next to the type number: Health Connect's own name for the constant, in
     * lower case (`56` is `running`, `36` `high_intensity_interval_training`), so a receiver
     * needs no lookup table and the names match Google's documentation one for one. A number
     * from a newer Health Connect than this list gets no name; its `type` still goes out.
     */
    val EXERCISE_TYPE_NAMES: Map<Int, String> = mapOf(
        ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT to "other_workout",
        ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON to "badminton",
        ExerciseSessionRecord.EXERCISE_TYPE_BASEBALL to "baseball",
        ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL to "basketball",
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING to "biking",
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY to "biking_stationary",
        ExerciseSessionRecord.EXERCISE_TYPE_BOOT_CAMP to "boot_camp",
        ExerciseSessionRecord.EXERCISE_TYPE_BOXING to "boxing",
        ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS to "calisthenics",
        ExerciseSessionRecord.EXERCISE_TYPE_CRICKET to "cricket",
        ExerciseSessionRecord.EXERCISE_TYPE_DANCING to "dancing",
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL to "elliptical",
        ExerciseSessionRecord.EXERCISE_TYPE_EXERCISE_CLASS to "exercise_class",
        ExerciseSessionRecord.EXERCISE_TYPE_FENCING to "fencing",
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AMERICAN to "football_american",
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AUSTRALIAN to "football_australian",
        ExerciseSessionRecord.EXERCISE_TYPE_FRISBEE_DISC to "frisbee_disc",
        ExerciseSessionRecord.EXERCISE_TYPE_GOLF to "golf",
        ExerciseSessionRecord.EXERCISE_TYPE_GUIDED_BREATHING to "guided_breathing",
        ExerciseSessionRecord.EXERCISE_TYPE_GYMNASTICS to "gymnastics",
        ExerciseSessionRecord.EXERCISE_TYPE_HANDBALL to "handball",
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING to "high_intensity_interval_training",
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING to "hiking",
        ExerciseSessionRecord.EXERCISE_TYPE_ICE_HOCKEY to "ice_hockey",
        ExerciseSessionRecord.EXERCISE_TYPE_ICE_SKATING to "ice_skating",
        ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS to "martial_arts",
        ExerciseSessionRecord.EXERCISE_TYPE_PADDLING to "paddling",
        ExerciseSessionRecord.EXERCISE_TYPE_PARAGLIDING to "paragliding",
        ExerciseSessionRecord.EXERCISE_TYPE_PILATES to "pilates",
        ExerciseSessionRecord.EXERCISE_TYPE_RACQUETBALL to "racquetball",
        ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING to "rock_climbing",
        ExerciseSessionRecord.EXERCISE_TYPE_ROLLER_HOCKEY to "roller_hockey",
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING to "rowing",
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE to "rowing_machine",
        ExerciseSessionRecord.EXERCISE_TYPE_RUGBY to "rugby",
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING to "running",
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL to "running_treadmill",
        ExerciseSessionRecord.EXERCISE_TYPE_SAILING to "sailing",
        ExerciseSessionRecord.EXERCISE_TYPE_SCUBA_DIVING to "scuba_diving",
        ExerciseSessionRecord.EXERCISE_TYPE_SKATING to "skating",
        ExerciseSessionRecord.EXERCISE_TYPE_SKIING to "skiing",
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING to "snowboarding",
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWSHOEING to "snowshoeing",
        ExerciseSessionRecord.EXERCISE_TYPE_SOCCER to "soccer",
        ExerciseSessionRecord.EXERCISE_TYPE_SOFTBALL to "softball",
        ExerciseSessionRecord.EXERCISE_TYPE_SQUASH to "squash",
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING to "stair_climbing",
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE to "stair_climbing_machine",
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING to "strength_training",
        ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING to "stretching",
        ExerciseSessionRecord.EXERCISE_TYPE_SURFING to "surfing",
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER to "swimming_open_water",
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL to "swimming_pool",
        ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS to "table_tennis",
        ExerciseSessionRecord.EXERCISE_TYPE_TENNIS to "tennis",
        ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL to "volleyball",
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING to "walking",
        ExerciseSessionRecord.EXERCISE_TYPE_WATER_POLO to "water_polo",
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING to "weightlifting",
        ExerciseSessionRecord.EXERCISE_TYPE_WHEELCHAIR to "wheelchair",
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA to "yoga"
    )

    fun ExerciseSessionRecord.toExerciseData(): ExerciseData = ExerciseData(
        type = exerciseType.toString(),
        title = title?.trim()?.takeIf { it.isNotEmpty() },
        startTime = startTime,
        endTime = endTime,
        duration = Duration.between(startTime, endTime),
        source = metadata.dataOrigin.packageName,
        uuid = metadata.id,
        segments = segments.map { ExerciseSegmentData(it.segmentType, it.startTime, it.endTime, it.repetitions) },
        laps = laps.map { ExerciseLapData(it.startTime, it.endTime, it.length?.inMeters) }
    )

    /**
     * The one question asked about [session]: both totals in a single call, from its start to
     * its end and only from the app that wrote it, since a phone and a watch that both counted
     * the same run would otherwise add up. A total is asked for only when its type is switched
     * on to be sent, so in [sendingTypes], and has its own read permission: a type the user
     * switched off stays out of the payload here too. Null when there is nothing to ask:
     * neither total wanted, no known source to filter on, or a session without a length.
     */
    fun totalsQuery(
        session: ExerciseData,
        grantedPermissions: Set<String>,
        sendingTypes: Set<HealthDataType>
    ): ExerciseTotalsQuery? {
        val kcal = HealthDataType.ACTIVE_CALORIES in sendingTypes &&
            HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class) in grantedPermissions
        val meters = HealthDataType.DISTANCE in sendingTypes &&
            HealthPermission.getReadPermission(DistanceRecord::class) in grantedPermissions
        val source = session.source?.takeIf { it.isNotEmpty() } ?: return null
        if ((!kcal && !meters) || !session.startTime.isBefore(session.endTime)) return null
        return ExerciseTotalsQuery(session.startTime, session.endTime, source, kcal, meters)
    }

    /** [this] as Health Connect takes it. */
    fun ExerciseTotalsQuery.toAggregateRequest(): AggregateRequest = AggregateRequest(
        metrics = buildSet {
            if (kcal) add(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)
            if (meters) add(DistanceRecord.DISTANCE_TOTAL)
        },
        timeRangeFilter = TimeRangeFilter.between(start, end),
        dataOriginFilter = setOf(DataOrigin(source))
    )

    /**
     * [sessions] with the active calories and distance of each, one [aggregate] call per
     * session, which is one call of Health Connect's read quota. A total Health Connect has
     * no record for stays null and is left out of the payload, as is one whose type is switched
     * off in [sendingTypes] or whose permission is missing; none becomes 0. A total of 0 or less says as little and is left out too.
     * Calories are rounded to [KCAL_DECIMALS] decimals and meters to [METERS_DECIMALS], the
     * same as the iOS app, so a prorated record does not go out with fifteen digits.
     *
     * The totals are extras: when a call fails or [withinBudget] says the read step has run
     * long, the sessions left go out without them. Only a refusal for the quota is thrown, so
     * the caller can read the sessions again later instead of sending them without totals
     * for good.
     */
    suspend fun withTotals(
        sessions: List<ExerciseData>,
        grantedPermissions: Set<String>,
        sendingTypes: Set<HealthDataType>,
        withinBudget: () -> Boolean = { true },
        aggregate: suspend (ExerciseTotalsQuery) -> ExerciseTotals
    ): List<ExerciseData> {
        var asking = true
        return sessions.map { session ->
            val query = if (asking) totalsQuery(session, grantedPermissions, sendingTypes) else null
            if (query == null) return@map session
            if (!withinBudget()) {
                asking = false
                return@map session
            }
            try {
                val totals = aggregate(query)
                // Only what was asked for, whatever the answer holds.
                session.copy(
                    kcal = totals.kcal.takeIf { query.kcal }?.let { sendable(it, KCAL_DECIMALS) },
                    meters = totals.meters.takeIf { query.meters }?.let { sendable(it, METERS_DECIMALS) }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ResilientReadLogic.isQuotaError(e)) throw e
                asking = false
                session
            }
        }
    }

    /** [value] rounded to [decimals], or null when nothing above 0 is left of it. */
    private fun sendable(value: Double, decimals: Int): Double? {
        if (!value.isFinite()) return null
        return java.math.BigDecimal.valueOf(value).setScale(decimals, java.math.RoundingMode.HALF_UP).toDouble().takeIf { it > 0.0 }
    }

    /**
     * How long the session was going: its duration without the pauses its app wrote as segments.
     * Null when it wrote none, since a pause may then have gone unrecorded, and when nothing is
     * left. A rest between sets is part of the workout, as it is in Apple Health's workout time.
     */
    internal fun activeSeconds(session: ExerciseData): Long? {
        var paused = Duration.ZERO
        var countedTo = session.startTime
        session.segments
            .filter { it.type == ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE }
            .sortedBy { it.startTime }
            .forEach { pause ->
                val from = maxOf(pause.startTime, countedTo)
                val to = minOf(pause.endTime, session.endTime)
                if (to > from) {
                    paused += Duration.between(from, to)
                    countedTo = to
                }
            }
        if (paused.isZero) return null
        return (session.duration - paused).seconds.takeIf { it > 0 }
    }

    /**
     * A session as the payload carries it. The arrays are left out when the source app wrote no
     * segments or laps, so such a session reads exactly as before; so is a segment's
     * `repetitions` when it is 0, Health Connect's value for none written.
     */
    fun JsonObjectBuilder.putExercise(session: ExerciseData, metadata: JsonObject? = null) {
        put("type", session.type)
        session.type.toIntOrNull()?.let { EXERCISE_TYPE_NAMES[it] }?.let { put("name", it) }
        // What the user or the recording app called the session, such as "Leg day"; left out
        // when it wrote none.
        session.title?.let { put("title", it) }
        put("start_time", session.startTime.toString())
        put("end_time", session.endTime.toString())
        put("duration_seconds", session.duration.seconds)
        activeSeconds(session)?.let { put("active_duration_seconds", it) }
        session.uuid?.let { put("uuid", it) }
        metadata?.let { put("metadata", it) }
        session.source?.let { put("source", it) }
        // Left out, never 0, when the session's app recorded none, the type is switched off or
        // the permission is missing.
        session.kcal?.let { put("kcal", it) }
        session.meters?.let { put("meters", it) }
        if (session.segments.isNotEmpty()) {
            putJsonArray("segments") {
                session.segments.forEach { segment ->
                    addJsonObject {
                        put("type", segment.type.toString())
                        put("start_time", segment.startTime.toString())
                        put("end_time", segment.endTime.toString())
                        if (segment.repetitions > 0) put("repetitions", segment.repetitions)
                    }
                }
            }
        }
        if (session.laps.isNotEmpty()) {
            putJsonArray("laps") {
                session.laps.forEach { lap ->
                    addJsonObject {
                        put("start_time", lap.startTime.toString())
                        put("end_time", lap.endTime.toString())
                        lap.meters?.let { put("meters", it) }
                    }
                }
            }
        }
    }
}
