package app.dalkak.engine.expr

import java.math.BigDecimal

private val referenceName = Regex("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)*")
private const val MAX_INPUT_LENGTH = 16_384
private const val MAX_NESTING = 64

/** Interpolates only references from the original text. Resolved values are never scanned again. */
object Templates {
    fun references(template: String): List<String> = parts(template).mapNotNull { it.reference }

    fun render(template: String, resolve: (String) -> Any?): String =
        parts(template).joinToString("") { part ->
            part.reference?.let { resolve(it)?.toString() ?: "" } ?: part.text
        }

    /**
     * Rewrites the reference names in [template]; [rename] returns the new name or null to keep it.
     * Text outside `{{ }}` and the spacing inside them stay as written. Throws on a template that
     * [references] would reject.
     */
    fun mapReferences(template: String, rename: (String) -> String?): String =
        parts(template).joinToString("") { part ->
            val name = part.reference ?: return@joinToString part.text
            val replacement = rename(name) ?: return@joinToString part.raw
            renameInside(part.raw, name, replacement)
        }

    fun resolve(value: Any?, lookup: (String) -> Any?): Any? = resolve(value, lookup, 0)

    private fun resolve(value: Any?, lookup: (String) -> Any?, depth: Int): Any? {
        require(depth <= MAX_NESTING) { "Template nesting exceeds $MAX_NESTING levels" }
        return when (value) {
            is String -> {
                val parsed = parts(value)
                if (parsed.size == 1 && parsed[0].reference != null) {
                    lookup(parsed[0].reference!!)
                } else {
                    parsed.joinToString("") { part ->
                        part.reference?.let { lookup(it)?.toString() ?: "" } ?: part.text
                    }
                }
            }
            is Map<*, *> -> value.mapValues { (_, entry) -> resolve(entry, lookup, depth + 1) }
            is List<*> -> value.map { resolve(it, lookup, depth + 1) }
            else -> value
        }
    }

    private data class Part(val text: String = "", val reference: String? = null, val raw: String = "")

    private fun parts(template: String): List<Part> {
        require(template.length <= MAX_INPUT_LENGTH) { "Template exceeds $MAX_INPUT_LENGTH characters" }
        val result = mutableListOf<Part>()
        var cursor = 0
        while (cursor < template.length) {
            val open = template.indexOf("{{", cursor)
            if (open < 0) {
                result += Part(text = template.substring(cursor))
                break
            }
            if (open > cursor) result += Part(text = template.substring(cursor, open))
            val close = template.indexOf("}}", open + 2)
            require(close >= 0) { "Unclosed '{{' at column ${open + 1}" }
            val name = template.substring(open + 2, close).trim()
            require(referenceName.matches(name)) { "Invalid reference '$name' at column ${open + 1}" }
            result += Part(reference = name, raw = template.substring(open, close + 2))
            cursor = close + 2
        }
        if (result.isEmpty()) result += Part(text = "")
        return result
    }
}

/** [raw] is `{{ name }}` as written; swaps [name] for [replacement] and keeps the spacing. */
internal fun renameInside(raw: String, name: String, replacement: String): String {
    val inner = raw.substring(2, raw.length - 2)
    val lead = inner.length - inner.trimStart().length
    return "{{" + inner.substring(0, lead) + replacement + inner.substring(lead + name.length) + "}}"
}

interface Expression {
    val references: List<String>
    val quotedTemplate: Boolean get() = false
    fun evaluate(resolve: (String) -> Any?): Boolean
}

/** Parses the expression before any caller-controlled reference values are read. */
object Expressions {
    /**
     * Rewrites only the `{{ }}` reference tokens of [source]; [rename] returns the new name or null
     * to keep it. Quoted text, numbers and operators stay as written, so a `'{{vars.a}}'` string
     * literal is never touched. Throws when [source] does not tokenize.
     */
    fun mapReferences(source: String, rename: (String) -> String?): String {
        require(source.length <= MAX_INPUT_LENGTH) { "Expression exceeds $MAX_INPUT_LENGTH characters" }
        val out = StringBuilder()
        var cursor = 0
        for (token in Parser(source).referenceTokens()) {
            val start = token.column - 1
            val replacement = rename(token.text) ?: continue
            out.append(source, cursor, start).append(renameInside(source.substring(start, token.end), token.text, replacement))
            cursor = token.end
        }
        return out.append(source, cursor, source.length).toString()
    }

