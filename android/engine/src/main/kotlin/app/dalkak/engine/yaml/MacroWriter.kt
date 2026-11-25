package app.dalkak.engine.yaml

import app.dalkak.engine.model.*

/** Stable block YAML for block-editor saves. Source comments are intentionally omitted. */
class MacroWriter {
    fun writeForShare(document: MacroDoc): String = write(document.copy(
        variables = document.variables.map { if (it.secret) it.copy(default = null) else it },
    ))

    fun write(document: MacroDoc): String {
        return LimitedOutput().apply {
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
                    val name = quote(variable.name)
                    if (name.length > 1_024) {
                        appendLine("  ? $name")
                        appendLine("  :")
                    } else appendLine("  $name:")
                    field(4, "type", variable.type)
                    variable.default?.let { field(4, "default", it) }
                    if (variable.secret) field(4, "secret", true)
                }
            }
            items("when", document.triggers.map { it.typeId to it.parameters })
            items("if", document.conditions.map { it.typeId to it.parameters })
            steps("do", document.steps)
            steps("on_error", document.onError)
        }.toString()
    }

    private fun LimitedOutput.items(name: String, items: List<Pair<String, Map<String, Any?>>>) {
        if (items.isEmpty()) { field(0, name, emptyList<Any>()); return }
        appendLine("$name:")
        items.forEach { (type, params) -> item(2, type, params) }
    }

    private fun LimitedOutput.steps(name: String, steps: List<Step>) {
        if (steps.isEmpty()) { field(0, name, emptyList<Any>()); return }
        appendLine("$name:")
        steps.forEach { step(2, it) }
    }

    private fun LimitedOutput.step(indent: Int, step: Step) {
        when (step) {
            is Step.Action -> item(indent, step.typeId, step.parameters + options(step.options))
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

    private fun LimitedOutput.nestedSteps(indent: Int, name: String, steps: List<Step>) {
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

    private fun LimitedOutput.item(indent: Int, type: String, params: Map<String, Any?>) {
        val key = key(type)
        if (key.length > 1_024) {
            appendLine("${" ".repeat(indent)}- ? $key")
            if (params.isEmpty()) appendLine("${" ".repeat(indent + 2)}: {}")
            else {
                appendLine("${" ".repeat(indent + 2)}:")
                params.toSortedMap().forEach { (name, value) -> field(indent + 4, name, value) }
            }
            return
        }
        if (params.isEmpty()) { appendLine("${" ".repeat(indent)}- $key: {}"); return }
        appendLine("${" ".repeat(indent)}- $key:")
        params.toSortedMap().forEach { (key, value) -> field(indent + 4, key, value) }
    }

    private fun LimitedOutput.field(indent: Int, key: String, value: Any?) {
        val spaces = " ".repeat(indent)
        val quoted = key(key)
        if (quoted.length > 1_024) {
            appendLine("$spaces? $quoted")
            append("$spaces: ")
        } else append("$spaces$quoted: ")
        scalar(value)
        appendLine()
    }

    private fun key(value: String): String =
        if (plainKey.matches(value) && value.lowercase() !in reservedKeys) value else quote(value)

    private fun LimitedOutput.scalar(value: Any?) {
        when (value) {
            null -> append("null")
            is String -> append(quote(value))
            is Boolean, is Number -> append(value.toString())
            is Map<*, *> -> {
                append('{')
                value.entries.sortedBy { it.key.toString() }.forEachIndexed { index, (key, child) ->
                    if (index > 0) append(", ")
                    val quoted = quote(key.toString())
                    if (quoted.length > 1_024) append("? ")
                    append(quoted).append(": ")
                    scalar(child)
                }
                append('}')
            }
            is List<*> -> {
                append('[')
                value.forEachIndexed { index, child ->
                    if (index > 0) append(", ")
                    scalar(child)
                }
                append(']')
            }
            else -> append(quote(value.toString()))
        }
    }

    private fun quote(value: String): String {
        require(value.length <= MAX_DOCUMENT_BYTES) { "정규 형식이 256 KB 제한을 넘었습니다" }
        val doubleQuoted = doubleQuote(value)
        val singleQuoted = if (singleQuotedPrintable(value)) "'${value.replace("'", "''")}'" else null
        return if (singleQuoted != null && singleQuoted.length < doubleQuoted.length) singleQuoted else doubleQuoted
    }

    private fun singleQuotedPrintable(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (Character.isHighSurrogate(char) && value.getOrNull(index + 1)?.let(Character::isLowSurrogate) == true) {
                index += 2
                continue
            }
            if (char.code !in 0x20..0x7e && char.code !in 0xa0..0xd7ff && char.code !in 0xe000..0xfffd ||
                char == '\u2028' || char == '\u2029') return false
            index++
        }
        return true
    }

    private fun doubleQuote(value: String): String = buildString {
        append('"')
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (Character.isHighSurrogate(char) && value.getOrNull(index + 1)?.let(Character::isLowSurrogate) == true) {
                append(char)
                append(value[index + 1])
                index += 2
                continue
            }
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 0x20 || char.code in 0x7f..0x9f ||
                    char.code in 0xd800..0xdfff || char.code in 0xfffe..0xffff ||
                    char == '\u2028' || char == '\u2029') {
                    append("\\u%04X".format(char.code))
                } else {
                    append(char)
                }
            }
            index++
        }
        append('"')
    }

    private companion object {
        val plainKey = Regex("[A-Za-z_][A-Za-z0-9_.-]*")
        val reservedKeys = setOf("true", "false", "null")
    }

    private class LimitedOutput : Appendable {
        private val output = StringBuilder()
        private var bytes = 0
        private var highSurrogate = false

        override fun append(value: CharSequence?): LimitedOutput = append(value, 0, value?.length ?: 4)

        override fun append(value: CharSequence?, start: Int, end: Int): LimitedOutput {
            val text = value ?: "null"
            for (index in start until end) {
                val char = text[index]
                if (highSurrogate) {
                    bytes += if (Character.isLowSurrogate(char)) 4 else 1
                    highSurrogate = false
                    if (Character.isLowSurrogate(char)) {
                        require(bytes <= MAX_DOCUMENT_BYTES) { "정규 형식이 256 KB 제한을 넘었습니다" }
                        continue
                    }
                }
                when {
                    Character.isHighSurrogate(char) -> highSurrogate = true
                    char.code <= 0x7f || Character.isLowSurrogate(char) -> bytes++
                    char.code <= 0x7ff -> bytes += 2
                    else -> bytes += 3
                }
                require(bytes + (if (highSurrogate) 1 else 0) <= MAX_DOCUMENT_BYTES) {
                    "정규 형식이 256 KB 제한을 넘었습니다"
                }
            }
            output.append(text, start, end)
            return this
        }

        override fun append(value: Char): LimitedOutput = append(value.toString())

        override fun toString(): String = output.toString()
    }
}
