package com.owen282000.lifedashboard

import androidx.health.connect.client.records.ExerciseCompletionGoal
import androidx.health.connect.client.records.ExercisePerformanceTarget
import androidx.health.connect.client.records.PlannedExerciseSessionRecord
import androidx.health.connect.client.records.PlannedExerciseStep
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Duration
import java.time.Instant

/**
 * A workout a training app planned, from Health Connect's PlannedExerciseSessionRecord: when,
 * what kind, and the blocks of steps it is made of.
 */
data class PlannedExerciseData(
    /** Health Connect's exercise type number, the same numbers an exercise session carries. */
    val type: String,
    val startTime: Instant,
    val endTime: Instant,
    val duration: Duration,
    /** False when the plan only names a day: Health Connect then puts the start at noon. */
    val hasExplicitTime: Boolean,
    val title: String? = null,
    val notes: String? = null,
    /** The id of the exercise session that completed this plan, once there is one. */
    val completedExerciseUuid: String? = null,
    val blocks: List<PlannedExerciseBlockData> = emptyList(),
    val source: String? = null,
    val uuid: String? = null
)

data class PlannedExerciseBlockData(
    val repetitions: Int,
    val description: String? = null,
    val steps: List<PlannedExerciseStepData> = emptyList()
)

/** One step of a block. [type] is Health Connect's ExerciseSegment constant, as in an exercise session's segments. */
data class PlannedExerciseStepData(
    val type: Int,
    val phase: String,
    val description: String? = null,
    val completionGoal: PlannedExerciseMeasure,
    val performanceTargets: List<PlannedExerciseMeasure> = emptyList()
)

/**
 * A completion goal or a performance target: its kind, and the numbers it holds under the keys
 * the payload uses, units in the names.
 */
data class PlannedExerciseMeasure(val type: String, val values: List<Pair<String, Number>> = emptyList())

/**
 * PlannedExerciseSessionRecord to payload mapping, kept out of HealthConnectManager and
 * HealthSyncManager so the JSON writer can be unit tested without Android, like ExerciseSupport.
 */
object PlannedExerciseSupport {

    /** The keys a block and a step can carry, for the schema lockstep test. */
    val BLOCK_KEYS = listOf("repetitions", "description", "steps")
    val STEP_KEYS = listOf("type", "phase", "description", "completion_goal", "performance_targets")

    /** Every `type` a completion goal can have. */
    val GOAL_TYPES = listOf(
        "distance", "duration", "distance_and_duration", "steps", "repetitions",
        "active_calories", "total_calories", "manual", "unknown"
    )

    /** Every `type` a performance target can have. */
    val TARGET_TYPES = listOf(
        "heart_rate", "speed", "power", "cadence", "weight", "rate_of_perceived_exertion", "amrap", "unknown"
    )

    val PHASES = listOf("warmup", "rest", "active", "cooldown", "recovery", "unknown")

    fun phaseName(phase: Int): String = when (phase) {
        PlannedExerciseStep.EXERCISE_PHASE_WARMUP -> "warmup"
        PlannedExerciseStep.EXERCISE_PHASE_REST -> "rest"
        PlannedExerciseStep.EXERCISE_PHASE_ACTIVE -> "active"
        PlannedExerciseStep.EXERCISE_PHASE_COOLDOWN -> "cooldown"
        PlannedExerciseStep.EXERCISE_PHASE_RECOVERY -> "recovery"
        else -> "unknown"
    }

    fun goalOf(goal: ExerciseCompletionGoal): PlannedExerciseMeasure = when (goal) {
        is ExerciseCompletionGoal.DistanceGoal -> PlannedExerciseMeasure("distance", listOf("meters" to goal.distance.inMeters))
        is ExerciseCompletionGoal.DurationGoal -> PlannedExerciseMeasure("duration", listOf("seconds" to goal.duration.seconds))
        is ExerciseCompletionGoal.DistanceAndDurationGoal -> PlannedExerciseMeasure(
            "distance_and_duration",
            listOf("meters" to goal.distance.inMeters, "seconds" to goal.duration.seconds)
        )
        is ExerciseCompletionGoal.StepsGoal -> PlannedExerciseMeasure("steps", listOf("steps" to goal.steps))
        is ExerciseCompletionGoal.RepetitionsGoal -> PlannedExerciseMeasure("repetitions", listOf("repetitions" to goal.repetitions))
        is ExerciseCompletionGoal.ActiveCaloriesBurnedGoal ->
            PlannedExerciseMeasure("active_calories", listOf("calories" to goal.activeCalories.inKilocalories))
        is ExerciseCompletionGoal.TotalCaloriesBurnedGoal ->
            PlannedExerciseMeasure("total_calories", listOf("calories" to goal.totalCalories.inKilocalories))
        is ExerciseCompletionGoal.ManualCompletion -> PlannedExerciseMeasure("manual")
        else -> PlannedExerciseMeasure("unknown")
    }

