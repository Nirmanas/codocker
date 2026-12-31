package nb.api.config

import io.ktor.server.config.ApplicationConfig
import nb.api.jobs.JobOptions
import kotlin.test.Test
import kotlin.test.assertEquals

class CodexConfigTest {
    @Test
    fun `application YAML resolves model and effort independently from the environment`() {
        val config = CodexConfig(ApplicationConfig("application.yaml"))
        val expected = JobOptions(
            System.getenv("CODEX_MODEL") ?: "gpt-6.2-sol",
            System.getenv("CODEX_MODEL_REASONING_EFFORT") ?: "medium",
        )
        assertEquals(expected, config.defaults)
    }
}
