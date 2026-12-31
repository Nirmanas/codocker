package nb.api.data.responses

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import nb.api.LoginState

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class LoginResponse(
    val status: String,
    val active: Boolean,
    val authorized: Boolean,
    val loginLink: String?,
    val output: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val exitCode: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val error: String? = null,
) {
    constructor(state: LoginState) : this(
        state.status, state.active, state.authorized, state.loginLink, state.output, state.exitCode, state.error,
    )
}
