package nb.api.data

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nb.api.data.requests.SubmitJobRequest
import nb.api.jobs.JobOptions
import kotlin.test.Test
import kotlin.test.assertEquals

class SubmitJobRequestTest {
    @Test
    fun `omitted options use independent defaults`() {
        val configured = JobOptions("gpt-6-luna", "low")
        assertEquals(configured, SubmitJobRequest(buildJsonObject {}, configured).options)
        assertEquals(JobOptions("gpt-6-sol", "low"), SubmitJobRequest(buildJsonObject { put("model", "gpt-6-sol") }, configured).options)
        assertEquals(JobOptions("gpt-6-luna", "high"), SubmitJobRequest(buildJsonObject { put("reasoningEffort", "high") }, configured).options)
    }
}
