package app.dalkak.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.dalkak.R
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.StepRecord
import java.time.Duration
import java.time.Instant

data class RunSummary(
    val status: RunStatus,
    val endedAt: Instant,
    val durationMillis: Long,
    val failureReason: String?,
)

fun RunRecord.summary(): RunSummary = RunSummary(
    status = status,
    endedAt = endedAt,
    durationMillis = Duration.between(startedAt, endedAt).toMillis().coerceAtLeast(0),
    failureReason = if (status == RunStatus.FAILED) {
        errorMessage ?: steps.lastOrNull { it.errorMessage != null }?.errorMessage
            ?: steps.lastOrNull { it.attemptErrors.isNotEmpty() }?.attemptErrors?.lastOrNull()
    } else null,
)

fun runsToday(records: List<RunRecord>, startOfDay: Instant, endOfDay: Instant): Int =
    records.count { !it.startedAt.isBefore(startOfDay) && it.startedAt.isBefore(endOfDay) }

fun unseenFailures(records: List<RunRecord>, reviewedIds: Set<String>): List<RunRecord> =
    records.filter { it.status == RunStatus.FAILED && it.id !in reviewedIds }
        .sortedWith(compareByDescending<RunRecord> { it.endedAt }.thenByDescending { it.id })

@Composable
fun runStatusText(status: RunStatus): String = stringResource(when (status) {
    RunStatus.SUCCESS -> R.string.run_status_success
    RunStatus.FAILED -> R.string.run_status_failed
    RunStatus.SKIPPED -> R.string.run_status_skipped
    RunStatus.CANCELLED -> R.string.run_status_cancelled
})

@Composable
fun relativeRunTimeText(endedAt: Instant, now: Instant = Instant.now()): String {
    val minutes = Duration.between(endedAt, now).toMinutes().coerceAtLeast(0)
    return when {
        minutes < 1 -> stringResource(R.string.run_relative_now)
        minutes < 60 -> stringResource(R.string.run_relative_minutes, minutes)
        minutes < 1_440 -> stringResource(R.string.run_relative_hours, minutes / 60)
        else -> stringResource(R.string.run_relative_days, minutes / 1_440)
    }
}

data class PresentedStep(val path: String, val typeId: String, val record: StepRecord?)

/** Missing paths are only inferred from an unchanged version with a complete trace. */
fun presentedSteps(record: RunRecord, macro: MacroDoc?): List<PresentedStep> {
    val actual = record.steps.map { PresentedStep(it.path, it.typeId, it) }
    if (macro == null || macro.metadata.version != record.macroVersion || record.droppedStepCount > 0) {
        return actual
    }

    val expected = buildList {
        fun append(steps: List<Step>, prefix: String) {
            steps.forEachIndexed { index, step ->
                val path = "$prefix[$index]"
                add(PresentedStep(path, step.typeId, null))
                when (step) {
                    is Step.If -> {
                        append(step.thenSteps, "$path.then")
                        append(step.elseSteps, "$path.else")
                    }
                    is Step.Repeat -> append(step.steps, "$path.do")
                    else -> Unit
                }
            }
        }
        append(macro.steps, "do")
        append(macro.onError, "on_error")
    }
    val expectedPaths = expected.map { it.path }.toSet()
    if (record.steps.any { it.path !in expectedPaths } ||
        record.steps.map { it.path }.toSet().size != record.steps.size
    ) return actual

    val byPath = record.steps.associateBy { it.path }
    return expected.map { byPath[it.path]?.let { step -> PresentedStep(step.path, step.typeId, step) } ?: it }
}
