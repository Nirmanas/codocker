package nb.api.data.responses

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import nb.api.jobs.DailyJob

@Serializable
internal data class DailyJobResponse(
    val scheduleId: String,
    val payload: JsonObject,
    val model: String,
    val reasoningEffort: String,
    val nextRunAt: String,
) {
    constructor(job: DailyJob) : this(
        job.id, job.payload, job.options.model, job.options.reasoningEffort, job.nextRunAt.toString(),
    )
}
