package nb.api.data.responses

import kotlinx.serialization.Serializable
import nb.api.enums.JobModel
import nb.api.jobs.JobOptions

@Serializable
internal data class JobOptionsResponse(
    val defaults: JobOptions,
    val models: List<Model>,
) {
    constructor(defaults: JobOptions) : this(defaults, JobModel.entries.map { Model(it.slug, it.efforts) })

    @Serializable
    data class Model(val model: String, val reasoningEfforts: List<String>)
}
