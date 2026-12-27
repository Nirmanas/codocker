package nb.api.jobs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import nb.api.services.DiscordService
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
    private val discord: DiscordService = DiscordService(),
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
        var files: JobFiles? = null
        try {
            files = JobFiles(workspaceRoot, job.id)
            val exitCode = runCodex(job, files)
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
        if (discord.isConfigured) notifyDiscord(job.id, status, files?.resultFile)
    }

    private suspend fun notifyDiscord(jobId: String, status: String, resultFile: Path?) {
        try {
            val result = readDiscordResult(resultFile)
            if (result == null || !discord.trySendJsonMessage(result)) {
                discord.sendMessage("Codex job `$jobId` $status. No valid Discord message was produced.")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.warn("Could not post the result of Codex job $jobId to Discord", error)
        }
    }

    private fun readDiscordResult(resultFile: Path?): JsonObject? {
        if (resultFile == null) return null
        return try {
            val bytes = Files.newInputStream(resultFile).use { it.readNBytes(MAX_RESULT_BYTES + 1) }
            if (bytes.size > MAX_RESULT_BYTES) return null
            Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private suspend fun runCodex(job: QueuedJob, files: JobFiles): Int {
        val payload = Json.Default.parseToJsonElement(job.payload) as JsonObject
        val prompt = (payload["prompt"] as? JsonPrimitive)
            ?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: job.payload
        val promptFile = files.createPromptFile()
        try {
            val taskPrompt = if (discord.isConfigured) "$prompt\n\n$DISCORD_OUTPUT_INSTRUCTIONS\n\n$GOOGLE_SHEETS_OUTPUT_INSTRUCTIONS" else prompt
            Files.writeString(promptFile, taskPrompt)
            val process = ProcessBuilder(
                codexExecutable, "--ask-for-approval", "never", "exec",
                "--model", job.options.model, "-c", "model_reasoning_effort=\"${job.options.reasoningEffort}\"",
                "--sandbox", "workspace-write", "-c", "sandbox_workspace_write.network_access=true", "--skip-git-repo-check", "-",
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

    private companion object {
        const val MAX_RESULT_BYTES = 256 * 1024
        val DISCORD_OUTPUT_INSTRUCTIONS = """
            Format the final response as a single raw Discord message JSON object using only "content" and/or "embeds".
            Use up to 2,000 characters for "content" and up to 10 rich embeds with 6,000 characters of combined embed text.
            Summarize the result, checks, and deliverable locations in the message. Return the JSON object by itself.
        """.trimIndent()
        val GOOGLE_SHEETS_OUTPUT_INSTRUCTIONS = """
            If the final response contains multiple results, summarize them in the Google Sheets. For more detailed instructions view the AGENTS.md file.
        """.trimIndent()
    }
}
