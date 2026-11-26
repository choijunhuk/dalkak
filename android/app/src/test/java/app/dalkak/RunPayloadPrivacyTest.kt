package app.dalkak

import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.StepRecord
import app.dalkak.engine.run.StepStatus
import app.dalkak.store.RunRecordJson
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RunPayloadPrivacyTest {
    @Test
    fun httpLiteralsAreRemovedBeforeStorageAndClipboardEncoding() {
        val request = StepRecord(
            "do[0]", "http.request", StepStatus.SUCCESS, 1, 25,
            input = mapOf(
                "method" to "POST",
                "url" to "https://example.invalid/",
                "headers" to mapOf("Authorization" to "literal credential"),
                "body" to mapOf("token" to "literal payload"),
            ),
            output = mapOf("status" to 204, "body" to "", "headers" to emptyMap<String, Any?>()),
        )
        val log = StepRecord("do[1]", "log", StepStatus.SUCCESS, 1, 1, input = mapOf("message" to "***"))
        val record = RunRecord("run", "macro", "1.0.0", "manual", Instant.EPOCH, Instant.EPOCH, RunStatus.SUCCESS, listOf(request, log), false)

        val safe = record.withoutHttpRequestPayloads()
        val json = RunRecordJson.encode(safe)
        assertEquals(setOf("method", "url"), safe.steps.first().input.keys)
        assertEquals(request.output, safe.steps.first().output)
        assertEquals(log, safe.steps.last())
        assertFalse(json.contains("Authorization"))
        assertFalse(json.contains("literal credential"))
        assertFalse(json.contains("literal payload"))
    }
}
