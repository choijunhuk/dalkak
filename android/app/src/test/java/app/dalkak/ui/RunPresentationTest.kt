package app.dalkak.ui

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Step
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.StepRecord
import app.dalkak.engine.run.StepStatus
import app.dalkak.ui.components.presentedSteps
import app.dalkak.ui.components.runsToday
import app.dalkak.ui.components.summary
import app.dalkak.ui.components.unseenFailures
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunPresentationTest {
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
        assertEquals(3, runsToday(records, start, start.plusSeconds(86_400)))
        assertEquals(listOf("unread", "before"), unseenFailures(records, setOf("read")).map { it.id })
    }

    @Test
    fun missingStepsAreShownOnlyForMatchingCompleteMacroVersion() {
        val macro = MacroDoc(MacroMetadata("demo", "Demo", "1.0.0"),
            steps = listOf(Step.Action("log", mapOf("message" to "first")),
                Step.Action("log", mapOf("message" to "second"))))
        val run = record("one", start, RunStatus.FAILED,
            steps = listOf(StepRecord("do[0]", "log", StepStatus.FAILED, 1, 1)))
        assertEquals(listOf(false, true), presentedSteps(run, macro).map { it.record == null })
        assertEquals(1, presentedSteps(run.copy(macroVersion = "2.0.0"), macro).size)
        assertEquals(1, presentedSteps(run.copy(droppedStepCount = 1), macro).size)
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
