package nb.api.jobs

import kotlinx.serialization.json.*

// Visible entries from "codex debug models". Keep the API list and validation in sync.
internal enum class ReasoningEffort { LOW, MEDIUM, HIGH, XHIGH, MAX, ULTRA, PERSISTENT }

internal enum class JobModel(val slug: String, maximum: ReasoningEffort = ReasoningEffort.ULTRA) {
    ASTRA_63("gpt-6.3-astra", ReasoningEffort.PERSISTENT),
    ASTRA_62("gpt-6.2-astra"),
    SOL_62("gpt-6.2-sol"),
    TERRA_61("gpt-6.1-terra"),
    SOL_61("gpt-6.1-sol"),
    ASTRA_6("gpt-6-astra"),
    SOL_6("gpt-6-sol"),
    LUNA_6("gpt-6-luna", ReasoningEffort.MAX),
    LUNA_56("gpt-5.6-luna", ReasoningEffort.MAX);

    val efforts = ReasoningEffort.entries.take(maximum.ordinal + 1).map { it.name.lowercase() }
}

internal data class JobOptions(val model: String, val reasoningEffort: String) {
    fun resolve(payload: JsonObject): JobOptions {
        if ("model" !in payload && "reasoningEffort" !in payload) return this

        fun option(key: String, fallback: String): String {
            val value = payload[key] ?: return fallback
            require(value is JsonPrimitive && value.isString) { "$key must be a string" }
            return value.content
        }
        val selected = option("model", model)
        val effort = option("reasoningEffort", reasoningEffort)
        val entry = JobModel.entries.find { it.slug == selected }
        require(entry != null) { "Unknown model. See GET /api/agents/jobs/options" }
        require(effort in entry.efforts) { "Invalid reasoningEffort for $selected. Choose from ${entry.efforts.joinToString()}" }
        return JobOptions(selected, effort)
    }

    fun catalog() = buildJsonObject {
        put("defaults", buildJsonObject { putOptions(this@JobOptions) })
        putJsonArray("models") {
            for (entry in JobModel.entries) addJsonObject {
                put("model", entry.slug)
                put("reasoningEfforts", JsonArray(entry.efforts.map(::JsonPrimitive)))
            }
        }
    }
}

internal fun JsonObjectBuilder.putOptions(options: JobOptions) {
    put("model", options.model)
    put("reasoningEffort", options.reasoningEffort)
}
