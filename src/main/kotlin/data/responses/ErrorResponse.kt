package nb.api.data.responses

import kotlinx.serialization.Serializable

@Serializable
internal data class ErrorResponse(val error: String)
