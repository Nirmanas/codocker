package nb.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nb.api.jobs.JobOptions
import nb.api.jobs.JobStore
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DailyJobStoreTest {
    private val defaults = JobOptions("gpt-6.2-sol", "medium")

    @Test
    fun `omitted options use independent defaults`() {
        val configured = JobOptions("gpt-6-luna", "low")
        assertEquals(configured, configured.resolve(buildJsonObject {}))
        assertEquals(JobOptions("gpt-6-sol", "low"), configured.resolve(buildJsonObject { put("model", "gpt-6-sol") }))
        assertEquals(JobOptions("gpt-6-luna", "high"), configured.resolve(buildJsonObject { put("reasoningEffort", "high") }))
    }

    @Test
    fun `existing jobs survive migration and running jobs cannot be removed`() = runBlocking {
        val directory = createTempDirectory()
        try {
            val database = directory.resolve("jobs.db")
            DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate("CREATE TABLE jobs (id TEXT PRIMARY KEY, payload TEXT, status TEXT DEFAULT 'queued', created_at TEXT)")
                    statement.executeUpdate("INSERT INTO jobs VALUES ('legacy', '{}', 'queued', '2026-01-01T10:00:00Z')")
                }
            }
            val jobs = JobStore(database, defaults)
            assertEquals(1, jobs.listOnce().size)
            assertEquals(defaults, jobs.find("legacy")?.options)
            assertEquals("legacy", jobs.claimNext()?.id)
            assertEquals(false, jobs.deleteOnce("legacy"))
            jobs.finish("legacy", "succeeded")
            assertTrue(jobs.deleteOnce("legacy"))
            assertTrue(jobs.deleteOnce(jobs.enqueue(buildJsonObject {})))
            assertTrue(JobStore(database, defaults).listOnce().isEmpty())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a legacy run waits until due and advanced across daylight saving time`() = runBlocking {
        val directory = createTempDirectory()
        try {
            val database = directory.resolve("jobs.db")
            val createdAt = Instant.parse("2026-03-28T18:00:00Z")
            val jobs = JobStore(database, defaults, Clock.fixed(createdAt, ZoneOffset.UTC))
            val schedule = jobs.enqueueDaily(buildJsonObject { put("prompt", "Legacy daily job") })
            assertEquals(schedule.jobId, jobs.claimNext()?.id)
            jobs.finish(schedule.jobId, "succeeded")

            DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
                connection.prepareStatement("UPDATE daily_jobs SET next_run_at_ms = ? WHERE id = ?").use { statement ->
                    statement.setLong(1, Instant.parse("2026-03-29T18:00:00Z").toEpochMilli())
                    statement.setString(2, schedule.id)
                    statement.executeUpdate()
                }
            }

            val morning = Instant.parse("2026-03-29T05:00:00Z")
            assertEquals(morning, schedule.nextRunAt)
            jobs.enqueueDueDailyJobs()
            assertNull(jobs.claimNext())
            val restarted = JobStore(database, defaults, Clock.fixed(Instant.parse("2026-03-29T18:00:00Z"), ZoneOffset.UTC))
            repeat(2) { restarted.enqueueDueDailyJobs() }
            assertNotNull(restarted.claimNext())
            assertNull(restarted.claimNext())
            assertEquals(Instant.parse("2026-03-30T05:00:00Z"), restarted.listDaily().single().nextRunAt)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `deleting a schedule stops its future runs after reopening the database`() = runBlocking {
        val directory = createTempDirectory()
        try {
            val database = directory.resolve("jobs.db")
            val createdAt = Instant.parse("2026-01-01T10:00:00Z")
            val jobs = JobStore(database, defaults, Clock.fixed(createdAt, ZoneOffset.UTC))
            val deleted = jobs.enqueueDaily(buildJsonObject { put("prompt", "Deleted daily job") })
            val otherPayload = buildJsonObject { put("prompt", "Other daily job") }
            val kept = jobs.enqueueDaily(otherPayload)
            assertTrue(jobs.deleteDaily(deleted.id))

            val restarted = JobStore(database, defaults, Clock.fixed(deleted.nextRunAt, ZoneOffset.UTC))
            assertEquals(kept.id, restarted.listDaily().single().id)
            val originalRuns = List(2) { assertNotNull(restarted.claimNext()) }
            assertEquals(setOf(deleted.jobId, kept.jobId), originalRuns.map { it.id }.toSet())

            restarted.enqueueDueDailyJobs()
            assertTrue(restarted.listOnce().isEmpty())
            assertEquals(otherPayload.toString(), assertNotNull(restarted.claimNext()).payload)
            assertNull(restarted.claimNext())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `queues one run per due schedule across restarts and concurrent checks`() = runBlocking {
        val directory = createTempDirectory()
        try {
            val database = directory.resolve("jobs.db")
            val createdAt = Instant.parse("2026-01-31T21:59:00Z")
            fun storeAt(time: Instant) = JobStore(database, defaults, Clock.fixed(time, ZoneOffset.UTC))

            val jobs = storeAt(createdAt)
            val payload = buildJsonObject { put("prompt", "Review the daily build") }
            val options = JobOptions("gpt-6-luna", "high")
            val schedule = jobs.enqueueDaily(payload, options)
            val first = assertNotNull(jobs.claimNext())
            assertEquals(schedule.jobId, first.id)
            assertEquals(payload.toString(), first.payload)
            jobs.finish(first.id, "succeeded")
            assertEquals(Instant.parse("2026-02-01T06:00:00Z"), schedule.nextRunAt)

            val early = storeAt(schedule.nextRunAt.minusMillis(1))
            early.enqueueDueDailyJobs()
            assertNull(early.claimNext())

            val restartedAt = Instant.parse("2026-02-03T05:00:00Z")
            val restarted = storeAt(restartedAt)
            val secondInstance = storeAt(restartedAt)
            listOf(restarted, secondInstance).map { instance ->
                async(Dispatchers.IO) { instance.enqueueDueDailyJobs() }
            }.awaitAll()
            val catchUp = assertNotNull(restarted.claimNext())
            assertEquals(options, catchUp.options)
            assertEquals(first.payload, catchUp.payload)
            assertNotEquals(first.id, catchUp.id)
            assertNull(restarted.claimNext())
            restarted.finish(catchUp.id, "succeeded")

            val nextMorning = Instant.parse("2026-02-04T06:00:00Z")
            assertEquals(nextMorning, restarted.listDaily().single().nextRunAt)
            val nextSlot = storeAt(nextMorning)
            repeat(2) { nextSlot.enqueueDueDailyJobs() }
            val next = assertNotNull(nextSlot.claimNext())
            assertEquals(options, next.options)
            assertEquals(first.payload, next.payload)
            assertNotEquals(catchUp.id, next.id)
            assertNull(nextSlot.claimNext())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
