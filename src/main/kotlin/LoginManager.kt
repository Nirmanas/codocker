package nb.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal data class LoginStatus(
    val status: String = "idle",
    val active: Boolean = false,
    val authorized: Boolean = false,
    val loginLink: String? = null,
    val output: String = "",
    val exitCode: Int? = null,
    val error: String? = null,
)

internal class LoginManager(
    private val scope: CoroutineScope,
    private val codexExecutable: String,
) {
    private val lock = Any()
    private var state = LoginStatus()

    fun login(): LoginStatus = synchronized(lock) {
        if (state.active || state.authorized) return@synchronized state

        state = LoginStatus(status = "pending", active = true)
        scope.launch(Dispatchers.IO) {
            try {
                val exitCode = runLogin()
                synchronized(lock) {
                    state = state.copy(
                        status = if (exitCode == 0) "succeeded" else "failed",
                        active = false,
                        authorized = exitCode == 0,
                        exitCode = exitCode,
                        error = if (exitCode == 0) null else "Codex login exited with code $exitCode",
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

    fun getStatus(): LoginStatus = synchronized(lock) { state }

    private suspend fun runLogin(): Int = coroutineScope {
        val process = ProcessBuilder(codexExecutable, "login", "--device-auth")
            .redirectErrorStream(true)
            .apply { environment().remove("API_KEY") }
            .start()

        try {
            process.outputStream.close()
            val reader = launch(Dispatchers.IO) {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                    val buffer = CharArray(1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        appendOutput(String(buffer, 0, count))
                    }
                }
            }
            val exitCode = runInterruptible(Dispatchers.IO) { process.waitFor() }
            reader.join()
            exitCode
        } finally {
            // Stop the process before waiting for the output reader during cancellation.
            withContext(NonCancellable + Dispatchers.IO) {
                if (process.isAlive) {
                    process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                    process.destroyForcibly().waitFor()
                }
            }
        }
    }

    private fun appendOutput(chunk: String) = synchronized(lock) {
        val output = ANSI_ESCAPE.replace(state.output + chunk, "").takeLast(MAX_OUTPUT_LENGTH)
        state = state.copy(
            output = output,
            loginLink = LOGIN_URL.find(output)?.value?.trimEnd('.', ',', ')') ?: state.loginLink,
        )
    }

    private companion object {
        const val MAX_OUTPUT_LENGTH = 32_768
        val ANSI_ESCAPE = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")
        val LOGIN_URL = Regex("https?://[^\\s\\u001B]+")
    }
}
