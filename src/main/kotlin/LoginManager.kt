package nb.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import nb.api.processes.Clone
import nb.api.processes.Processor

internal data class LoginState(
    val status: String = "idle",
    val active: Boolean = false,
    val authorized: Boolean = false,
    val loginLink: String? = null,
    val output: String = "",
    val exitCode: Int? = null,
    val error: String? = null,
) : Clone<LoginState> {
    override fun copy(item: String): LoginState {
        val updatedOutput = ANSI_ESCAPE.replace(output + item, "").takeLast(MAX_OUTPUT_LENGTH)
        return copy(
            output = updatedOutput,
            loginLink = LOGIN_URL.find(updatedOutput)?.value?.trimEnd('.', ',', ')') ?: loginLink,
        )
    }

    private companion object {
        const val MAX_OUTPUT_LENGTH = 32_768
        val ANSI_ESCAPE = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")
        val LOGIN_URL = Regex("https?://[^\\s\\u001B]+")
    }
}

internal class LoginManager(
    private val scope: CoroutineScope,
    private val codexExecutable: String,
) {
    private val lock = Any()
    private val processor = Processor(LoginState())
    private var state: LoginState
        get() = processor.state
        set(value) { processor.state = value }

    fun login(): LoginState = synchronized(lock) {
        if (state.active || state.authorized) return@synchronized state

        state = LoginState(status = "pending", active = true)
        scope.launch(Dispatchers.IO) {
            try {
                val exitCode = runLogin()
                synchronized(lock) {
                    state = state.copy(
                        status = if (exitCode == 0) "succeeded" else "failed",
                        active = false,
                        authorized = exitCode == 0,
                        exitCode = exitCode,
                        error = when (exitCode) {
                            0 -> null
                            null -> "Codex login timed out after $LOGIN_TIMEOUT_MINUTES minutes"
                            else -> "Codex login exited with code $exitCode"
                        },
                    )
                }
            } catch (error: CancellationException) {
                synchronized(lock) { state = state.copy(status = "cancelled", active = false) }
                throw error
            } catch (error: Exception) {
                synchronized(lock) {
                    state = state.copy(status = "failed", active = false, error = error.message ?: "Could not run Codex login")
                }
            }
        }
        state
    }

    fun currentState(): LoginState = synchronized(lock) { state }

    private suspend fun runLogin(): Int? = processor.processStatus(
        ProcessBuilder(codexExecutable, "login", "--device-auth")
            .redirectErrorStream(true)
            .apply {
                environment().remove("API_KEY")
                environment().remove("DISCORD_BOT_TOKEN")
            },
        LOGIN_TIMEOUT_MINUTES,
    )

    private companion object {
        const val LOGIN_TIMEOUT_MINUTES = 15
    }
}
