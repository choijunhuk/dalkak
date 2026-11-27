package app.dalkak.engine.yaml

import app.dalkak.engine.model.*

/** Stable block YAML for block-editor saves. Source comments are intentionally omitted. */
class MacroWriter {
    fun writeForShare(document: MacroDoc): String = write(document.copy(
        variables = document.variables.map { if (it.secret) it.copy(default = null) else it },
    ))

    /** One value in single-line flow form, e.g. `{a: 1}`. Round-trips through `MacroParser.parseValue`. */
    fun writeValue(value: Any?): String = LimitedOutput().apply { scalar(value) }.toString()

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
                    val quote = quotation(variable.name)
                    if (quote.length > 1_024) {
                        append("  ? ").appendQuoted(variable.name, quote)
                        appendLine()
                        appendLine("  :")
                    } else {
                        append("  ").appendQuoted(variable.name, quote)
                        appendLine(":")
                    }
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
        options.retry?.let { put("retry", buildMap {
            put("max", it.max)
            put("backoff", it.backoff)
            it.whenOffline?.let { offline -> put("when_offline", offline.id) }
        }) }
        options.saveAs?.let { put("save_as", it) }
        if (options.continueOnError) put("continue_on_error", true)
    }

    private fun LimitedOutput.item(indent: Int, type: String, params: Map<String, Any?>) {
        val quote = keyQuotation(type)
        append(" ".repeat(indent)).append("- ")
        if ((quote?.length ?: type.length) > 1_024) {
            append("? ").appendKey(type, quote)
            appendLine()
            if (params.isEmpty()) appendLine("${" ".repeat(indent + 2)}: {}")
            else {
                appendLine("${" ".repeat(indent + 2)}:")
                params.toSortedMap().forEach { (name, value) -> field(indent + 4, name, value) }
            }
            return
        }
        appendKey(type, quote)
        if (params.isEmpty()) { appendLine(": {}"); return }
        appendLine(":")
        params.toSortedMap().forEach { (key, value) -> field(indent + 4, key, value) }
    }

    private fun LimitedOutput.field(indent: Int, key: String, value: Any?) {
        val spaces = " ".repeat(indent)
        val quote = keyQuotation(key)
        append(spaces)
        if ((quote?.length ?: key.length) > 1_024) {
            append("? ").appendKey(key, quote)
            appendLine()
            append("$spaces: ")
        } else appendKey(key, quote).append(": ")
        scalar(value)
        appendLine()
    }

    private fun keyQuotation(value: String): Quotation? =
        if (plainKey.matches(value) && value.lowercase() !in reservedKeys) null else quotation(value)

    private fun LimitedOutput.appendKey(value: String, quote: Quotation?): LimitedOutput =
        if (quote == null) append(value) else appendQuoted(value, quote)

    private fun LimitedOutput.scalar(value: Any?) {
        when (value) {
            null -> append("null")
            is String -> appendQuoted(value, quotation(value))
            is Boolean, is Number -> append(value.toString())
            is Map<*, *> -> {
                append('{')
                value.entries.sortedBy { it.key.toString() }.forEachIndexed { index, (key, child) ->
                    if (index > 0) append(", ")
                    val name = key.toString()
                    val quote = quotation(name)
                    if (quote.length > 1_024) append("? ")
                    appendQuoted(name, quote).append(": ")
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
            else -> {
                val text = value.toString()
                appendQuoted(text, quotation(text))
            }
        }
    }

    private data class Quotation(val single: Boolean, val length: Int)

    private fun quotation(value: String): Quotation {
        require(value.length <= MAX_DOCUMENT_BYTES) { "정규 형식이 256 KB 제한을 넘었습니다" }
        var singleLength = value.length + 2
        var doubleLength = singleLength
        var singleAllowed = true
        var index = 0
        while (index < value.length) {
            if (value.hasSurrogatePairAt(index)) {
                index += 2
                continue
            }
            val char = value[index++]
            val escape = doubleEscape(char)
            if (escape != null) {
                doubleLength += if (escape == UNICODE_ESCAPE) 5 else 1
                if (char != '"' && char != '\\') singleAllowed = false
            }
            if (char == '\'') singleLength++
        }
        return if (singleAllowed && singleLength < doubleLength) Quotation(true, singleLength)
        else Quotation(false, doubleLength)
    }

    private fun LimitedOutput.appendQuoted(value: String, quote: Quotation): LimitedOutput {
        val delimiter = if (quote.single) '\'' else '"'
        append(delimiter)
        var literalStart = 0
        var index = 0
        while (index < value.length) {
            val char = value[index++]
            if (value.hasSurrogatePairAt(index - 1)) {
                index++
                continue
            }
            val escape = if (quote.single) "''".takeIf { char == '\'' } else doubleEscape(char)
            if (escape != null) {
                append(value, literalStart, index - 1)
                append(escape)
                if (escape == UNICODE_ESCAPE) {
                    for (shift in 12 downTo 0 step 4) append(HEX[(char.code shr shift) and 0xf])
                }
                literalStart = index
            }
        }
        return append(value, literalStart, value.length).append(delimiter)
    }

    private fun String.hasSurrogatePairAt(index: Int): Boolean =
        Character.isHighSurrogate(this[index]) && index < lastIndex && Character.isLowSurrogate(this[index + 1])

    private fun doubleEscape(char: Char): String? = when (char) {
        '"' -> "\\\""
        '\\' -> "\\\\"
        '\n' -> "\\n"
        '\r' -> "\\r"
        '\t' -> "\\t"
        else -> if (char.code < 0x20 || char.code in 0x7f..0x9f ||
            char.code in 0xd800..0xdfff || char.code in 0xfffe..0xffff ||
            char == '\u2028' || char == '\u2029') UNICODE_ESCAPE else null
    }

    private companion object {
        const val UNICODE_ESCAPE = "\\u"
        const val HEX = "0123456789ABCDEF"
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
