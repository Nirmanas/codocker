package nb.api.processes

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

interface Clone<T> {
    fun copy(item: String): T
}

class Processor<T : Clone<T>>(state: T) {
    private val currentState = MutableStateFlow(state)
    var state: T
        get() = currentState.value
        set(value) { currentState.value = value }

    suspend fun processStatus(process: ProcessBuilder, timeoutMinutes: Int): Int? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(timeoutMinutes * 60_000L) {
            run(process)
        }
    }

    private suspend fun run(processBuilder: ProcessBuilder): Int = coroutineScope {
        val process = processBuilder.start()
        try {
            process.outputStream.close()
            val outputReader = launch {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                    val buffer = CharArray(1024)
                    while (true) {
                        val charsRead = input.read(buffer)
                        if (charsRead == -1) break
                        val chunk = String(buffer, 0, charsRead)
                        currentState.update { it.copy(chunk) }
                    }
                }
            }
            val exitCode = runInterruptible { process.waitFor() }
            outputReader.join()
            exitCode
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (process.isAlive) {
                    process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                    process.destroyForcibly().waitFor()
                }
            }
        }
    }
}
