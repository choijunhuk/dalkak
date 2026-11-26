package app.dalkak.ui.editor

import androidx.annotation.StringRes
import app.dalkak.R
import app.dalkak.engine.model.MAX_RETRIES
import app.dalkak.engine.model.MAX_RETRY_BACKOFF_MILLIS
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.VarDecl
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.validate.MacroValidator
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

private val DURATION = Regex("([0-9]+)(ms|s|m|h)")

/** A lone `{{name}}` is kept as text in number inputs. Same rule as the validator, so the two never disagree. */
fun isReference(text: String): Boolean = MacroValidator.isExactReference(text.trim())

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
        ParameterType.MAP -> parseMapFragment(text, allowReference = true)
        ParameterType.LIST -> parseListFragment(text, allowReference = true)
        ParameterType.ANY -> parseFragment(text)
    }
}

/** YAML fragment box. A value that starts with `{{` is a template, so it stays a string. */
fun parseFragment(text: String): FieldValue {
    if (text.isBlank()) return FieldValue.Unset
    return when (val parsed = MacroParser().parseValue(text)) {
        is ValueResult.Success -> FieldValue.Value(parsed.value)
        is ValueResult.Failure ->
            if (text.trimStart().startsWith("{{")) FieldValue.Value(if (isReference(text)) text.trim() else text)
            else FieldValue.Invalid(R.string.field_invalid_yaml)
    }
}

/** True when any map in [value], at any depth, has a key with nothing but spaces in it. */
private fun hasBlankKey(value: Any?): Boolean = when (value) {
    is Map<*, *> -> value.entries.any { (it.key as? String)?.isBlank() == true || hasBlankKey(it.value) }
    is List<*> -> value.any(::hasBlankKey)
    else -> false
}

/**
 * A fragment box that must hold a map (call arguments, headers). Anything else is a field error,
 * as is a map with an empty key. A lone `{{...}}` reference stands for a whole map where the
 * parameter allows it ([allowReference]).
 */
fun parseMapFragment(text: String, allowReference: Boolean = false): FieldValue = when (val parsed = parseFragment(text)) {
    is FieldValue.Value -> when {
        parsed.value is Map<*, *> -> if (hasBlankKey(parsed.value)) FieldValue.Invalid(R.string.field_invalid_map_key) else parsed
        // The engine reads a reference with spaces around it as text, so the spaces are cut before it is saved.
        allowReference && parsed.value is String && isReference(parsed.value) -> FieldValue.Value(parsed.value.trim())
        else -> FieldValue.Invalid(R.string.field_invalid_map)
    }
    else -> parsed
}

/** A fragment box that must hold a list. Same rules as [parseMapFragment]. */
fun parseListFragment(text: String, allowReference: Boolean = false): FieldValue = when (val parsed = parseFragment(text)) {
    is FieldValue.Value -> when {
        parsed.value is List<*> -> if (hasBlankKey(parsed.value)) FieldValue.Invalid(R.string.field_invalid_map_key) else parsed
        allowReference && parsed.value is String && isReference(parsed.value) -> FieldValue.Value(parsed.value.trim())
        else -> FieldValue.Invalid(R.string.field_invalid_list)
    }
    else -> parsed
}

/** Sets or clears one parameter from a box. An explicit `null` stays as a value; an empty box removes the key. */
fun Map<String, Any?>.withField(name: String, value: FieldValue): Map<String, Any?> = when (value) {
    FieldValue.Unset -> this - name
    is FieldValue.Value -> this + (name to value.value)
    is FieldValue.Invalid -> this
}

/** Per-row problem for the key-value list: an empty name next to a value, or a name used twice. Blank rows are ignored. */
fun mapRowErrors(pairs: List<Pair<String, String>>): List<Int?> {
    val counts = pairs.map { it.first.trim() }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
    return pairs.map { (key, value) ->
        val name = key.trim()
        when {
            name.isEmpty() -> if (value.isNotEmpty()) R.string.field_map_key_empty else null
            (counts[name] ?: 0) > 1 -> R.string.field_map_key_duplicate
            else -> null
        }
    }
}

