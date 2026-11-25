package app.dalkak.engine.model

import app.dalkak.engine.FORMAT_VERSION

data class SourcePosition(val line: Int = 1, val column: Int = 1)

data class MacroMetadata(
    val id: String,
    val name: String,
    val version: String,
    val description: String? = null,
    val enabled: Boolean = true,
    val formatVersion: Int = FORMAT_VERSION,
    val position: SourcePosition = SourcePosition(),
)

data class MacroDoc(
    val metadata: MacroMetadata,
    val variables: List<VarDecl> = emptyList(),
    val triggers: List<Trigger> = emptyList(),
    val conditions: List<Condition> = emptyList(),
    val steps: List<Step> = emptyList(),
    val onError: List<Step> = emptyList(),
    val positions: Map<String, SourcePosition> = emptyMap(),
) {
    /** Compare YAML values independently of source locations and JVM numeric widths. */
    fun withoutPositions(): MacroDoc = copy(
        metadata = metadata.copy(position = SourcePosition()),
        variables = variables.map { it.copy(default = canonicalValue(it.default), position = SourcePosition()) },
        triggers = triggers.map { it.copy(parameters = canonicalFields(it.parameters), position = SourcePosition()) },
        conditions = conditions.map { it.copy(parameters = canonicalFields(it.parameters), position = SourcePosition()) },
        steps = steps.map(Step::withoutPositions),
        onError = onError.map(Step::withoutPositions),
        positions = emptyMap(),
    )
}

data class VarDecl(
    val name: String,
    val type: String,
    val default: Any? = null,
    val secret: Boolean = false,
    val position: SourcePosition = SourcePosition(),
)

data class Trigger(
    val typeId: String,
    val parameters: Map<String, Any?> = emptyMap(),
    val position: SourcePosition = SourcePosition(),
)

data class Condition(
    val typeId: String,
    val parameters: Map<String, Any?> = emptyMap(),
    val position: SourcePosition = SourcePosition(),
)

data class StepOptions(
    val timeout: String? = null,
    val retry: RetryPolicy? = null,
    val saveAs: String? = null,
    val continueOnError: Boolean = false,
)

data class RetryPolicy(val max: Int, val backoff: String = "0ms")

sealed interface Step {
    val typeId: String
    val position: SourcePosition

    data class Action(
        override val typeId: String,
        val parameters: Map<String, Any?> = emptyMap(),
        val options: StepOptions = StepOptions(),
        override val position: SourcePosition = SourcePosition(),
    ) : Step

    data class If(
        val cond: String,
        val thenSteps: List<Step>,
        val elseSteps: List<Step> = emptyList(),
        override val position: SourcePosition = SourcePosition(),
    ) : Step {
        override val typeId: String = "if"
    }

    data class Repeat(
        val times: Long? = null,
        val whileCondition: String? = null,
        val steps: List<Step>,
        override val position: SourcePosition = SourcePosition(),
    ) : Step {
        override val typeId: String = "repeat"
    }

    data class Call(
        val macro: String,
        val args: Map<String, Any?> = emptyMap(),
        override val position: SourcePosition = SourcePosition(),
    ) : Step {
        override val typeId: String = "call"
    }

    data class Wait(
        val duration: String,
        val options: StepOptions = StepOptions(),
        override val position: SourcePosition = SourcePosition(),
    ) : Step {
        override val typeId: String = "wait"
    }

    data class Stop(override val position: SourcePosition = SourcePosition()) : Step {
        override val typeId: String = "stop"
    }
}

private fun Step.withoutPositions(): Step {
    val position = SourcePosition()
    return when (this) {
        is Step.Action -> copy(parameters = canonicalFields(parameters), position = position)
        is Step.If -> copy(
            thenSteps = thenSteps.map(Step::withoutPositions),
            elseSteps = elseSteps.map(Step::withoutPositions),
            position = position,
        )
        is Step.Repeat -> copy(steps = steps.map(Step::withoutPositions), position = position)
        is Step.Call -> copy(args = canonicalFields(args), position = position)
        is Step.Wait -> copy(position = position)
        is Step.Stop -> copy(position = position)
    }
}

private fun canonicalFields(fields: Map<String, Any?>): Map<String, Any?> =
    fields.mapValues { (_, value) -> canonicalValue(value) }

private fun canonicalValue(value: Any?): Any? = when (value) {
    is Byte, is Short, is Int -> (value as Number).toLong()
    is Float -> value.toString().toDouble()
    is Map<*, *> -> value.mapValues { (_, child) -> canonicalValue(child) }
    is List<*> -> value.map(::canonicalValue)
    else -> value
}

const val MAX_REPEAT = 10_000
const val MAX_CALL_DEPTH = 8

private val durationPattern = Regex("([0-9]+)(ms|s|m|h)")

internal fun durationMillis(value: String): Long? {
    val parts = durationPattern.matchEntire(value) ?: return null
    val amount = parts.groupValues[1].toLongOrNull() ?: return null
    val multiplier = when (parts.groupValues[2]) {
        "s" -> 1_000L
        "m" -> 60_000L
        "h" -> 3_600_000L
        else -> 1L
    }
    return if (amount <= Long.MAX_VALUE / multiplier) amount * multiplier else null
}
