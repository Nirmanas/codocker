package nb.api.data.responses

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import nb.api.jobs.Job

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class JobResponse(
    val id: String,
    val status: String,
    val model: String,
    val reasoningEffort: String,
    val createdAt: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val payload: JsonObject? = null,
) {
    constructor(job: Job) : this(
        job.id, job.status, job.options.model, job.options.reasoningEffort, job.createdAt, job.payload,
    )
}