/** The key-value list as one value; any row problem makes the whole list invalid so nothing is dropped silently. */
fun mapFromPairs(pairs: List<Pair<String, String>>): FieldValue {
    mapRowErrors(pairs).firstNotNullOfOrNull { it }?.let { return FieldValue.Invalid(it) }
    val map = pairs.filter { it.first.isNotBlank() }.associate { it.first.trim() to it.second }
    return if (map.isEmpty()) FieldValue.Unset else FieldValue.Value(map)
}

/**
 * True when [position] is inside a quoted YAML scalar of [text]. A quote only opens a scalar at the
 * start of a value (after `[`, `{`, `,`, `:`, `-`, `?` or at the start), so the apostrophe in
 * `it's` does not. Inside double quotes a backslash escapes the next character; inside single
 * quotes `''` is a literal quote, not the end.
 */
fun insideQuotedScalar(text: String, position: Int): Boolean {
    var quote: Char? = null
    var previous: Char? = null
    // An anchor (`&name`) or tag (`!tag`) in front of a value is part of the value's node, not a value of its own.
    var property = false
    var index = 0
    while (index < position && index < text.length) {
        val char = text[index]
        if (quote != null) {
            if (quote == '"' && char == '\\') { index += 2; continue }
            if (char == quote) {
                if (quote == '\'' && index + 1 < position && text[index + 1] == '\'') { index += 2; continue }
                quote = null
                previous = char
            }
        } else if (property) {
            if (char.isWhitespace()) property = false
        } else if ((char == '&' || char == '!') && (previous == null || previous in "[{,:-?")) {
            property = true
        } else if ((char == '"' || char == '\'') && (previous == null || previous in "[{,:-?")) {
            quote = char
        } else if (!char.isWhitespace()) {
            previous = char
        }
        index++
    }
    return quote != null
}

