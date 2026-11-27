package app.dalkak.engine.model

import app.dalkak.engine.FORMAT_VERSION
import java.util.Collections
import java.util.IdentityHashMap

data class SourcePosition(val line: Int = 1, val column: Int = 1)

data class MacroMetadata(
    val id: String,
    val name: String,
    val version: String,
    val description: String? = null,
    val enabled: Boolean = true,
    val formatVersion: Int = FORMAT_VERSION,
    val position: SourcePosition = SourcePosition(),
) {
    override fun equals(other: Any?): Boolean = other is MacroMetadata && id == other.id && name == other.name &&
        version == other.version && description == other.description && enabled == other.enabled && formatVersion == other.formatVersion

    override fun hashCode(): Int = listOf(id, name, version, description, enabled, formatVersion).hashCode()
}

class MacroDoc(
    val metadata: MacroMetadata,
    variables: List<VarDecl> = emptyList(),
    triggers: List<Trigger> = emptyList(),
    conditions: List<Condition> = emptyList(),
    steps: List<Step> = emptyList(),
    onError: List<Step> = emptyList(),
    positions: Map<String, SourcePosition> = emptyMap(),
) {
    val variables: List<VarDecl> = frozenList(variables)
    val triggers: List<Trigger> = frozenList(triggers)
    val conditions: List<Condition> = frozenList(conditions)
    val steps: List<Step> = frozenList(steps)
    val onError: List<Step> = frozenList(onError)
    val positions: Map<String, SourcePosition> = frozenMap(positions)

    fun copy(
        metadata: MacroMetadata = this.metadata,
        variables: List<VarDecl> = this.variables,
        triggers: List<Trigger> = this.triggers,
        conditions: List<Condition> = this.conditions,
        steps: List<Step> = this.steps,
        onError: List<Step> = this.onError,
        positions: Map<String, SourcePosition> = this.positions,
    ) = MacroDoc(metadata, variables, triggers, conditions, steps, onError, positions)

    /** Convert JVM numeric widths for comparison with parsed YAML. */
    fun withoutPositions(): MacroDoc = copy(
        metadata = metadata.copy(position = SourcePosition()),
        variables = variables.map { it.copy(position = SourcePosition()) },
        triggers = triggers.map { it.copy(position = SourcePosition()) },
        conditions = conditions.map { it.copy(position = SourcePosition()) },
        steps = steps.map(Step::withoutPositions),
        onError = onError.map(Step::withoutPositions),
        positions = emptyMap(),
    )

    override fun equals(other: Any?): Boolean = other is MacroDoc && metadata == other.metadata &&
        variables == other.variables && triggers == other.triggers && conditions == other.conditions &&
        steps == other.steps && onError == other.onError

    override fun hashCode(): Int = listOf(metadata, variables, triggers, conditions, steps, onError).hashCode()
}

class VarDecl(
    val name: String,
    val type: String,
    default: Any? = null,
    val secret: Boolean = false,
    val position: SourcePosition = SourcePosition(),
) {
    val default: Any? = frozenValue(default)

    fun copy(name: String = this.name, type: String = this.type, default: Any? = this.default,
             secret: Boolean = this.secret, position: SourcePosition = this.position) =
        VarDecl(name, type, default, secret, position)

    override fun equals(other: Any?): Boolean = other is VarDecl && name == other.name && type == other.type &&
        default == other.default && secret == other.secret

    override fun hashCode(): Int = listOf(name, type, default, secret).hashCode()
}

class Trigger(
    val typeId: String,
    parameters: Map<String, Any?> = emptyMap(),
    val position: SourcePosition = SourcePosition(),
) {
    val parameters: Map<String, Any?> = frozenFields(parameters)

    fun copy(typeId: String = this.typeId, parameters: Map<String, Any?> = this.parameters,
             position: SourcePosition = this.position) = Trigger(typeId, parameters, position)

    override fun equals(other: Any?): Boolean = other is Trigger && typeId == other.typeId && parameters == other.parameters
    override fun hashCode(): Int = listOf(typeId, parameters).hashCode()
}

class Condition(
    val typeId: String,
    parameters: Map<String, Any?> = emptyMap(),
    val position: SourcePosition = SourcePosition(),
) {
    val parameters: Map<String, Any?> = frozenFields(parameters)

    fun copy(typeId: String = this.typeId, parameters: Map<String, Any?> = this.parameters,
             position: SourcePosition = this.position) = Condition(typeId, parameters, position)

    override fun equals(other: Any?): Boolean = other is Condition && typeId == other.typeId && parameters == other.parameters
    override fun hashCode(): Int = listOf(typeId, parameters).hashCode()
}

data class StepOptions(
    val timeout: String? = null,
    val retry: RetryPolicy? = null,
    val saveAs: String? = null,
    val continueOnError: Boolean = false,
)

/**
 * What a step does when the device has no network. [QUEUE] hands the request to the app's delivery queue
 * and the step succeeds; only `http.request` accepts it.
 */
enum class WhenOffline(val id: String) {
    FAIL("fail"), QUEUE("queue");

    companion object { fun of(id: String): WhenOffline? = entries.firstOrNull { it.id == id } }
}

/** [whenOffline] is null when the macro does not say (the same as [WhenOffline.FAIL]); it is kept so the file writes back as it was. */
data class RetryPolicy(val max: Int, val backoff: String = "0ms", val whenOffline: WhenOffline? = null)

sealed interface Step {
    val typeId: String
    val position: SourcePosition

