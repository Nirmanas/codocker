package nb.api.libs

import io.ktor.http.URLBuilder
import io.ktor.http.appendPathSegments
import io.ktor.http.encodedPath

internal const val API_PATH = "/api"
internal const val LOGIN_PATH = "$API_PATH/codex/login"
internal const val LOGIN_STATUS_PATH = "$LOGIN_PATH/status"
internal const val JOBS_PATH = "$API_PATH/agents/jobs"

internal fun jobPath(jobId: String): String =
    URLBuilder(JOBS_PATH).appendPathSegments(jobId, encodeSlash = true).encodedPath
