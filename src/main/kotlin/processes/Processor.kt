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

    private suspend fun run(process: ProcessBuilder): Int = coroutineScope {
        val start = process.start()
        try {
            start.outputStream.close()
            val reader = launch {
                start.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                    val buffer = CharArray(1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        val chunk = String(buffer, 0, count)
                        currentState.update { it.copy(chunk) }
                    }
                }
            }
            val exitCode = runInterruptible { start.waitFor() }
            reader.join()
            exitCode
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (start.isAlive) {
                    start.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                    start.destroyForcibly().waitFor()
                }
            }
        }
    }
}
