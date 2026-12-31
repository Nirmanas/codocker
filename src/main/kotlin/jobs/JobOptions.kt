package nb.api.jobs

import kotlinx.serialization.Serializable

@Serializable
internal data class JobOptions(val model: String, val reasoningEffort: String)
