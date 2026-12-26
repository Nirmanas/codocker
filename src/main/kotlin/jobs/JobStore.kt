package nb.api.jobs

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

internal data class Job(val id: String, val status: String, val createdAt: String, val options: JobOptions)
internal data class QueuedJob(val id: String, val payload: String, val options: JobOptions)
internal data class DailyJobSchedule(val id: String, val jobId: String, val nextRunAt: Instant)
internal data class DailyJob(val id: String, val payload: JsonObject, val nextRunAt: Instant, val options: JobOptions)

internal class JobStore(databasePath: Path, val defaults: JobOptions, private val clock: Clock = Clock.systemUTC()) {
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
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS daily_jobs (
                        id TEXT NOT NULL PRIMARY KEY,
                        payload TEXT NOT NULL,
                        next_run_at_ms INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                for (table in listOf("jobs", "daily_jobs")) {
                    val columns = statement.executeQuery("PRAGMA table_info($table)").use { rows ->
                        buildSet { while (rows.next()) add(rows.getString("name")) }
                    }
                    val required = if (table == "jobs") listOf("schedule_id", "model", "reasoning_effort")
                        else listOf("model", "reasoning_effort")
                    for (column in required - columns) {
                        statement.executeUpdate("ALTER TABLE $table ADD COLUMN $column TEXT")
                    }
                    // Older queues and schedules had only server-wide settings.
                    connection.prepareStatement(
                        "UPDATE $table SET model = ?, reasoning_effort = ? WHERE model IS NULL"
                    ).use {
                        it.setString(1, defaults.model)
                        it.setString(2, defaults.reasoningEffort)
                        it.executeUpdate()
                    }
                }
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS daily_jobs_next_run ON daily_jobs (next_run_at_ms)")
            }
        }
    }

    suspend fun enqueue(payload: JsonObject, options: JobOptions = defaults): String = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.insertJob(payload.toString(), clock.instant(), options)
        }
    }

    suspend fun enqueueDaily(payload: JsonObject, options: JobOptions = defaults): DailyJobSchedule = withContext(Dispatchers.IO) {
        val scheduleId = UUID.randomUUID().toString()
        val serialized = payload.toString()
        val now = clock.instant()
        val nextRunAt = nextDayStart(now)
        transaction { connection ->
            connection.prepareStatement("INSERT INTO daily_jobs (id, payload, next_run_at_ms, model, reasoning_effort) VALUES (?, ?, ?, ?, ?)").use { statement ->
                statement.setString(1, scheduleId)
                statement.setString(2, serialized)
                statement.setLong(3, nextRunAt.toEpochMilli())
                statement.setString(4, options.model)
                statement.setString(5, options.reasoningEffort)
                statement.executeUpdate()
            }
            DailyJobSchedule(scheduleId, connection.insertJob(serialized, now, options, scheduleId), nextRunAt)
        }
    }

    suspend fun listOnce(): List<JsonObject> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT id, status, created_at, payload, model, reasoning_effort FROM jobs WHERE schedule_id IS NULL ORDER BY created_at DESC"
                ).use { rows ->
                    buildList {
                        while (rows.next()) add(buildJsonObject {
                            put("id", rows.getString("id"))
                            putOptions(rows.options())
                            put("status", rows.getString("status"))
                            put("createdAt", rows.getString("created_at"))
                            put("payload", Json.parseToJsonElement(rows.getString("payload")))
                        })
                    }
                }
            }
        }
    }

    suspend fun deleteOnce(id: String): Boolean = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM jobs WHERE id = ? AND schedule_id IS NULL AND status != 'running'").use {
                it.setString(1, id)
                it.executeUpdate() == 1
            }
        }
    }

    suspend fun listDaily(): List<DailyJob> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT id, payload, next_run_at_ms, model, reasoning_effort FROM daily_jobs ORDER BY next_run_at_ms, id").use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(DailyJob(
                                id = rows.getString("id"),
                                options = rows.options(),
                                payload = Json.parseToJsonElement(rows.getString("payload")).jsonObject,
                                nextRunAt = Instant.ofEpochMilli(rows.getLong("next_run_at_ms")),
                            ))
                        }
                    }
                }
            }
        }
    }

    suspend fun deleteDaily(scheduleId: String): Boolean = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM daily_jobs WHERE id = ?").use { statement ->
                statement.setString(1, scheduleId)
                statement.executeUpdate() == 1
            }
        }
    }

    fun enqueueDueDailyJobs() {
        val now = clock.instant()
        val nextDayMillis = nextDayStart(now).toEpochMilli()
        transaction { connection ->
            // Queue one run per due schedule and move it to the next local 8 hour.
            val payloads = connection.prepareStatement(
                """
                UPDATE daily_jobs
                SET next_run_at_ms = ?
                WHERE next_run_at_ms <= ?
                RETURNING id, payload, model, reasoning_effort
                """.trimIndent()
            ).use { statement ->
                statement.setLong(1, nextDayMillis)
                statement.setLong(2, now.toEpochMilli())
                statement.executeQuery().use { rows ->
                    buildList { while (rows.next()) add(rows.queuedJob()) }
                }
            }
            payloads.forEach { job -> connection.insertJob(job.payload, now, job.options, job.id) }
        }
    }

    private fun Connection.insertJob(payload: String, createdAt: Instant, options: JobOptions, scheduleId: String? = null): String {
        val id = UUID.randomUUID().toString()
        prepareStatement("INSERT INTO jobs (id, payload, created_at, schedule_id, model, reasoning_effort) VALUES (?, ?, ?, ?, ?, ?)").use { statement ->
            statement.setString(1, id)
            statement.setString(2, payload)
            statement.setString(3, createdAt.toString())
            statement.setString(4, scheduleId)
            statement.setString(5, options.model)
            statement.setString(6, options.reasoningEffort)
            statement.executeUpdate()
        }
        return id
    }

    private fun <T> transaction(action: (Connection) -> T): T = dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            action(connection).also { connection.commit() }
        } catch (error: Throwable) {
            try {
                connection.rollback()
            } catch (rollbackError: SQLException) {
                error.addSuppressed(rollbackError)
            }
            throw error
        }
    }

    private fun ResultSet.options() = JobOptions(getString("model"), getString("reasoning_effort"))

    private fun ResultSet.queuedJob() = QueuedJob(getString("id"), getString("payload"), options())

    fun claimNext(): QueuedJob? = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            UPDATE jobs SET status = 'running'
            WHERE id = (SELECT id FROM jobs WHERE status = 'queued' ORDER BY created_at, id LIMIT 1)
            RETURNING id, payload, model, reasoning_effort
            """.trimIndent()
        ).use { statement ->
            statement.executeQuery().use { rows ->
                if (rows.next()) rows.queuedJob() else null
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
            connection.prepareStatement("SELECT id, status, created_at, model, reasoning_effort FROM jobs WHERE id = ?").use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { rows ->
                    if (rows.next()) Job(rows.getString("id"), rows.getString("status"), rows.getString("created_at"), rows.options())
                    else null
                }
            }
        }
    }

    private companion object {
        val DAILY_JOB_ZONE: ZoneId = ZoneId.of("Europe/Vilnius")

        fun nextDayStart(now: Instant): Instant {
            val tomorrow = now.atZone(DAILY_JOB_ZONE).toLocalDate().plusDays(1)
            return tomorrow.atStartOfDay(DAILY_JOB_ZONE).withHour(8).toInstant()
        }
    }
}