    class Action(
        override val typeId: String,
        parameters: Map<String, Any?> = emptyMap(),
        val options: StepOptions = StepOptions(),
        override val position: SourcePosition = SourcePosition(),
    ) : Step {
        init { require(typeId !in setOf("if", "repeat", "call", "stop")) { "Use the control step type for '$typeId'" } }
        val parameters: Map<String, Any?> = frozenFields(parameters)

        fun copy(typeId: String = this.typeId, parameters: Map<String, Any?> = this.parameters,
                 options: StepOptions = this.options, position: SourcePosition = this.position) =
            Action(typeId, parameters, options, position)

        override fun equals(other: Any?): Boolean = other is Action && typeId == other.typeId &&
            parameters == other.parameters && options == other.options
        override fun hashCode(): Int = listOf(typeId, parameters, options).hashCode()
    }

    class If(
        val cond: String,
        thenSteps: List<Step>,
        elseSteps: List<Step> = emptyList(),
        override val position: SourcePosition = SourcePosition(),
    ) : Step {
        override val typeId: String = "if"
        val thenSteps: List<Step> = frozenList(thenSteps)
        val elseSteps: List<Step> = frozenList(elseSteps)

        fun copy(cond: String = this.cond, thenSteps: List<Step> = this.thenSteps,
                 elseSteps: List<Step> = this.elseSteps, position: SourcePosition = this.position) =
            If(cond, thenSteps, elseSteps, position)

        override fun equals(other: Any?): Boolean = other is If && cond == other.cond &&
            thenSteps == other.thenSteps && elseSteps == other.elseSteps
        override fun hashCode(): Int = listOf(cond, thenSteps, elseSteps).hashCode()
    }

    class Repeat(
        val times: Long? = null,
        val whileCondition: String? = null,
        steps: List<Step>,
        override val position: SourcePosition = SourcePosition(),
    ) : Step {
        override val typeId: String = "repeat"
        val steps: List<Step> = frozenList(steps)

        fun copy(times: Long? = this.times, whileCondition: String? = this.whileCondition,
                 steps: List<Step> = this.steps, position: SourcePosition = this.position) =
            Repeat(times, whileCondition, steps, position)

        override fun equals(other: Any?): Boolean = other is Repeat && times == other.times &&
            whileCondition == other.whileCondition && steps == other.steps
        override fun hashCode(): Int = listOf(times, whileCondition, steps).hashCode()
    }

    class Call(
        val macro: String,
        args: Map<String, Any?> = emptyMap(),
        override val position: SourcePosition = SourcePosition(),
    ) : Step {
        override val typeId: String = "call"
        val args: Map<String, Any?> = frozenFields(args)

        fun copy(macro: String = this.macro, args: Map<String, Any?> = this.args,
                 position: SourcePosition = this.position) = Call(macro, args, position)

        override fun equals(other: Any?): Boolean = other is Call && macro == other.macro && args == other.args
        override fun hashCode(): Int = listOf(macro, args).hashCode()
    }

    data class Stop(override val position: SourcePosition = SourcePosition()) : Step {
        override val typeId: String = "stop"
        override fun equals(other: Any?): Boolean = other is Stop
        override fun hashCode(): Int = typeId.hashCode()
    }
}

private fun Step.withoutPositions(): Step = when (this) {
    is Step.Action -> copy(position = SourcePosition())
    is Step.If -> copy(thenSteps = thenSteps.map(Step::withoutPositions),
        elseSteps = elseSteps.map(Step::withoutPositions), position = SourcePosition())
    is Step.Repeat -> copy(steps = steps.map(Step::withoutPositions), position = SourcePosition())
    is Step.Call -> copy(position = SourcePosition())
    is Step.Stop -> copy(position = SourcePosition())
}

private fun <T> frozenList(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
private fun <K, V> frozenMap(values: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(values))

private fun frozenFields(values: Map<String, Any?>): Map<String, Any?> =
    Collections.unmodifiableMap(values.mapValuesTo(LinkedHashMap()) { (_, value) -> frozenValue(value) })

private fun frozenValue(value: Any?): Any? = frozenValue(value, IdentityHashMap(), 0)

private fun frozenValue(value: Any?, active: IdentityHashMap<Any, Boolean>, depth: Int): Any? {
    require(depth <= 64) { "Model value is nested too deeply" }
    return when (value) {
        is Byte, is Short, is Int -> value.toLong()
        is Float -> {
            require(value.isFinite()) { "Model number must be finite" }
            value.toString().toDouble()
        }
        is Double -> {
            require(value.isFinite()) { "Model number must be finite" }
            value
        }
        is Map<*, *> -> {
            require(active.put(value, true) == null) { "Cyclic model value" }
            val result = Collections.unmodifiableMap(value.entries.associateTo(LinkedHashMap()) { (key, child) ->
                require(key is String) { "Model map keys must be strings" }
                key to frozenValue(child, active, depth + 1)
            })
            active.remove(value)
            result
        }
        is List<*> -> {
            require(active.put(value, true) == null) { "Cyclic model value" }
            val result = Collections.unmodifiableList(value.map { frozenValue(it, active, depth + 1) })
            active.remove(value)
            result
        }
        else -> {
            require(value == null || value is String || value is Long || value is Boolean) {
                "Unsupported model value: ${value?.javaClass?.simpleName}"
            }
            value
        }
    }
}

const val MAX_REPEAT = 10_000
const val MAX_CALL_DEPTH = 8
const val MAX_RETRIES = 10
const val MAX_RETRY_BACKOFF_MILLIS = 3_600_000L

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
