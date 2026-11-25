package app.dalkak.engine.run

import java.time.Instant
import java.util.UUID

data class TriggerEvent(val typeId: String, val values: Map<String, Any?> = emptyMap())

data class RunContext(
    val trigger: TriggerEvent,
    val variables: Map<String, Any?> = emptyMap(),
    val dryRun: Boolean = false,
    val runId: String = UUID.randomUUID().toString(),
)

enum class RunStatus { SUCCESS, FAILED, SKIPPED, CANCELLED }
enum class StepStatus { SUCCESS, FAILED, CANCELLED, WOULD_RUN, POSSIBLE }

data class RunRecord(
    val id: String,
    val macroId: String,
    val macroVersion: String,
    val triggerType: String,
    val startedAt: Instant,
    val endedAt: Instant,
    val status: RunStatus,
    val steps: List<StepRecord>,
    val dryRun: Boolean,
    val errorMessage: String? = null,
)

data class StepRecord(
    val path: String,
    val typeId: String,
    val status: StepStatus,
    val attempts: Int,
    val elapsedMillis: Long,
    val input: Map<String, Any?> = emptyMap(),
    val output: Map<String, Any?> = emptyMap(),
    val errorMessage: String? = null,
    val attemptErrors: List<String> = emptyList(),
)