    fun targetOf(target: ExercisePerformanceTarget): PlannedExerciseMeasure = when (target) {
        is ExercisePerformanceTarget.HeartRateTarget ->
            PlannedExerciseMeasure("heart_rate", listOf("min_bpm" to target.minHeartRate, "max_bpm" to target.maxHeartRate))
        is ExercisePerformanceTarget.SpeedTarget -> PlannedExerciseMeasure(
            "speed",
            listOf("min_meters_per_second" to target.minSpeed.inMetersPerSecond, "max_meters_per_second" to target.maxSpeed.inMetersPerSecond)
        )
        is ExercisePerformanceTarget.PowerTarget ->
            PlannedExerciseMeasure("power", listOf("min_watts" to target.minPower.inWatts, "max_watts" to target.maxPower.inWatts))
        is ExercisePerformanceTarget.CadenceTarget ->
            PlannedExerciseMeasure("cadence", listOf("min_per_minute" to target.minCadence, "max_per_minute" to target.maxCadence))
        is ExercisePerformanceTarget.WeightTarget -> PlannedExerciseMeasure("weight", listOf("kilograms" to target.mass.inKilograms))
        is ExercisePerformanceTarget.RateOfPerceivedExertionTarget ->
            PlannedExerciseMeasure("rate_of_perceived_exertion", listOf("rpe" to target.rpe))
        is ExercisePerformanceTarget.AmrapTarget -> PlannedExerciseMeasure("amrap")
        else -> PlannedExerciseMeasure("unknown")
    }

    fun PlannedExerciseSessionRecord.toPlannedExerciseData(): PlannedExerciseData = PlannedExerciseData(
        type = exerciseType.toString(),
        startTime = startTime,
        endTime = endTime,
        duration = Duration.between(startTime, endTime),
        hasExplicitTime = hasExplicitTime,
        title = title.clean(),
        notes = notes.clean(),
        completedExerciseUuid = completedExerciseSessionId,
        blocks = blocks.map { block ->
            PlannedExerciseBlockData(
                repetitions = block.repetitions,
                description = block.description.clean(),
                steps = block.steps.map { step ->
                    PlannedExerciseStepData(
                        type = step.exerciseType,
                        phase = phaseName(step.exercisePhase),
                        description = step.description.clean(),
                        completionGoal = goalOf(step.completionGoal),
                        performanceTargets = step.performanceTargets.map(::targetOf)
                    )
                }
            )
        },
        source = metadata.dataOrigin.packageName,
        uuid = metadata.id
    )

    private fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * A planned workout as the payload carries it. `type` and `name` are the ones of an
     * `exercise` session, so a plan and the session that completed it read alike; texts the
     * planning app did not write and a plan without blocks are left out.
     */
    fun JsonObjectBuilder.putPlannedExercise(plan: PlannedExerciseData, metadata: JsonObject? = null) {
        put("type", plan.type)
        plan.type.toIntOrNull()?.let { ExerciseSupport.EXERCISE_TYPE_NAMES[it] }?.let { put("name", it) }
        plan.title?.let { put("title", it) }
        plan.notes?.let { put("notes", it) }
        put("start_time", plan.startTime.toString())
        put("end_time", plan.endTime.toString())
        put("duration_seconds", plan.duration.seconds)
        put("has_explicit_time", plan.hasExplicitTime)
        plan.completedExerciseUuid?.let { put("completed_exercise_uuid", it) }
        plan.uuid?.let { put("uuid", it) }
        metadata?.let { put("metadata", it) }
        plan.source?.let { put("source", it) }
        if (plan.blocks.isNotEmpty()) {
            putJsonArray("blocks") {
                plan.blocks.forEach { block ->
                    addJsonObject {
                        put("repetitions", block.repetitions)
                        block.description?.let { put("description", it) }
                        putJsonArray("steps") {
                            block.steps.forEach { step ->
                                addJsonObject {
                                    put("type", step.type.toString())
                                    put("phase", step.phase)
                                    step.description?.let { put("description", it) }
                                    putJsonObject("completion_goal") { putMeasure(step.completionGoal) }
                                    if (step.performanceTargets.isNotEmpty()) {
                                        putJsonArray("performance_targets") {
                                            step.performanceTargets.forEach { addJsonObject { putMeasure(it) } }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun JsonObjectBuilder.putMeasure(measure: PlannedExerciseMeasure) {
        put("type", measure.type)
        measure.values.forEach { (key, value) -> put(key, value) }
    }
}
