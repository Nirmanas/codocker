package nb.api

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.DefaultJson
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import nb.api.config.CodexConfig
import nb.api.data.requests.SubmitJobRequest
import nb.api.data.responses.*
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
    val codexConfig = CodexConfig(environment.config)
    val expectedTokenDigest = tokenDigest(expectedToken)
    val databasePath = Path.of(environment.config.property("jobs.databasePath").getString())
    val jobs = JobStore(databasePath, codexConfig.defaults)
    val workspaceRoot = environment.config.propertyOrNull("jobs.workspaceRoot")?.getString()?.let { Path.of(it) }
        ?: databasePath.toAbsolutePath().resolveSibling("job-workspaces")
    val codexExecutable = environment.config.propertyOrNull("jobs.codexExecutable")?.getString() ?: "codex"
    val loginManager = LoginManager(this, codexExecutable)
    install(ContentNegotiation) {
        json(Json(DefaultJson) {
            serializersModule = SerializersModule {
                contextual(SubmitJobRequest::class, SubmitJobRequest.Serializer(codexConfig.defaults))
            }
        })
    }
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

private suspend fun ApplicationCall.receiveJob(): SubmitJobRequest? {
    return try {
        receive<SubmitJobRequest>()
    } catch (error: BadRequestException) {
        val validationError = generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<SubmitJobRequest.ValidationError>().firstOrNull()
        respond(HttpStatusCode.BadRequest, ErrorResponse(validationError?.message ?: "Expected a JSON object"))
        null
    }
}

private fun Route.agentRoutes(jobs: JobStore, loginManager: LoginManager) {
    route("/codex/login") {
        get {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header(HttpHeaders.Location, "${call.request.path().trimEnd('/')}/status")
            val state = loginManager.login()
            val statusCode = if (state.active) HttpStatusCode.Accepted else HttpStatusCode.OK
            call.respond(statusCode, LoginResponse(state))
        }
        get("/status") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(LoginResponse(loginManager.currentState()))
        }
    }
    route("/agents/jobs") {
        post {
            val request = call.receiveJob() ?: return@post
            val jobId = jobs.enqueue(request.payload, request.options)
            call.response.header(HttpHeaders.Location, "${call.request.path().trimEnd('/')}/$jobId")
            call.respond(HttpStatusCode.Accepted, JobAcceptedResponse(jobId, request.options))
        }

        get("/options") {
            call.respond(JobOptionsResponse(jobs.defaults))
        }

        get {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(jobs.listOnce().map(::JobResponse))
        }

        delete("/{id}") {
            val jobId = call.pathParameters["id"]!!
            val statusCode = when {
                jobs.deleteOnce(jobId) -> HttpStatusCode.NoContent
                jobs.find(jobId)?.status == "running" -> HttpStatusCode.Conflict
                else -> HttpStatusCode.NotFound
            }
            call.respond(statusCode)
        }

        route("/daily") {
            post {
                val request = call.receiveJob() ?: return@post
                val schedule = jobs.enqueueDaily(request.payload, request.options)
                val jobsPath = call.request.path().trimEnd('/').substringBeforeLast('/')
                call.response.header(HttpHeaders.Location, "$jobsPath/${schedule.jobId}")
                call.respond(HttpStatusCode.Accepted, DailyJobAcceptedResponse(schedule, request.options))
            }

            get {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(jobs.listDaily().map(::DailyJobResponse))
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

            call.respond(JobResponse(job))
        }
    }
}
