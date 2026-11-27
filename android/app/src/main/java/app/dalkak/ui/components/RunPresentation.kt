package app.dalkak.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.dalkak.R
import app.dalkak.engine.model.Step
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.StepRecord
import app.dalkak.macroYamlHash
import app.dalkak.store.RunKind
import app.dalkak.store.StoredMacro
import java.time.Duration
import java.time.Instant

data class RunDetailsSummary(
    val status: RunStatus,
    val endedAt: Instant,
    val durationMillis: Long,
    val failureReason: String?,
)

fun RunRecord.summary(): RunDetailsSummary = RunDetailsSummary(
    status = status,
    endedAt = endedAt,
    durationMillis = Duration.between(startedAt, endedAt).toMillis().coerceAtLeast(0),
    failureReason = if (status == RunStatus.FAILED) {
        errorMessage ?: steps.lastOrNull { it.errorMessage != null }?.errorMessage
            ?: steps.lastOrNull { it.attemptErrors.isNotEmpty() }?.attemptErrors?.lastOrNull()
    } else null,
)

@Composable
fun runStatusText(status: RunStatus): String = stringResource(when (status) {
    RunStatus.SUCCESS -> R.string.run_status_success
    RunStatus.FAILED -> R.string.run_status_failed
    RunStatus.SKIPPED -> R.string.run_status_skipped
    RunStatus.CANCELLED -> R.string.run_status_cancelled
})

/** The word for a run: its status, or what happened to it when the app wrote the record itself. */
@Composable
fun runLabelText(kind: RunKind, status: RunStatus): String = when (kind) {
    RunKind.NORMAL -> runStatusText(status)
    RunKind.INTERRUPTED -> stringResource(R.string.run_kind_interrupted)
    RunKind.NOT_STARTED -> stringResource(R.string.run_kind_not_started)
    RunKind.DROPPED -> stringResource(R.string.run_kind_dropped)
    RunKind.MISSED -> stringResource(R.string.run_kind_missed)
}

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

internal fun matchesMacroYaml(macro: StoredMacro?, yamlHash: String?) =
    macro != null && yamlHash != null && macroYamlHash(macro.yaml) == yamlHash

/** Missing paths are only inferred when the run used the current file and the trace is complete. */
fun presentedSteps(record: RunRecord, macro: StoredMacro?, yamlHash: String?): List<PresentedStep> {
    val actual = record.steps.map { PresentedStep(it.path, it.typeId, it) }
    if (macro == null || !matchesMacroYaml(macro, yamlHash) || record.droppedStepCount > 0) {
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
        append(macro.document.steps, "do")
        append(macro.document.onError, "on_error")
    }
    val expectedPaths = expected.map { it.path }.toSet()
    if (record.steps.any { it.path !in expectedPaths } ||
        record.steps.map { it.path }.toSet().size != record.steps.size
    ) return actual

    val byPath = record.steps.associateBy { it.path }
    return expected.map { byPath[it.path]?.let { step -> PresentedStep(step.path, step.typeId, step) } ?: it }
}