/** Text a "변수 넣기" pick puts in a YAML fragment box: quoted, unless the cursor is already inside a quoted scalar. */
fun fragmentRefInsert(text: String, start: Int, end: Int, template: String): String {
    val quoted = "\"$template\""
    val guess = if (insideQuotedScalar(text, start) && insideQuotedScalar(text, end)) template else quoted
    // The reading of quotes above is a guess; when the guess does not leave a readable fragment but the other choice does, take that.
    fun reads(inserted: String) = MacroParser().parseValue(text.replaceRange(start, end, inserted)) is ValueResult.Success
    val other = if (guess == template) quoted else template
    return if (!reads(guess) && reads(other)) other else guess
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

/**
 * Variable default box. Boolean uses a switch, so its text is `true` or `false`. A string variable
 * whose default is the empty string (`default: ""`) keeps it as long as nothing was typed
 * ([emptyIsValue]); an empty box is otherwise "no default".
 */
fun parseVariableDefault(type: String, text: String, emptyIsValue: Boolean = false): FieldValue = when (type) {
    "string" -> if (text.isEmpty()) (if (emptyIsValue) FieldValue.Value("") else FieldValue.Unset) else FieldValue.Value(text)
    "integer" -> parseField(ParameterType.INTEGER, text)
    "number" -> parseField(ParameterType.NUMBER, text)
    "boolean" -> parseField(ParameterType.BOOLEAN, text)
    "map" -> parseMapFragment(text)
    "list" -> parseListFragment(text)
    else -> parseFragment(text)
}

/** A string variable whose default is `""` in the file: the sheet must hand `""` back, not drop it. */
fun hasEmptyStringDefault(variable: VarDecl): Boolean = variable.type == "string" && variable.default == ""

/** What a secret variable's default box looks like. A secret hides its value whatever the declared type. */
enum class DefaultInput { Choice, Text, MaskedText }

fun defaultInputFor(type: String, secret: Boolean): DefaultInput = when {
    secret -> DefaultInput.MaskedText
    type == "boolean" -> DefaultInput.Choice
    else -> DefaultInput.Text
}

/** Milliseconds of a duration like `15s`, or null when it is not one or does not fit. */
fun durationMillisOf(text: String): Long? {
    val parts = splitDuration(text) ?: return null
    val amount = parts.amount.toLongOrNull() ?: return null
    val unit = when (parts.unit) { "h" -> 3_600_000L; "m" -> 60_000L; "s" -> 1_000L; else -> 1L }
    return if (amount <= Long.MAX_VALUE / unit) amount * unit else null
}

/**
 * The backoff after a duration box reports [value]: an invalid entry, or an interval over the
 * engine's limit ([MAX_RETRY_BACKOFF_MILLIS]), keeps [previous] and reports the problem. A
 * reference (`{{...}}`) is not a number here, so it is left to the validator.
 */
fun backoffAfter(previous: String, value: FieldValue): Pair<String, Int?> = when (value) {
    FieldValue.Unset -> "0ms" to null
    is FieldValue.Value -> {
        val text = value.value as? String
        if (text != null && splitDuration(text) != null && (durationMillisOf(text) ?: Long.MAX_VALUE) > MAX_RETRY_BACKOFF_MILLIS) {
            previous to R.string.field_retry_backoff_too_long
        } else (text ?: previous) to null
    }
    is FieldValue.Invalid -> previous to value.message
}

/** The problem with a retry count box, or null: not a whole number, or outside 0..[MAX_RETRIES] (the engine's own limit). */
fun retryMaxProblem(text: String): Int? {
    val number = text.trim().toIntOrNull() ?: return R.string.field_invalid_integer
    return if (number in 0..MAX_RETRIES) null else R.string.field_retry_max_range
}

/** The option a select box shows: what the draft holds now, not what the sheet opened with. */
fun selectedOf(draft: Map<String, Any?>, name: String): String? = draft[name] as? String

/** Names offered by the "변수 넣기" menu. [template] is the exact text inserted. */
data class RefChoice(val group: RefGroup, val label: String, val template: String, val secret: Boolean = false)

enum class RefGroup { Variable, PreviousStep, Built }

/**
 * References valid at [at] (null for a trigger or condition). Variables are always available.
 * `save_as` names come from the engine validator's own rule for that step, so a name set in only
 * one branch of an `if`, or after a `stop`, is not offered; `on_error` cannot see the `do` steps' names.
 */
fun availableRefs(doc: MacroDoc, at: StepRef?): List<RefChoice> {
    val refs = mutableListOf<RefChoice>()
    doc.variables.forEach { refs += RefChoice(RefGroup.Variable, it.name, "{{vars.${it.name}}}", it.secret) }
    if (at != null) {
        val httpNames = mutableSetOf<String>()
        fun collect(steps: List<Step>) { steps.forEach { step ->
            when (step) {
                is Step.Action -> if (step.typeId == "http.request") step.options.saveAs?.let(httpNames::add)
                is Step.If -> { collect(step.thenSteps); collect(step.elseSteps) }
                is Step.Repeat -> collect(step.steps)
                else -> Unit
            }
        } }
        collect(doc.steps); collect(doc.onError)
        MacroValidator.availableOutputs(doc, at.path).orEmpty().forEach { (name, outputFields) ->
            // The validator accepts any field of an http result; offer the two it has.
            val fields = outputFields ?: if (name in httpNames) setOf("status", "body") else emptySet()
            if (fields.isEmpty()) refs += RefChoice(RefGroup.PreviousStep, name, "{{$name}}")
            else fields.sorted().forEach { refs += RefChoice(RefGroup.PreviousStep, "$name.$it", "{{$name.$it}}") }
        }
    }
    listOf("trigger.text", "run.started_at", "run.id", "macro.name").forEach { refs += RefChoice(RefGroup.Built, it, "{{$it}}") }
    if (at?.list?.root == Root.ON_ERROR) refs += RefChoice(RefGroup.Built, "error.message", "{{error.message}}")
    // A name the engine's reference syntax does not accept (`old-foo`) cannot be used, so it is not offered.
    return refs.filter { isReference(it.template) }
}
