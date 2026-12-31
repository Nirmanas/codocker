package nb.api.jobs

import kotlinx.serialization.json.JsonObject
import java.time.Instant

internal data class Job(
    val id: String,
    val status: String,
    val createdAt: String,
    val options: JobOptions,
    val payload: JsonObject? = null,
)

internal data class QueuedJob(val id: String, val payload: String, val options: JobOptions)
internal data class DailyJobSchedule(val id: String, val jobId: String, val nextRunAt: Instant)
internal data class DailyJob(val id: String, val payload: JsonObject, val nextRunAt: Instant, val options: JobOptions)