    fun parse(source: String): Expression {
        require(source.length <= MAX_INPUT_LENGTH) { "Expression exceeds $MAX_INPUT_LENGTH characters" }
        val parser = Parser(source)
        val root = parser.parse()
        return object : Expression {
            override val references: List<String> = parser.references.toList()
            override val quotedTemplate: Boolean = parser.quotedTemplate
            override fun evaluate(resolve: (String) -> Any?): Boolean = truthy(root.eval(resolve))
        }
    }
}

private sealed interface Node {
    fun eval(resolve: (String) -> Any?): Any?
}

private class Literal(private val value: Any?) : Node {
    override fun eval(resolve: (String) -> Any?): Any? = value
}

private class Ref(private val name: String) : Node {
    override fun eval(resolve: (String) -> Any?): Any? = resolve(name)
}

private class Unary(private val operand: Node) : Node {
    override fun eval(resolve: (String) -> Any?): Any? = !truthy(operand.eval(resolve))
}

private class Binary(private val operator: String, private val left: Node, private val right: Node) : Node {
    override fun eval(resolve: (String) -> Any?): Any? = when (operator) {
        "and" -> truthy(left.eval(resolve)) && truthy(right.eval(resolve))
        "or" -> truthy(left.eval(resolve)) || truthy(right.eval(resolve))
        else -> compare(operator, left.eval(resolve), right.eval(resolve))
    }
}

private fun truthy(value: Any?): Boolean = when (value) {
    null, false -> false
    is Number -> value.toDouble() != 0.0
    is String -> value.isNotEmpty()
    else -> true
}

internal fun valuesEqual(left: Any?, right: Any?): Boolean = when {
    left is Number && right is Number -> numberOrder(left, right) == 0
    else -> left == right
}

private fun numberOrder(left: Number, right: Number): Int? = runCatching {
    BigDecimal(left.toString()).compareTo(BigDecimal(right.toString()))
}.getOrNull()

private fun compare(operator: String, left: Any?, right: Any?): Boolean {
    return when (operator) {
        "==" -> valuesEqual(left, right)
        "!=" -> !valuesEqual(left, right)
        "contains" -> when (left) {
            is String -> right is String && left.contains(right)
            is Collection<*> -> left.any { valuesEqual(it, right) }
            is Map<*, *> -> left.keys.any { valuesEqual(it, right) }
            else -> false
        }
        else -> {
            val ordering = when {
                left is Number && right is Number -> numberOrder(left, right)
                left is String && right is String -> left.compareTo(right)
                else -> null
            } ?: return false
            when (operator) {
                "<" -> ordering < 0
                "<=" -> ordering <= 0
                ">" -> ordering > 0
                ">=" -> ordering >= 0
                else -> error("Invalid comparison operator")
            }
        }
    }
}

private data class Token(val type: String, val text: String, val column: Int, val end: Int = 0)

private class Parser(private val source: String) {
    val references = linkedSetOf<String>()
    var quotedTemplate = false
        private set
    private val tokens = tokenize(source)
    private var index = 0
    private var depth = 0

    fun referenceTokens(): List<Token> = tokens.filter { it.type == "ref" }

    fun parse(): Node {
        val root = parseOr()
        if (peek().type != "end") fail("Unexpected '${peek().text}'", peek())
        return root
    }

    private fun parseOr(): Node {
        var result = parseAnd()
        while (accept("or")) result = Binary("or", result, parseAnd())
        return result
    }

    private fun parseAnd(): Node {
        var result = parseNot()
        while (accept("and")) result = Binary("and", result, parseNot())
        return result
    }

    private fun parseComparison(): Node {
        var result = parsePrimary()
        val operator = peek().type
        if (operator in setOf("==", "!=", "<", "<=", ">", ">=", "contains")) {
            index++
            result = Binary(operator, result, parsePrimary())
        }
        return result
    }

