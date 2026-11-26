package app.dalkak.ui

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Step
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.StepRecord
import app.dalkak.engine.run.StepStatus
import app.dalkak.macroYamlHash
import app.dalkak.store.JsonRunStore
import app.dalkak.store.StoredMacro
import app.dalkak.ui.components.presentedSteps
import app.dalkak.ui.components.summary
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunPresentationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val start = Instant.parse("2026-11-26T00:00:00Z")

    @Test
    fun summaryUsesFailureReasonAndClampsDuration() {
        val failed = record("f", start, RunStatus.FAILED,
            steps = listOf(StepRecord("do[0]", "http.request", StepStatus.FAILED, 3, 100,
                errorMessage = "connection refused")))
        assertEquals("connection refused", failed.summary().failureReason)
        assertEquals(0, failed.summary().durationMillis)
        assertNull(record("s", start, RunStatus.SUCCESS, error = "stale").summary().failureReason)
    }

    @Test
    fun todayAndUnreviewedFailuresUseExactBoundariesAndRunIds() {
        val records = listOf(
            record("before", start.minusMillis(1), RunStatus.FAILED),
            record("read", start, RunStatus.FAILED),
            record("unread", start.plusSeconds(1), RunStatus.FAILED),
            record("success", start.plusSeconds(2), RunStatus.SUCCESS),
            record("after", start.plusSeconds(86_400), RunStatus.SUCCESS),
        )
        val runs = JsonRunStore(temporary.root)
        records.forEach { runs.save(it, null) }
        assertEquals(3, runs.countStartedBetween("demo", start, start.plusSeconds(86_400)))
        assertEquals(listOf("unread", "before"), runs.listUnreviewedFailures(setOf("demo"), setOf("read")).map { it.id })
    }

    @Test
    fun missingStepsAreShownOnlyForMatchingYamlAndCompleteTrace() {
        val macro = MacroDoc(MacroMetadata("demo", "Demo", "1.0.0"),
            steps = listOf(Step.Action("log", mapOf("message" to "first")),
                Step.Action("log", mapOf("message" to "second"))))
        val run = record("one", start, RunStatus.FAILED,
            steps = listOf(StepRecord("do[0]", "log", StepStatus.FAILED, 1, 1)))
        val current = StoredMacro("exact YAML including comments", macro)
        val hash = macroYamlHash(current.yaml)
        assertEquals(listOf(false, true), presentedSteps(run, current, hash).map { it.record == null })
        assertEquals(1, presentedSteps(run, current.copy(yaml = "old YAML with the same version"), hash).size)
        assertEquals(1, presentedSteps(run, current, null).size)
        assertEquals(1, presentedSteps(run.copy(droppedStepCount = 1), current, hash).size)
    }

    private fun record(
        id: String,
        whenAt: Instant,
        status: RunStatus,
        error: String? = null,
        steps: List<StepRecord> = emptyList(),
    ) = RunRecord(id, "demo", "1.0.0", "manual", whenAt, whenAt.minusSeconds(1),
        status, steps, dryRun = false, errorMessage = error)
}
