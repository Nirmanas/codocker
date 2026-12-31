package nb.api.config

import io.ktor.server.config.ApplicationConfig
import nb.api.jobs.JobOptions

internal class CodexConfig(config: ApplicationConfig) {
    val defaults = JobOptions(
        model = config.required("codex.model"),
        reasoningEffort = config.required("codex.model_reasoning_effort"),
    )

    private fun ApplicationConfig.required(key: String): String =
        requireNotNull(propertyOrNull(key)?.getString()?.takeIf { it.isNotBlank() }) {
            "Set $key before starting the server"
        }
}
