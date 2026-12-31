package nb.api.data.responses

import kotlinx.serialization.Serializable
import nb.api.jobs.DailyJobSchedule
import nb.api.jobs.JobOptions

@Serializable
internal data class DailyJobAcceptedResponse(
    val scheduleId: String,
    val jobId: String,
    val model: String,
    val reasoningEffort: String,
    val nextRunAt: String,
) {
    constructor(schedule: DailyJobSchedule, options: JobOptions) : this(
        schedule.id, schedule.jobId, options.model, options.reasoningEffort, schedule.nextRunAt.toString(),
    )
}
