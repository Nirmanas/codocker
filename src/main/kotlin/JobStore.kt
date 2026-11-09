package nb.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

internal data class Job(val id: String, val status: String, val createdAt: String)

internal class JobStore(databasePath: Path) {
    private val dataSource = SQLiteDataSource(SQLiteConfig().apply { setBusyTimeout(5_000) }).apply {
        url = "jdbc:sqlite:${databasePath.toAbsolutePath()}"
    }

    init {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS jobs (
                        id TEXT NOT NULL PRIMARY KEY,
                        payload TEXT NOT NULL,
                        status TEXT NOT NULL DEFAULT 'queued',
                        created_at TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }
    }

    suspend fun enqueue(payload: JsonObject): String = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        dataSource.connection.use { connection ->
            connection.prepareStatement("INSERT INTO jobs (id, payload, created_at) VALUES (?, ?, ?)").use { statement ->
                statement.setString(1, id)
                statement.setString(2, payload.toString())
                statement.setString(3, Instant.now().toString())
                statement.executeUpdate()
            }
        }
        id
    }

    suspend fun find(id: String): Job? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT id, status, created_at FROM jobs WHERE id = ?").use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { rows ->
                    if (rows.next()) Job(rows.getString("id"), rows.getString("status"), rows.getString("created_at"))
                    else null
                }
            }
        }
    }
}
