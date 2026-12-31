package nb.api.data.responses

import kotlinx.serialization.Serializable
import nb.api.jobs.JobOptions

@Serializable
internal data class JobAcceptedResponse(
    val id: String,
    val model: String,
    val reasoningEffort: String,
) {
    constructor(id: String, options: JobOptions) : this(id, options.model, options.reasoningEffort)
}
