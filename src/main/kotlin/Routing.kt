package nb.api

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nb.api.jobs.JobOptions
import nb.api.jobs.putOptions
import nb.api.jobs.JobRunner
import nb.api.jobs.JobStore
import org.bouncycastle.util.Arrays.constantTimeAreEqual
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.SQLException

val apiVer = 1

fun Application.module() {
    val expectedToken = requireNotNull(
        environment.config.propertyOrNull("auth.apiKey")?.getString()?.takeIf { it.isNotBlank() }
    ) { "Set API_KEY before starting the server" }
    val model = requireNotNull(
        environment.config.propertyOrNull("codex.model")?.getString()?.takeIf { it.isNotBlank() }
    ) { "Set codex.model before starting the server" }
    val reasoningEffort = requireNotNull(
        environment.config.propertyOrNull("codex.model_reasoning_effort")?.getString()?.takeIf { it.isNotBlank() }
    ) { "Set codex.model_reasoning_effort before starting the server" }
    val expectedTokenDigest = tokenDigest(expectedToken)
    val databasePath = Path.of(environment.config.property("jobs.databasePath").getString())
    val jobs = JobStore(databasePath, JobOptions(model, reasoningEffort))
    val workspaceRoot = environment.config.propertyOrNull("jobs.workspaceRoot")?.getString()?.let { Path.of(it) }
        ?: databasePath.toAbsolutePath().resolveSibling("job-workspaces")
    val codexExecutable = environment.config.propertyOrNull("jobs.codexExecutable")?.getString() ?: "codex"
    val loginManager = LoginManager(this, codexExecutable)
    install(ContentNegotiation) { json() }
    install(Authentication) {
        bearer {
            realm = "agents"
            authenticate { credential ->
                if (constantTimeAreEqual(expectedTokenDigest, tokenDigest(credential.token))) {
                    UserIdPrincipal("api-client")
                } else {
                    null
                }
            }
        }
    }
    routing {
        route("/api") {
            get {
                call.respondText { "API v. $apiVer" }
            }
            authenticate {
                agentRoutes(jobs, loginManager)
            }
        }
    }
    launch(Dispatchers.IO) {
        JobRunner(jobs, workspaceRoot.toAbsolutePath(), codexExecutable, log).run()
    }
    launch(Dispatchers.IO) {
        while (isActive) {
            try {
                jobs.enqueueDueDailyJobs()
            } catch (error: SQLException) {
                log.error("Could not queue due daily jobs", error)
            }
            delay(300_000)
        }
    }
}

// Compare fixed-length digests even when the supplied token has a different length.
private fun tokenDigest(token: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(token.encodeToByteArray())

private suspend fun ApplicationCall.resolveOptions(jobs: JobStore, payload: JsonObject): JobOptions? {
    return try {
        jobs.defaults.resolve(payload)
    } catch (error: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", error.message) })
        null
    }
}

private fun Route.agentRoutes(jobs: JobStore, loginManager: LoginManager) {
    route("/codex/login") {
        get {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header(HttpHeaders.Location, "${call.request.path().trimEnd('/')}/status")
            val status = loginManager.login()
            call.respond(if (status.active) HttpStatusCode.Accepted else HttpStatusCode.OK, status.toJson())
        }
        get("/status") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(loginManager.getStatus().toJson())
        }
    }
    route("/agents/jobs") {
        post {
            val payload = call.receive<JsonObject>()
            val options = call.resolveOptions(jobs, payload) ?: return@post
            val id = jobs.enqueue(payload, options)
            call.response.header(HttpHeaders.Location, "${call.request.path().trimEnd('/')}/$id")
            call.respond(HttpStatusCode.Accepted, buildJsonObject {
                put("id", id)
                putOptions(options)
            })
        }

        get("/options") {
            call.respond(jobs.defaults.catalog())
        }

        get {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(JsonArray(jobs.listOnce()))
        }

        delete("/{id}") {
            val id = call.pathParameters["id"]!!
            val status = when {
                jobs.deleteOnce(id) -> HttpStatusCode.NoContent
                jobs.find(id)?.status == "running" -> HttpStatusCode.Conflict
                else -> HttpStatusCode.NotFound
            }
            call.respond(status)
        }

        route("/daily") {
            post {
                val payload = call.receive<JsonObject>()
                val options = call.resolveOptions(jobs, payload) ?: return@post
                val schedule = jobs.enqueueDaily(payload, options)
                val jobCollection = call.request.path().trimEnd('/').substringBeforeLast('/')
                call.response.header(HttpHeaders.Location, "$jobCollection/${schedule.jobId}")
                call.respond(HttpStatusCode.Accepted, buildJsonObject {
                    put("scheduleId", schedule.id)
                    put("jobId", schedule.jobId)
                    putOptions(options)
                    put("nextRunAt", schedule.nextRunAt.toString())
                })
            }

            get {
                val schedules = jobs.listDaily().map { schedule ->
                    buildJsonObject {
                        put("scheduleId", schedule.id)
                        put("payload", schedule.payload)
                        putOptions(schedule.options)
                        put("nextRunAt", schedule.nextRunAt.toString())
                    }
                }
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(JsonArray(schedules))
            }

            delete("/{scheduleId}") {
                val deleted = call.pathParameters["scheduleId"]?.let { jobs.deleteDaily(it) } == true
                call.respond(if (deleted) HttpStatusCode.NoContent else HttpStatusCode.NotFound)
            }
        }

        get("/{id}") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val job = call.pathParameters["id"]?.let { jobs.find(it) }
            if (job == null) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }

            call.respond(buildJsonObject {
                put("id", job.id)
                put("status", job.status)
                putOptions(job.options)
                put("createdAt", job.createdAt)
            })
        }
    }
}

private fun LoginStatus.toJson() = buildJsonObject {
    put("status", status)
    put("active", active)
    put("authorized", authorized)
    put("loginLink", loginLink)
    put("output", output)
    exitCode?.let { put("exitCode", it) }
    error?.let { put("error", it) }
}
