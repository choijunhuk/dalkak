package app.dalkak.engine.run

import java.time.Instant
import java.util.Collections
import java.util.Objects
import java.util.UUID

class TriggerEvent(val typeId: String, values: Map<String, Any?> = emptyMap()) {
    val values: Map<String, Any?> = snapshotFields(values)

    fun copy(typeId: String = this.typeId, values: Map<String, Any?> = this.values) =
        TriggerEvent(typeId, values)

    operator fun component1() = typeId
    operator fun component2() = values

    override fun equals(other: Any?): Boolean =
        other is TriggerEvent && typeId == other.typeId && values == other.values

    override fun hashCode(): Int = Objects.hash(typeId, values)
    override fun toString(): String = "TriggerEvent(typeId=$typeId, values=$values)"
}

class RunContext(
    val trigger: TriggerEvent,
    variables: Map<String, Any?> = emptyMap(),
    val dryRun: Boolean = false,
    val runId: String = UUID.randomUUID().toString(),
) {
    val variables: Map<String, Any?> = snapshotFields(variables)

    fun copy(
        trigger: TriggerEvent = this.trigger,
        variables: Map<String, Any?> = this.variables,
        dryRun: Boolean = this.dryRun,
        runId: String = this.runId,
    ) = RunContext(trigger, variables, dryRun, runId)

    operator fun component1() = trigger
    operator fun component2() = variables
    operator fun component3() = dryRun
    operator fun component4() = runId

    override fun equals(other: Any?): Boolean = other is RunContext && trigger == other.trigger &&
        variables == other.variables && dryRun == other.dryRun && runId == other.runId

    override fun hashCode(): Int = Objects.hash(trigger, variables, dryRun, runId)
    override fun toString(): String =
        "RunContext(trigger=$trigger, variables=$variables, dryRun=$dryRun, runId=$runId)"
}

enum class RunStatus { SUCCESS, FAILED, SKIPPED, CANCELLED }
enum class StepStatus { SUCCESS, FAILED, CANCELLED, WOULD_RUN, POSSIBLE }

class RunRecord(
    val id: String,
    val macroId: String,
    val macroVersion: String,
    val triggerType: String,
    val startedAt: Instant,
    val endedAt: Instant,
    val status: RunStatus,
    steps: List<StepRecord>,
    val dryRun: Boolean,
    val errorMessage: String? = null,
    val droppedStepCount: Int = 0,
) {
    val steps: List<StepRecord> = Collections.unmodifiableList(ArrayList(steps))

    fun copy(
        id: String = this.id,
        macroId: String = this.macroId,
        macroVersion: String = this.macroVersion,
        triggerType: String = this.triggerType,
        startedAt: Instant = this.startedAt,
        endedAt: Instant = this.endedAt,
        status: RunStatus = this.status,
        steps: List<StepRecord> = this.steps,
        dryRun: Boolean = this.dryRun,
        errorMessage: String? = this.errorMessage,
        droppedStepCount: Int = this.droppedStepCount,
    ) = RunRecord(id, macroId, macroVersion, triggerType, startedAt, endedAt, status,
        steps, dryRun, errorMessage, droppedStepCount)

    operator fun component1() = id
    operator fun component2() = macroId
    operator fun component3() = macroVersion
    operator fun component4() = triggerType
    operator fun component5() = startedAt
    operator fun component6() = endedAt
    operator fun component7() = status
    operator fun component8() = steps
    operator fun component9() = dryRun
    operator fun component10() = errorMessage
    operator fun component11() = droppedStepCount

    override fun equals(other: Any?): Boolean = other is RunRecord && id == other.id &&
        macroId == other.macroId && macroVersion == other.macroVersion && triggerType == other.triggerType &&
        startedAt == other.startedAt && endedAt == other.endedAt && status == other.status &&
        steps == other.steps && dryRun == other.dryRun && errorMessage == other.errorMessage &&
        droppedStepCount == other.droppedStepCount

    override fun hashCode(): Int = Objects.hash(id, macroId, macroVersion, triggerType,
        startedAt, endedAt, status, steps, dryRun, errorMessage, droppedStepCount)

    override fun toString(): String =
        "RunRecord(id=$id, macroId=$macroId, macroVersion=$macroVersion, triggerType=$triggerType, " +
            "startedAt=$startedAt, endedAt=$endedAt, status=$status, steps=$steps, dryRun=$dryRun, " +
            "errorMessage=$errorMessage, droppedStepCount=$droppedStepCount)"
}

class StepRecord(
    val path: String,
    val typeId: String,
    val status: StepStatus,
    val attempts: Int,
    val elapsedMillis: Long,
    input: Map<String, Any?> = emptyMap(),
    output: Map<String, Any?> = emptyMap(),
    val errorMessage: String? = null,
    attemptErrors: List<String> = emptyList(),
) {
    val input: Map<String, Any?> = snapshotFields(input)
    val output: Map<String, Any?> = snapshotFields(output)
    val attemptErrors: List<String> = Collections.unmodifiableList(ArrayList(attemptErrors))

    fun copy(
        path: String = this.path,
        typeId: String = this.typeId,
        status: StepStatus = this.status,
        attempts: Int = this.attempts,
        elapsedMillis: Long = this.elapsedMillis,
        input: Map<String, Any?> = this.input,
        output: Map<String, Any?> = this.output,
        errorMessage: String? = this.errorMessage,
        attemptErrors: List<String> = this.attemptErrors,
    ) = StepRecord(path, typeId, status, attempts, elapsedMillis, input, output, errorMessage, attemptErrors)

    operator fun component1() = path
    operator fun component2() = typeId
    operator fun component3() = status
    operator fun component4() = attempts
    operator fun component5() = elapsedMillis
    operator fun component6() = input
    operator fun component7() = output
    operator fun component8() = errorMessage
    operator fun component9() = attemptErrors

    override fun equals(other: Any?): Boolean = other is StepRecord && path == other.path &&
        typeId == other.typeId && status == other.status && attempts == other.attempts &&
        elapsedMillis == other.elapsedMillis && input == other.input && output == other.output &&
        errorMessage == other.errorMessage && attemptErrors == other.attemptErrors

    override fun hashCode(): Int = Objects.hash(path, typeId, status, attempts,
        elapsedMillis, input, output, errorMessage, attemptErrors)

    override fun toString(): String =
        "StepRecord(path=$path, typeId=$typeId, status=$status, attempts=$attempts, " +
            "elapsedMillis=$elapsedMillis, input=$input, output=$output, errorMessage=$errorMessage, " +
            "attemptErrors=$attemptErrors)"
}
