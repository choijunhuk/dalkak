package app.dalkak.store

import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.StepRecord
import app.dalkak.engine.run.StepStatus
import java.nio.file.Files
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunStoreTest {
    @Test
    fun fullRecordRoundTripsAndCopyIsValidJson() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val record = record("run-1", 1).copy(
                status = RunStatus.FAILED,
                errorMessage = "연결이 거부됐어요",
                droppedStepCount = 47,
                steps = listOf(
                    StepRecord(
                        path = "do[0]", typeId = "http.request", status = StepStatus.FAILED,
                        attempts = 3, elapsedMillis = 29,
                        input = mapOf(
                            "body" to mapOf("nested" to listOf(1L, 1.0, "… [7 entries dropped]", null)),
                            "userValue" to mapOf("__dalkak_number" to "long", "value" to "123"),
                            "otherValue" to mapOf("__dalkak_map" to mapOf("key" to "original")),
                        ),
                        output = mapOf("status" to 503, "… [4 entries dropped]" to 4),
                        errorMessage = "연결이 거부됐어요",
                        attemptErrors = listOf("첫 실패", "둘째 실패", "셋째 실패"),
                    ),
                ),
            )
            val store = JsonRunStore(root)
            store.save(record)
            root.resolve("sample/corrupt.json").writeText("{")
            assertEquals(record, store.list("sample").single())
            assertEquals(record, RunRecordJson.decode(RunRecordJson.encode(record)))
            val copy = JSONObject(RunRecordJson.forClipboard(record))
            assertEquals(47, copy.getInt("droppedStepCount"))
            assertEquals(3, copy.getJSONArray("steps").getJSONObject(0).getInt("attempts"))
            assertEquals("run-1", copy.getString("id"))
            assertEquals(1, copy.getJSONArray("steps").getJSONObject(0)
                .getJSONObject("input").getJSONObject("body").getJSONArray("nested").getInt(0))
            assertTrue(RunRecordJson.fields(record.steps[0].output).contains("503"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun retainsNewestTwoHundredPerMacro() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            repeat(201) { index -> store.save(record("run-$index", index)) }
            val all = store.list("sample")
            assertEquals(200, all.size)
            assertEquals("run-200", all.first().id)
            assertFalse(all.any { it.id == "run-0" })
            assertEquals(200, root.resolve("sample").listFiles { file -> file.extension == "json" }?.size)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun record(id: String, second: Int) = RunRecord(
        id = id, macroId = "sample", macroVersion = "1.0.0", triggerType = "manual",
        startedAt = Instant.ofEpochSecond(second.toLong()),
        endedAt = Instant.ofEpochSecond(second.toLong(), 1_000_000),
        status = RunStatus.SUCCESS, steps = emptyList(), dryRun = false,
    )
}
