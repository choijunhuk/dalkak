package app.dalkak.ui.editor

import androidx.annotation.StringRes
import app.dalkak.R
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ValueResult

/** What the text in one input box means for the model. */
sealed interface FieldValue {
    /** Empty box: the key is left out of the YAML. */
    data object Unset : FieldValue
    data class Value(val value: Any?) : FieldValue
    data class Invalid(@param:StringRes val message: Int) : FieldValue
}

private val EXACT_REFERENCE = Regex("^\\{\\{.*\\}\\}$", RegexOption.DOT_MATCHES_ALL)
private val DURATION = Regex("([0-9]+)(ms|s|m|h)")

/** A lone `{{...}}` is kept as text in number inputs, as the validator allows. */
fun isReference(text: String): Boolean = EXACT_REFERENCE.matches(text.trim())

/** Number, text, and YAML-fragment boxes. Lists, maps, and anything else use the fragment form. */
fun parseField(type: ParameterType, text: String): FieldValue {
    if (text.isBlank()) return FieldValue.Unset
    return when (type) {
        ParameterType.STRING -> FieldValue.Value(text)
        ParameterType.INTEGER -> text.trim().toLongOrNull()?.let { FieldValue.Value(it) }
            ?: if (isReference(text)) FieldValue.Value(text.trim()) else FieldValue.Invalid(R.string.field_invalid_integer)
        ParameterType.NUMBER -> text.trim().let { trimmed ->
            trimmed.toLongOrNull()?.let { FieldValue.Value(it) }
                ?: trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { FieldValue.Value(it) }
                ?: if (isReference(trimmed)) FieldValue.Value(trimmed) else FieldValue.Invalid(R.string.field_invalid_number)
        }
        ParameterType.DURATION -> text.trim().let {
            if (DURATION.matches(it) || isReference(it) || "{{" in it) FieldValue.Value(it) else FieldValue.Invalid(R.string.field_invalid_duration)
        }
        ParameterType.BOOLEAN -> when (text.trim().lowercase()) {
            "true" -> FieldValue.Value(true)
            "false" -> FieldValue.Value(false)
            else -> if (isReference(text)) FieldValue.Value(text.trim()) else FieldValue.Invalid(R.string.field_invalid_boolean)
        }
        ParameterType.MAP, ParameterType.LIST, ParameterType.ANY -> parseFragment(text)
    }
}

/** YAML fragment box. A value that starts with `{{` is a template, so it stays a string. */
fun parseFragment(text: String): FieldValue {
    if (text.isBlank()) return FieldValue.Unset
    return when (val parsed = MacroParser().parseValue(text)) {
        is ValueResult.Success -> FieldValue.Value(parsed.value)
        is ValueResult.Failure ->
            if (text.trimStart().startsWith("{{")) FieldValue.Value(text) else FieldValue.Invalid(R.string.field_invalid_yaml)
    }
}

/** Text for a fragment box. Plain words stay plain; anything YAML would read differently is quoted. */
fun fragmentText(value: Any?): String {
    if (value == null) return ""
    if (value is String && value.isNotEmpty() && value == value.trim()) {
        val back = MacroParser().parseValue(value)
        if (back is ValueResult.Success && back.value == value) return value
    }
    return MacroWriter().writeValue(value)
}

/** Text shown for a number or string value in its own box. */
fun plainText(value: Any?): String = when (value) {
    null -> ""
    is Double -> if (value == Math.rint(value) && Math.abs(value) < 1e15) value.toLong().toString() else value.toString()
    else -> value.toString()
}

data class DurationParts(val amount: String, val unit: String)

fun splitDuration(value: String): DurationParts? =
    DURATION.matchEntire(value.trim())?.let { DurationParts(it.groupValues[1], it.groupValues[2]) }

val DURATION_UNITS = listOf("ms", "s", "m", "h")

/** Variable types the engine accepts. */
val VARIABLE_TYPES = listOf("string", "integer", "number", "boolean", "map", "list")

/** Variable default box. Boolean uses a switch, so its text is `true` or `false`. */
fun parseVariableDefault(type: String, text: String): FieldValue = when (type) {
    "string" -> if (text.isEmpty()) FieldValue.Unset else FieldValue.Value(text)
    "integer" -> parseField(ParameterType.INTEGER, text)
    "number" -> parseField(ParameterType.NUMBER, text)
    "boolean" -> parseField(ParameterType.BOOLEAN, text)
    else -> parseFragment(text)
}

/** Names offered by the "변수 넣기" menu. [template] is the exact text inserted. */
data class RefChoice(val group: RefGroup, val label: String, val template: String, val secret: Boolean = false)

enum class RefGroup { Variable, PreviousStep, Built }

/**
 * References valid at [at] (null for a trigger or condition). Variables are always available.
 * `save_as` names come from steps that run earlier in the same list tree; `on_error` cannot see
 * the `do` steps' names, matching the validator.
 */
fun availableRefs(doc: MacroDoc, at: StepRef?): List<RefChoice> {
    val refs = mutableListOf<RefChoice>()
    doc.variables.forEach { refs += RefChoice(RefGroup.Variable, it.name, "{{vars.${it.name}}}", it.secret) }
    if (at != null) {
        val roots = if (at.list.root == Root.DO) doc.steps else doc.onError
        val limit = at.path
        fun visit(steps: List<Step>, prefix: String): Boolean {
            steps.forEachIndexed { index, step ->
                val path = "$prefix[$index]"
                if (path == limit) return true
                if (step is Step.Action) step.options.saveAs?.let { name ->
                    val fields = when {
                        step.typeId == "http.request" -> setOf("status", "body")
                        else -> Registry.find(step.typeId, Kind.ACTION)?.outputFields.orEmpty()
                    }
                    if (fields.isEmpty()) refs += RefChoice(RefGroup.PreviousStep, name, "{{$name}}")
                    else fields.sorted().forEach { refs += RefChoice(RefGroup.PreviousStep, "$name.$it", "{{$name.$it}}") }
                }
                val done = when (step) {
                    is Step.If -> visit(step.thenSteps, "$path.then") || visit(step.elseSteps, "$path.else")
                    is Step.Repeat -> visit(step.steps, "$path.do")
                    else -> false
                }
                if (done) return true
            }
            return false
        }
        visit(roots, at.list.root.key)
    }
    listOf("trigger.text", "run.started_at", "run.id", "macro.name").forEach { refs += RefChoice(RefGroup.Built, it, "{{$it}}") }
    if (at?.list?.root == Root.ON_ERROR) refs += RefChoice(RefGroup.Built, "error.message", "{{error.message}}")
    return refs
}
