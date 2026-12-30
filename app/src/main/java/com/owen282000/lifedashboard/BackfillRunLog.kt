package com.owen282000.lifedashboard

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What the row of a backfill run in the Logs tab keeps as its payload: how far the job got, and
 * why the run ended. The fields from [job] on came with #302; a row from before them has none.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BackfillRunRow(
    val backfill: Boolean = true,
    val status: String,
    val days: Int,
    @SerialName("all_history") val allHistory: Boolean,
    @SerialName("windows_done") val windowsDone: Int,
    @SerialName("window_count") val windowCount: Int,
    /** What the [runs] of this row sent together. */
    @SerialName("records_sent") val recordsSent: Int,
    @SerialName("records_sent_by_job") val recordsSentByJob: Int,
    val restarted: Boolean = false,
    val failure: String? = null,
    /** The [BackfillJob.id], which tells the rows of one job from those of the next. */
    val job: String? = null,
    /** How many runs this row stands for. */
    val runs: Int = 1,
    /** Why Android stopped the run, as [BackgroundRun.stopReason] groups it. */
    @SerialName("stop_reason") val stopReason: String? = null,
    /** The WorkInfo.STOP_REASON_* itself, which says more than its group. */
    @SerialName("stop_code") val stopCode: Int? = null
) {
    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        const val DONE = "done"
        const val PAUSED = "paused"
        const val STOPPED = "stopped"

        /** Paused until the app is in front again, see [BackfillRun.NeedsApp]. */
        const val NEEDS_APP = "needs_app"
        const val FAILED = "failed"

        /** The run handed over to the next one, see [BackfillWaits.RUN_TIME]. */
        const val CONTINUES = "continues"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        /** The row [payload] holds, or null when it is not one. */
        fun decode(payload: String?): BackfillRunRow? = try {
            payload?.let { json.decodeFromString(serializer(), it) }
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}

/**
 * Keeps a backfill of many short runs from filling the Logs tab, which holds 100 rows for the
 * syncs as well. As in [BackgroundRunLog], a run that ended like the one before it goes into the
 * same row, which moves to the top; a run that handed over to the next one goes into the row that
 * comes after it, unless that is a failure.
 */
object BackfillRunLog {

    /** [row] with the rows it takes the place of added in, and how many of those there are; [earlier] is newest first. */
    fun merge(row: BackfillRunRow, earlier: Sequence<BackfillRunRow?>): Pair<BackfillRunRow, Int> {
        var merged = row
        var taken = 0
        for (previous in earlier) {
            if (previous == null || !goesInto(previous, row)) break
            merged = merged.copy(
                recordsSent = merged.recordsSent + previous.recordsSent,
                restarted = merged.restarted || previous.restarted,
                runs = merged.runs + previous.runs
            )
            taken++
        }
        return merged to taken
    }

    private fun goesInto(previous: BackfillRunRow, row: BackfillRunRow): Boolean = when {
        previous.job == null || previous.job != row.job -> false
        // A failure is a row of its own: it is no delivery, and what went through before it was.
        row.status == BackfillRunRow.FAILED -> false
        previous.status == BackfillRunRow.CONTINUES -> true
        else -> previous.status == row.status && previous.stopCode == row.stopCode
    }
}
