package nb.api.jobs

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.Logger
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException

internal class JobRunner(
    private val jobs: JobStore,
    private val workspaceRoot: Path,
    private val codexExecutable: String,
    private val log: Logger,
    private val model: String,
    private val reasoningEffort: String,
) {
    suspend fun run() {
        while (currentCoroutineContext().isActive) {
            try {
                val job = jobs.claimNext()
                if (job != null) {
                    runJob(job)
                    continue
                }
            } catch (error: SQLException) {
                log.error("Could not claim the next Codex job", error)
            }
            delay(500)
        }
    }

    private suspend fun runJob(job: QueuedJob) {
        var status = "failed"
        try {
            val exitCode = runCodex(job)
            if (exitCode == 0) {
                status = "succeeded"
            } else {
                log.warn("Codex job {} exited with code {}", job.id, exitCode)
            }
        } catch (error: IOException) {
            log.warn("Could not run Codex job ${job.id}", error)
        } finally {
            while (true) {
                try {
                    withContext(NonCancellable) { jobs.finish(job.id, status) }
                    break
                } catch (error: SQLException) {
                    log.error("Could not record the outcome of Codex job ${job.id}", error)
                    delay(500)
                }
            }
        }
    }

    private suspend fun runCodex(job: QueuedJob, model: String? = this.model, reasoningEffort: String? = this.reasoningEffort): Int {
        val files = JobFiles(workspaceRoot, job.id)
        val payload = Json.Default.parseToJsonElement(job.payload) as JsonObject
        val prompt = (payload["prompt"] as? JsonPrimitive)
            ?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: job.payload
        val promptFile = files.createPromptFile()
        try {
            Files.writeString(promptFile, prompt)
            val process = ProcessBuilder(
                codexExecutable, "--ask-for-approval", "never", "exec",
                "--model", model, "-c", "model_reasoning_effort=\"${reasoningEffort}\"",
                "--sandbox", "workspace-write", "--skip-git-repo-check", "-",
            ).directory(files.workspace.toFile())
                .redirectInput(promptFile.toFile())
                .redirectOutput(files.resultFile.toFile())
                .redirectError(files.logFile.toFile())
                .apply {
                    environment().remove("API_KEY")
                    environment().remove("DISCORD_BOT_TOKEN")
                }
                .start()

            try {
                return runInterruptible { process.waitFor() }
            } finally {
                if (process.isAlive) {
                    process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                    process.destroyForcibly().waitFor()
                }
            }
        } finally {
            Files.deleteIfExists(promptFile)
        }
    }
}
