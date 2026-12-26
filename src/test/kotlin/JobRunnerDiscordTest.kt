package nb.api

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import nb.api.jobs.JobRunner
import nb.api.jobs.JobOptions
import nb.api.jobs.JobStore
import nb.api.services.DiscordService
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

class JobRunnerDiscordTest {
    @Test
    fun `posts Codex content and embeds after a job succeeds`() {
        val output = """{"content":"Finished âœ“","embeds":[{"title":"Build details","url":"https://example.com/builds/42"}]}"""
        withWorker(output, exitCode = 0) { jobs, requests ->
            val id = jobs.enqueue(buildJsonObject { put("prompt", "test") }, JobOptions("gpt-6-luna", "high"))
            val request = requests.receive()
            assertEquals("/api/v10/channels/123456789012345678/messages", request.path)
            assertEquals("Bot test-token", request.authorization)
            assertEquals("application/json", request.contentType)
            assertEquals("succeeded", jobs.find(id)?.status)
            val args = request.arguments
            assertEquals("gpt-6-luna", args.substringAfter("--model ").substringBefore(" "))
            kotlin.test.assertTrue(args.replace("\"", "").contains("model_reasoning_effort=high"))

            val body = parseJson(request.body)
            val result = parseJson(output)
            assertEquals(result["content"], body["content"])
            assertEquals(result["embeds"], body["embeds"])
            assertEquals(parseJson("""{"parse":[]}"""), body["allowed_mentions"])
        }
    }

    @Test
    fun `posts only a short status for unusable output`() {
        val invalidResults = listOf(
            "Unstructured Codex output",
            """{"content":"${"x".repeat(2_001)}"}""",
            """{"content":"Codex result","attachments":[{"id":0,"filename":"result.txt"}]}""",
        )
        for (output in invalidResults) {
            withWorker(output, exitCode = 2) { jobs, requests ->
                val id = jobs.enqueue(buildJsonObject { put("prompt", "test") })
                val request = requests.receive()
                assertEquals("failed", jobs.find(id)?.status)
                assertEquals("application/json", request.contentType)
                val body = parseJson(request.body)
                assertEquals(setOf("content", "allowed_mentions"), body.keys)
                assertEquals(
                    "Codex job `$id` failed. No valid Discord message was produced.",
                    body.getValue("content").jsonPrimitive.content,
                )
            }
        }
    }

    @Test
    fun `keeps processing jobs after Discord rejects delivery`() {
        val output = """{"content":"Could not complete the task."}"""
        withWorker(output, exitCode = 2, responseStatus = 403) { jobs, requests ->
            repeat(2) {
                val id = jobs.enqueue(buildJsonObject { put("prompt", "test") })
                val request = requests.receive()
                assertEquals("failed", jobs.find(id)?.status)
                assertEquals(parseJson(output)["content"], parseJson(request.body)["content"])
            }
        }
    }

    private fun withWorker(
        output: String,
        exitCode: Int,
        responseStatus: Int = 200,
        test: suspend (JobStore, Channel<Request>) -> Unit,
    ) = runBlocking {
        val directory = createTempDirectory()
        val requests = Channel<Request>(Channel.UNLIMITED)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/") { exchange ->
                exchange.use {
                    requests.trySend(Request(
                        exchange.requestURI.path,
                        exchange.requestHeaders.getFirst("Authorization"),
                        exchange.requestHeaders.getFirst("Content-Type"),
                        exchange.requestBody.readAllBytes().decodeToString(),
                        java.nio.file.Files.readString(directory.resolve("arguments.txt")),
                    )).getOrThrow()
                    exchange.sendResponseHeaders(responseStatus, -1)
                }
            }
            server.start()
            val jobs = JobStore(directory.resolve("jobs.db"), JobOptions("test-model", "low"))
            val runner = JobRunner(
                jobs,
                directory.resolve("jobs"),
                writeFakeCodex(directory, output, exitCode).toString(),
                LoggerFactory.getLogger(JobRunner::class.java),
                DiscordService("123456789012345678", "test-token", "http://127.0.0.1:${server.address.port}/api/v10"),
            )
            val worker = launch(Dispatchers.IO) { runner.run() }
            try {
                withTimeout(10_000) { test(jobs, requests) }
            } finally {
                worker.cancelAndJoin()
            }
        } finally {
            server.stop(0)
            directory.toFile().deleteRecursively()
        }
        Unit
    }

    private fun writeFakeCodex(directory: Path, output: String, exitCode: Int): Path {
        directory.resolve("output.txt").writeText(output)
        if (System.getProperty("os.name").startsWith("Windows")) {
            return directory.resolve("codex.cmd").apply {
                writeText("@echo %* > \"%~dp0arguments.txt\"\r\n@findstr /c:\"single raw Discord message JSON object\" >nul || exit /b 3\r\n@type \"%~dp0output.txt\"\r\n@exit /b $exitCode\r\n")
            }
        }
        return directory.resolve("codex").apply {
            writeText("#!/bin/sh\necho \"\$@\" > \"\$(dirname \"\$0\")/arguments.txt\"\ngrep -Fq 'single raw Discord message JSON object' || exit 3\ncat \"\$(dirname \"\$0\")/output.txt\"\nexit $exitCode\n")
            check(toFile().setExecutable(true))
        }
    }

    private fun parseJson(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private data class Request(val path: String, val authorization: String?, val contentType: String, val body: String, val arguments: String)
}
