package nb.api.jobs

import java.nio.file.Files
import java.nio.file.Path

internal class JobFiles(workspaceRoot: Path, jobId: String) {
    private val directory = workspaceRoot.resolve(jobId)
    val workspace: Path = directory.resolve("workspace")
    val resultFile: Path = directory.resolve("result.txt")
    val logFile: Path = directory.resolve("codex.log")

    init {
        Files.createDirectories(workspaceRoot)
        Files.createDirectory(directory)
        Files.createDirectory(workspace)
    }

    fun createPromptFile(): Path = Files.createTempFile(directory, "prompt-", ".txt")
}