    private fun parseNot(): Node {
        if (!accept("not")) return parseComparison()
        require(++depth <= MAX_NESTING) { "Expression nesting exceeds $MAX_NESTING levels" }
        val result = Unary(parseNot())
        depth--
        return result
    }

    private fun parsePrimary(): Node {
        val token = tokens[index++]
        return when (token.type) {
            "ref" -> Ref(token.text).also { references += token.text }
            "string" -> Literal(token.text)
            "number" -> Literal(BigDecimal(token.text))
            "true" -> Literal(true)
            "false" -> Literal(false)
            "null" -> Literal(null)
            "(" -> {
                require(++depth <= MAX_NESTING) { "Expression nesting exceeds $MAX_NESTING levels" }
                val nested = parseOr()
                expect(")")
                depth--
                nested
            }
            else -> fail("Expected a value", token)
        }
    }

    private fun expect(type: String) {
        if (!accept(type)) fail("Expected '$type'", peek())
    }

    private fun accept(type: String): Boolean {
        if (peek().type != type) return false
        index++
        return true
    }

    private fun peek(): Token = tokens[index]

    private fun fail(message: String, token: Token): Nothing =
        throw IllegalArgumentException("$message at column ${token.column}")

    private fun tokenize(input: String): List<Token> {
        val result = mutableListOf<Token>()
        var cursor = 0
        while (cursor < input.length) {
            if (input[cursor].isWhitespace()) {
                cursor++
                continue
            }
            val start = cursor
            when {
                input.startsWith("{{", cursor) -> {
                    val close = input.indexOf("}}", cursor + 2)
                    require(close >= 0) { "Unclosed '{{' at column ${start + 1}" }
                    val name = input.substring(cursor + 2, close).trim()
                    require(referenceName.matches(name)) { "Invalid reference '$name' at column ${start + 1}" }
                    result += Token("ref", name, start + 1, close + 2)
                    cursor = close + 2
                }
                input[cursor] == '"' || input[cursor] == '\'' -> {
                    val quote = input[cursor++]
                    val text = StringBuilder()
                    var closed = false
                    while (cursor < input.length) {
                        val char = input[cursor++]
                        if (char == quote) {
                            closed = true
                            break
                        }
                        if (char == '\\') {
                            require(cursor < input.length) { "Unclosed string at column ${start + 1}" }
                            val escaped = input[cursor++]
                            text.append(when (escaped) {
                                'n' -> '\n'
                                'r' -> '\r'
                                't' -> '\t'
                                '\\', '"', '\'' -> escaped
                                else -> throw IllegalArgumentException("Invalid escape at column $cursor")
                            })
                        } else text.append(char)
                    }
                    require(closed) { "Unclosed string at column ${start + 1}" }
                    if ("{{" in text) quotedTemplate = true
                    result += Token("string", text.toString(), start + 1)
                }
                input[cursor].isDigit() || (input[cursor] == '-' && input.getOrNull(cursor + 1)?.isDigit() == true) -> {
                    val match = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?").find(input, cursor)
                    require(match != null && match.range.first == cursor) { "Invalid number at column ${start + 1}" }
                    result += Token("number", match.value, start + 1)
                    cursor += match.value.length
                }
                input[cursor].isLetter() -> {
                    while (cursor < input.length && (input[cursor].isLetterOrDigit() || input[cursor] == '_')) cursor++
                    val word = input.substring(start, cursor)
                    require(word in setOf("and", "or", "not", "contains", "true", "false", "null")) {
                        "Unknown word '$word' at column ${start + 1}; quote string values"
                    }
                    result += Token(word, word, start + 1)
                }
                else -> {
                    val operator = listOf("==", "!=", "<=", ">=", "<", ">", "(", ")").firstOrNull {
                        input.startsWith(it, cursor)
                    } ?: throw IllegalArgumentException("Unexpected '${input[cursor]}' at column ${start + 1}")
                    result += Token(operator, operator, start + 1)
                    cursor += operator.length
                }
            }
            require(result.size <= 512) { "Expression exceeds 512 tokens" }
        }
        result += Token("end", "", input.length + 1)
        return result
    }
}
