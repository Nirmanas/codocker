package nb.api.data.requests

import kotlinx.serialization.KSerializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import nb.api.enums.JobModel
import nb.api.jobs.JobOptions

// Jobs accept arbitrary JSON fields. Keep the original object for storage and execution.
internal class SubmitJobRequest(val payload: JsonObject, defaults: JobOptions) {
    val options = JobOptions(
        model = option("model", defaults.model),
        reasoningEffort = option("reasoningEffort", defaults.reasoningEffort),
    )

    init {
        // Server-only defaults may refer to a model outside the public catalog.
        if ("model" in payload || "reasoningEffort" in payload) {
            val model = requireNotNull(JobModel.entries.find { it.slug == options.model }) {
                "Unknown model. See GET /api/agents/jobs/options"
            }
            require(options.reasoningEffort in model.efforts) {
                "Invalid reasoningEffort for ${model.slug}. Choose from ${model.efforts.joinToString()}"
            }
        }
    }

    private fun option(key: String, fallback: String): String {
        val value = payload[key] ?: return fallback
        require(value is JsonPrimitive && value.isString) { "$key must be a string" }
        return value.content
    }

    // Bind defaults to the current Ktor application while retaining arbitrary job fields.
    class Serializer(private val defaults: JobOptions) : KSerializer<SubmitJobRequest> {
        private val objectSerializer = JsonObject.serializer()
        override val descriptor = objectSerializer.descriptor

        override fun deserialize(decoder: Decoder): SubmitJobRequest {
            val payload = objectSerializer.deserialize(decoder)
            return try {
                SubmitJobRequest(payload, defaults)
            } catch (error: IllegalArgumentException) {
                throw ValidationError(error.message ?: "Invalid job options")
            }
        }

        override fun serialize(encoder: Encoder, value: SubmitJobRequest) =
            objectSerializer.serialize(encoder, value.payload)
    }

    class ValidationError(message: String) : IllegalArgumentException(message)
}
