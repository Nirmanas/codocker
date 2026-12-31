package nb.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.config.mergeWith
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import nb.api.jobs.JobOptions
import nb.api.jobs.JobStore
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.io.path.createTempDirectory
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.test.*

class ServerTest {
    private val apiKey = "test-api-key"

    @Test
    fun `submission uses configured defaults without changing the original payload`() {
        val directory = createTempDirectory()
        try {
            testApplication {
                configureTestServer(directory.resolve("jobs.db"), JobOptions("gpt-6-luna", "low"))
                val root = "/api/agents/jobs"
                val payload = """{"metadata":{"tags":["custom"]},"reasoningEffort":"high"}"""
                for ((endpoint, body) in listOf(root to payload, "$root/daily" to "{}")) {
                    val response = client.post(endpoint) {
                        bearerAuth(apiKey)
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(HttpStatusCode.Accepted, response.status)
                    val result = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                    assertEquals("gpt-6-luna", result.getValue("model").jsonPrimitive.content)
                    assertEquals(if (endpoint == root) "high" else "low", result.getValue("reasoningEffort").jsonPrimitive.content)
                    val list = client.get(endpoint) { bearerAuth(apiKey) }
                    val entry = Json.parseToJsonElement(list.bodyAsText()).jsonArray.single().jsonObject
                    assertEquals(Json.parseToJsonElement(body), entry["payload"])
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `idle login includes a null link and omits unavailable exit details`() {
        val directory = createTempDirectory()
        try {
            testApplication {
                configureTestServer(directory.resolve("jobs.db"))
                val login = client.get("/api/codex/login/status") { bearerAuth(apiKey) }
                assertEquals(
                    Json.parseToJsonElement("""{"status":"idle","active":false,"authorized":false,"loginLink":null,"output":""}"""),
                    Json.parseToJsonElement(login.bodyAsText()),
                )

                val loginResponse = client.get("/api/codex/login") { bearerAuth(apiKey) }
                assertEquals("/api/codex/login/status", loginResponse.headers[HttpHeaders.Location])
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `options are authenticated and validated before storing either kind of job`() {
        val directory = createTempDirectory()
        try {
            testApplication {
                configureTestServer(directory.resolve("jobs.db"))
                val root = "/api/agents/jobs"
                assertEquals(HttpStatusCode.Unauthorized, client.get("$root/options").status)
                val catalog = client.get("$root/options") { bearerAuth(apiKey) }
                val options = Json.parseToJsonElement(catalog.bodyAsText()).jsonObject
                val luna = options.getValue("models").jsonArray.single {
                    it.jsonObject["model"]?.jsonPrimitive?.content == "gpt-6-luna"
                }
                assertTrue(luna.jsonObject.getValue("reasoningEfforts").jsonArray.any { it.jsonPrimitive.content == "high" })
                for (endpoint in listOf(root, "$root/daily")) {
                    for (invalid in listOf(
                        """{"model":"unknown"}""", """{"model":42}""", """{"reasoningEffort":null}""",
                        """{"reasoningEffort":"invalid"}""", """{"model":"gpt-6-luna","reasoningEffort":"ultra"}"""
                    )) {
                        val response = client.post(endpoint) {
                            bearerAuth(apiKey)
                            contentType(ContentType.Application.Json)
                            setBody(invalid)
                        }
                        assertEquals(HttpStatusCode.BadRequest, response.status)
                        val message = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("error")
                        assertTrue(message.jsonPrimitive.content.contains("model", ignoreCase = true) ||
                            message.jsonPrimitive.content.contains("reasoningEffort"))
                    }
                    val accepted = client.post(endpoint) {
                        bearerAuth(apiKey)
                        contentType(ContentType.Application.Json)
                        setBody("""{"prompt":"test","model":"gpt-6-luna","reasoningEffort":"high"}""")
                    }
                    assertEquals(HttpStatusCode.Accepted, accepted.status)
                    val listed = client.get(endpoint) { bearerAuth(apiKey) }
                    val detail = client.get(assertNotNull(accepted.headers[HttpHeaders.Location])) { bearerAuth(apiKey) }
                    assertFalse("payload" in Json.parseToJsonElement(detail.bodyAsText()).jsonObject)
                    for (item in listOf(
                        Json.parseToJsonElement(accepted.bodyAsText()),
                        Json.parseToJsonElement(listed.bodyAsText()).jsonArray.single(),
                        Json.parseToJsonElement(detail.bodyAsText())
                    )) {
                        assertEquals("gpt-6-luna", item.jsonObject.getValue("model").jsonPrimitive.content)
                        assertEquals("high", item.jsonObject.getValue("reasoningEffort").jsonPrimitive.content)
                    }
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `daily endpoint schedules an immediate job and returns its status URL`() {
        val directory = createTempDirectory()
        try {
            testApplication {
                configureTestServer(directory.resolve("jobs.db"))
                val endpoint = "/api/agents/jobs/daily"
                assertEquals(HttpStatusCode.Unauthorized, client.post(endpoint).status)
                val invalid = client.post(endpoint) {
                    bearerAuth(apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("[]")
                }
                assertEquals(HttpStatusCode.BadRequest, invalid.status)

                val accepted = client.post(endpoint) {
                    bearerAuth(apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"prompt":"Review the daily build"}""")
                }
                assertEquals(HttpStatusCode.Accepted, accepted.status)
                val schedule = Json.parseToJsonElement(accepted.bodyAsText()).jsonObject
                assertTrue(schedule.getValue("scheduleId").jsonPrimitive.content.isNotBlank())
                val jobId = schedule.getValue("jobId").jsonPrimitive.content
                val jobUrl = assertNotNull(accepted.headers[HttpHeaders.Location])
                assertEquals("/api/agents/jobs/$jobId", jobUrl)

                val response = client.get(jobUrl) { bearerAuth(apiKey) }
                assertEquals(HttpStatusCode.OK, response.status)
                val job = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals("gpt-6.2-sol", job.getValue("model").jsonPrimitive.content)
                assertEquals("medium", job.getValue("reasoningEffort").jsonPrimitive.content)
                val createdAt = Instant.parse(job.getValue("createdAt").jsonPrimitive.content)
                val nextRunAt = Instant.parse(schedule.getValue("nextRunAt").jsonPrimitive.content)
                val zone = ZoneId.of("Europe/Vilnius")
                val expected = createdAt.atZone(zone).toLocalDate().plusDays(1).atTime(8, 0).atZone(zone).toInstant()
                assertEquals(expected, nextRunAt)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `daily schedules can be listed and deleted with authentication`() {
        val directory = createTempDirectory()
        try {
            testApplication {
                configureTestServer(directory.resolve("jobs.db"))
                val endpoint = "/api/agents/jobs/daily"
                assertEquals(HttpStatusCode.Unauthorized, client.get(endpoint).status)

                val payload = buildJsonObject { put("prompt", "Review the daily build") }
                val accepted = client.post(endpoint) {
                    bearerAuth(apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(payload.toString())
                }
                assertEquals(HttpStatusCode.Accepted, accepted.status)
                val schedule = Json.parseToJsonElement(accepted.bodyAsText()).jsonObject
                val scheduleUrl = "$endpoint/${schedule.getValue("scheduleId").jsonPrimitive.content}"
                val jobUrl = assertNotNull(accepted.headers[HttpHeaders.Location])

                val listed = client.get(endpoint) { bearerAuth(apiKey) }
                assertEquals(HttpStatusCode.OK, listed.status)
                val entry = Json.parseToJsonElement(listed.bodyAsText()).jsonArray.single().jsonObject
                assertEquals(schedule["scheduleId"], entry["scheduleId"])
                assertEquals(schedule["nextRunAt"], entry["nextRunAt"])
                assertEquals(payload, entry["payload"])

                assertEquals(HttpStatusCode.Unauthorized, client.delete(scheduleUrl).status)
                assertEquals(HttpStatusCode.NoContent, client.delete(scheduleUrl) { bearerAuth(apiKey) }.status)
                assertEquals(HttpStatusCode.NotFound, client.delete(scheduleUrl) { bearerAuth(apiKey) }.status)
                val remaining = client.get(endpoint) { bearerAuth(apiKey) }
                assertEquals(HttpStatusCode.OK, remaining.status)
                assertTrue(Json.parseToJsonElement(remaining.bodyAsText()).jsonArray.isEmpty())
                assertEquals(HttpStatusCode.OK, client.get(jobUrl) { bearerAuth(apiKey) }.status)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `server runs an overdue daily job when it starts`() {
        val directory = createTempDirectory()
        val database = directory.resolve("jobs.db")
        try {
            val previousServer = JobStore(database, JobOptions("gpt-6.2-sol", "medium"), Clock.offset(Clock.systemUTC(), Duration.ofDays(-3)))
            val firstJobId = runBlocking {
                val schedule = previousServer.enqueueDaily(buildJsonObject { put("prompt", "Review the daily build") })
                assertEquals(schedule.jobId, previousServer.claimNext()?.id)
                previousServer.finish(schedule.jobId, "succeeded")
                schedule.jobId
            }

            testApplication {
                configureTestServer(database)
                startApplication()
                val workspaces = directory.resolve("job-workspaces")
                var catchUpJob: Path? = null
                withTimeout(10_000) {
                    while (catchUpJob == null) {
                        if (workspaces.isDirectory()) catchUpJob = workspaces.listDirectoryEntries().singleOrNull()
                        if (catchUpJob == null) delay(50)
                    }
                }
                val catchUpId = assertNotNull(catchUpJob).fileName.toString()
                assertNotEquals(firstJobId, catchUpId)
                val response = client.get("/api/agents/jobs/$catchUpId") { bearerAuth(apiKey) }
                assertEquals(HttpStatusCode.OK, response.status)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }


    @Test
    fun `job failure can be polled after restart`() {
        val directory = createTempDirectory()
        val database = directory.resolve("jobs.db")
        lateinit var jobUrl: String
        lateinit var jobId: String

        try {
            testApplication {
                configureTestServer(database)
                assertEquals(HttpStatusCode.OK, client.get("/api").status)

                val unauthorized = client.post("/api/agents/jobs")
                assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
                assertTrue(unauthorized.headers[HttpHeaders.WWWAuthenticate]?.startsWith("Bearer ") == true)
                assertEquals(HttpStatusCode.Unauthorized, client.post("/api/agents/jobs") {
                    bearerAuth("test-api-keZ")
                }.status)

                val invalid = client.post("/api/agents/jobs") {
                    bearerAuth(apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("{")
                }
                assertEquals(HttpStatusCode.BadRequest, invalid.status)

                val accepted = client.post("/api/agents/jobs") {
                    bearerAuth(apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"prompt":"Review the build"}""")
                }
                assertEquals(HttpStatusCode.Accepted, accepted.status)
                val body = Json.parseToJsonElement(accepted.bodyAsText()).jsonObject
                jobId = assertNotNull(body["id"]).jsonPrimitive.content
                jobUrl = assertNotNull(accepted.headers[HttpHeaders.Location])
                assertEquals("/api/agents/jobs/$jobId", jobUrl)

                withTimeout(10_000) {
                    while (true) {
                        val response = client.get(jobUrl) { bearerAuth(apiKey) }
                        assertEquals(HttpStatusCode.OK, response.status)
                        val job = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                        if (job["status"]?.jsonPrimitive?.content == "failed") break
                        delay(50)
                    }
                }
                assertTrue(directory.resolve("job-workspaces").resolve(jobId).resolve("workspace").isDirectory())
            }

            testApplication {
                configureTestServer(database)
                assertEquals(HttpStatusCode.Unauthorized, client.get(jobUrl).status)
                assertEquals(HttpStatusCode.Unauthorized, client.get(jobUrl) {
                    bearerAuth("wrong-token")
                }.status)
                val response = client.get(jobUrl) { bearerAuth(apiKey) }
                assertEquals(HttpStatusCode.OK, response.status)
                val job = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(jobId, job["id"]?.jsonPrimitive?.content)
                assertEquals("failed", job["status"]?.jsonPrimitive?.content)
                assertNotNull(job["createdAt"]?.jsonPrimitive?.content)
                val collection = "/api/agents/jobs"
                assertEquals(HttpStatusCode.Unauthorized, client.get(collection).status)
                val list = client.get(collection) { bearerAuth(apiKey) }
                assertEquals(jobId, Json.parseToJsonElement(list.bodyAsText()).jsonArray.single().jsonObject["id"]?.jsonPrimitive?.content)
                assertEquals(HttpStatusCode.Unauthorized, client.delete(jobUrl).status)
                assertEquals(HttpStatusCode.NoContent, client.delete(jobUrl) { bearerAuth(apiKey) }.status)
                assertEquals(HttpStatusCode.NotFound, client.get(jobUrl) { bearerAuth(apiKey) }.status)
                assertEquals(HttpStatusCode.NotFound, client.get("/api/agents/jobs/unknown") {
                    bearerAuth(apiKey)
                }.status)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun ApplicationTestBuilder.configureTestServer(
        database: Path,
        defaults: JobOptions = JobOptions("gpt-6.2-sol", "medium"),
    ) {
        environment {
            config = ApplicationConfig("application.yaml").mergeWith(
                MapApplicationConfig(
                    "jobs.databasePath" to database.toString(),
                    "jobs.codexExecutable" to database.resolveSibling("missing-codex").toString(),
                    "auth.apiKey" to apiKey,
                    "codex.model" to defaults.model,
                    "codex.model_reasoning_effort" to defaults.reasoningEffort,
                )
            )
        }
    }
}
