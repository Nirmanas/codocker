package nb.api

import io.ktor.client.request.bearerAuth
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
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.isDirectory
import kotlin.test.*

class ServerTest {
    private val apiKey = "test-api-key"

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
                assertEquals(HttpStatusCode.NotFound, client.get("/api/agents/jobs/unknown") {
                    bearerAuth(apiKey)
                }.status)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun ApplicationTestBuilder.configureTestServer(database: Path) {
        environment {
            config = ApplicationConfig("application.yaml").mergeWith(
                MapApplicationConfig(
                    "jobs.databasePath" to database.toString(),
                    "jobs.codexExecutable" to database.resolveSibling("missing-codex").toString(),
                    "auth.apiKey" to apiKey,
                )
            )
        }
    }
}
