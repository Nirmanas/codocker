package nb.api.jobs

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

internal data class Job(val id: String, val status: String, val createdAt: String)
internal data class QueuedJob(val id: String, val payload: String)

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

    fun claimNext(): QueuedJob? = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            UPDATE jobs SET status = 'running'
            WHERE id = (SELECT id FROM jobs WHERE status = 'queued' ORDER BY created_at, id LIMIT 1)
            RETURNING id, payload
            """.trimIndent()
        ).use { statement ->
            statement.executeQuery().use { rows ->
                if (rows.next()) QueuedJob(rows.getString("id"), rows.getString("payload")) else null
            }
        }
    }

    fun finish(id: String, status: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE jobs SET status = ? WHERE id = ? AND status = 'running'").use { statement ->
                statement.setString(1, status)
                statement.setString(2, id)
                statement.executeUpdate()
            }
        }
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
