package app.dalkak.engine.yaml

import app.dalkak.engine.model.*

/** Stable block YAML for block-editor saves. Source comments are intentionally omitted. */
class MacroWriter {
    fun writeForShare(document: MacroDoc): String = write(document.copy(
        variables = document.variables.map { if (it.secret) it.copy(default = null) else it },
    ))

    fun write(document: MacroDoc): String = buildString {
        val metadata = document.metadata
        field(0, "dalkak", metadata.formatVersion.toLong())
        field(0, "id", metadata.id)
        field(0, "name", metadata.name)
        field(0, "version", metadata.version)
        metadata.description?.let { field(0, "description", it) }
        field(0, "enabled", metadata.enabled)
        if (document.variables.isEmpty()) field(0, "vars", emptyMap<String, Any?>())
        else {
            appendLine("vars:")
            document.variables.forEach { variable ->
                appendLine("  ${quote(variable.name)}:")
                field(4, "type", variable.type)
                variable.default?.let { field(4, "default", it) }
                if (variable.secret) field(4, "secret", true)
            }
        }
        items("when", document.triggers.map { it.typeId to it.parameters })
        items("if", document.conditions.map { it.typeId to it.parameters })
        steps("do", document.steps)
        steps("on_error", document.onError)
    }

    private fun StringBuilder.items(name: String, items: List<Pair<String, Map<String, Any?>>>) {
        if (items.isEmpty()) { field(0, name, emptyList<Any>()); return }
        appendLine("$name:")
        items.forEach { (type, params) -> item(2, type, params) }
    }

    private fun StringBuilder.steps(name: String, steps: List<Step>) {
        if (steps.isEmpty()) { field(0, name, emptyList<Any>()); return }
        appendLine("$name:")
        steps.forEach { step(2, it) }
    }

    private fun StringBuilder.step(indent: Int, step: Step) {
        when (step) {
            is Step.Action -> item(indent, step.typeId, step.parameters + options(step.options))
            is Step.Wait -> item(indent, "wait", mapOf("for" to step.duration) + options(step.options))
            is Step.Stop -> item(indent, "stop", emptyMap())
            is Step.Call -> item(indent, "call", mapOf("macro" to step.macro, "args" to step.args))
            is Step.If -> {
                appendLine("${" ".repeat(indent)}- if:")
                field(indent + 4, "cond", step.cond)
                nestedSteps(indent + 4, "then", step.thenSteps)
                nestedSteps(indent + 4, "else", step.elseSteps)
            }
            is Step.Repeat -> {
                appendLine("${" ".repeat(indent)}- repeat:")
                step.times?.let { field(indent + 4, "times", it) }
                step.whileCondition?.let { field(indent + 4, "while", it) }
                nestedSteps(indent + 4, "do", step.steps)
            }
        }
    }

    private fun StringBuilder.nestedSteps(indent: Int, name: String, steps: List<Step>) {
        if (steps.isEmpty()) { field(indent, name, emptyList<Any>()); return }
        appendLine("${" ".repeat(indent)}$name:")
        steps.forEach { step(indent + 2, it) }
    }

    private fun options(options: StepOptions): Map<String, Any?> = buildMap {
        options.timeout?.let { put("timeout", it) }
        options.retry?.let { put("retry", mapOf("max" to it.max, "backoff" to it.backoff)) }
        options.saveAs?.let { put("save_as", it) }
        if (options.continueOnError) put("continue_on_error", true)
    }

    private fun StringBuilder.item(indent: Int, type: String, params: Map<String, Any?>) {
        val key = key(type)
        if (params.isEmpty()) { appendLine("${" ".repeat(indent)}- $key: {}"); return }
        appendLine("${" ".repeat(indent)}- $key:")
        params.toSortedMap().forEach { (key, value) -> field(indent + 4, key, value) }
    }

    private fun StringBuilder.field(indent: Int, key: String, value: Any?) {
        appendLine("${" ".repeat(indent)}${key(key)}: ${scalar(value)}")
    }

    private fun key(value: String): String =
        if (plainKey.matches(value) && value.lowercase() !in reservedKeys) value else quote(value)

    private fun scalar(value: Any?): String = when (value) {
        null -> "null"
        is String -> quote(value)
        is Boolean, is Number -> value.toString()
        is Map<*, *> -> value.entries.sortedBy { it.key.toString() }
            .joinToString(", ", "{", "}") { (key, child) -> "${quote(key.toString())}: ${scalar(child)}" }
        is List<*> -> value.joinToString(", ", "[", "]") { scalar(it) }
        else -> quote(value.toString())
    }

    private fun quote(value: String): String = buildString {
        append('"')
        value.forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 0x20 || char.code in 0x7f..0x9f || char == '\u2028' || char == '\u2029') {
                    append("\\u%04x".format(char.code))
                } else {
                    append(char)
                }
            }
        }
        append('"')
    }

    private companion object {
        val plainKey = Regex("[A-Za-z_][A-Za-z0-9_.-]*")
        val reservedKeys = setOf("true", "false", "null")
    }
}
