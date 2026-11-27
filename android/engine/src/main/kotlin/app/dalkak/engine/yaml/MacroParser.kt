package app.dalkak.engine.yaml

import app.dalkak.engine.model.*
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import org.snakeyaml.engine.v2.nodes.*
import java.util.Collections

internal const val MAX_DOCUMENT_BYTES = 256 * 1024

sealed interface ParseResult {
    data class Success(val document: MacroDoc) : ParseResult
    data class Failure(val errors: List<ParseError>) : ParseResult
}

/** Result of parsing a single YAML value (the block editor's raw-value input). */
sealed interface ValueResult {
    data class Success(val value: Any?) : ValueResult
    data class Failure(val message: String) : ValueResult
}

data class ParseError(val position: SourcePosition, val message: String, val path: String = "") {
    val line: Int get() = position.line
    val column: Int get() = position.column
}

private const val LIMIT_MESSAGE = "YAML 확장 또는 중첩이 너무 큽니다"
private const val SYNTAX_LEAD_IN = "YAML 문법을 확인하세요"

/**
 * The YAML library's own wording for a syntax error. Only wording made of fixed text and token
 * names passes; anything else is dropped, because the library quotes the document in some
 * messages (an undefined alias name, an unknown tag, an unexpected character) and that text can
 * be a secret variable's default. Line and column still say where the problem is.
 */
private val FIXED_SYNTAX_PROBLEMS = listOf(
    Regex("expected ',' or '[\\]\\}]', but got (<[a-z -]+>|[:,?\\[\\]\\{\\}-])"),
    Regex("expected <[a-z -]+>, but found '(<[a-z -]+>|[:,?\\[\\]\\{\\}-])'"),
    Regex("could not find expected ':'"),
    Regex("mapping values are not allowed here"),
    Regex("found unexpected end of stream"),
    Regex("did not find expected key"),
    Regex("expected the node content, but found '(<[a-z -]+>|[:,?\\[\\]\\{\\}-])'"),
)

internal fun syntaxMessage(problem: String?): String =
    if (problem != null && FIXED_SYNTAX_PROBLEMS.any { it.matches(problem) }) "$SYNTAX_LEAD_IN: $problem"
    else "$SYNTAX_LEAD_IN: 이 위치의 문법을 읽을 수 없습니다"

private const val CANONICAL_LIMIT_MESSAGE = "정규 형식이 256 KB 제한을 넘었습니다"

/** Only the engine's own fixed messages are passed on; a library exception's text may quote the document. */
private fun unreadableMessage(e: RuntimeException): String {
    val own = e.message?.takeIf { it == LIMIT_MESSAGE || it == CANONICAL_LIMIT_MESSAGE }
    return "YAML을 읽을 수 없습니다: ${own ?: "형식을 확인하세요"}"
}

/** Converts only YAML's standard scalar, sequence, and mapping nodes. */
class MacroParser {
    fun parse(text: String): ParseResult {
        val inputBytes = if (text.length > MAX_DOCUMENT_BYTES) Int.MAX_VALUE else text.toByteArray(Charsets.UTF_8).size
        if (inputBytes > MAX_DOCUMENT_BYTES) {
            return ParseResult.Failure(listOf(ParseError(SourcePosition(), "파일이 256 KB 제한을 넘었습니다")))
        }
        return try {
            Reader(inputBytes).parse(text)
        } catch (e: MarkedYamlEngineException) {
            val mark = e.problemMark.orElse(null)
            ParseResult.Failure(listOf(ParseError(
                SourcePosition((mark?.line ?: 0) + 1, (mark?.column ?: 0) + 1),
                syntaxMessage(e.problem)
            )))
        } catch (e: RuntimeException) {
            ParseResult.Failure(listOf(ParseError(SourcePosition(), unreadableMessage(e))))
        } catch (_: StackOverflowError) {
            ParseResult.Failure(listOf(ParseError(SourcePosition(), "YAML 중첩이 너무 깊습니다")))
        }
    }

    /** Parses one YAML value fragment with the same node rules and limits as a macro document. */
    fun parseValue(text: String): ValueResult {
        val inputBytes = if (text.length > MAX_DOCUMENT_BYTES) Int.MAX_VALUE else text.toByteArray(Charsets.UTF_8).size
        if (inputBytes > MAX_DOCUMENT_BYTES) return ValueResult.Failure("값이 256 KB 제한을 넘었습니다")
        return try {
            Reader(inputBytes).parseValue(text)
        } catch (e: MarkedYamlEngineException) {
            ValueResult.Failure(syntaxMessage(e.problem))
        } catch (e: RuntimeException) {
            ValueResult.Failure(unreadableMessage(e))
        } catch (_: StackOverflowError) {
            ValueResult.Failure("YAML 중첩이 너무 깊습니다")
        }
    }

    private class Reader(inputBytes: Int) {
        private val errors = mutableListOf<ParseError>()
        private val positions = linkedMapOf<String, SourcePosition>()
        /** Set while a variable's `default` is read: its diagnostics name no key or value, only this path (a secret's default must never be echoed). */
        private var defaultPath: String? = null
        private var visited = 0
        private var expansionBudget = inputBytes * 4
        private var positionBudget = inputBytes * 32
        private val settings = LoadSettings.builder()
            .setAllowDuplicateKeys(false)
            .setAllowRecursiveKeys(false)
            .setMaxAliasesForCollections(32)
            .setCodePointLimit(MAX_DOCUMENT_BYTES)
            .setUseMarks(true)
            .build()

        fun parseValue(text: String, checkRoundTrip: Boolean = true): ValueResult {
            val documents = Compose(settings).composeAllFromString(text).iterator()
            if (!documents.hasNext()) return ValueResult.Failure("값이 비어 있습니다")
            val root = documents.next()
            if (documents.hasNext()) return ValueResult.Failure("값은 하나만 넣을 수 있습니다")
            val value = value(root, "")
            errors.firstOrNull()?.let { return ValueResult.Failure(it.message) }
            // Same rule as a document: a value that cannot be written back in canonical form, or that
            // does not read back from it to the same value (the budgets follow the text's own size), is not accepted.
            val canonical = try {
                MacroWriter().writeValue(value)
            } catch (_: IllegalArgumentException) {
                return ValueResult.Failure("정규 형식이 256 KB 제한을 넘었습니다")
            }
            if (checkRoundTrip && canonical != text) {
                val reopened = try {
                    Reader(canonical.toByteArray(Charsets.UTF_8).size).parseValue(canonical, checkRoundTrip = false)
                } catch (_: RuntimeException) {
                    null
                }
                if (reopened !is ValueResult.Success || reopened.value != value) {
                    return ValueResult.Failure("정규 형식으로 쓴 값을 다시 읽을 수 없습니다")
                }
            }
            return ValueResult.Success(value)
        }

        fun parse(text: String, checkRoundTrip: Boolean = true): ParseResult {
            val documents = Compose(settings).composeAllFromString(text).iterator()
            if (!documents.hasNext()) return failure("YAML 문서가 비어 있습니다")
            val root = documents.next()
            if (documents.hasNext()) return failure("한 파일에는 매크로 하나만 넣을 수 있습니다")
            if (root !is MappingNode) {
                issue(root, "", "매크로 문서는 맵이어야 합니다")
                return ParseResult.Failure(errors)
            }
            val top = mapping(root, "", TOP_KEYS)
            requireField(top, "dalkak", "dalkak", root)
            val metadata = MacroMetadata(
                id = string(top["id"], "id") ?: "",
                name = string(top["name"], "name") ?: "",
                version = string(top["version"], "version") ?: "",
                description = string(top["description"], "description"),
                enabled = boolean(top["enabled"], "enabled") ?: true,
                formatVersion = int32(top["dalkak"], "dalkak") ?: 1,
                position = location(root)
            )
            val variables = frozenList(mapping(top["vars"], "vars").map { (name, node) ->
                val path = "vars.$name"
                val fields = mapping(node, path, setOf("type", "default", "secret"))
                val default = try {
                    defaultPath = "$path.default"
                    value(fields["default"], "$path.default")
                } finally {
                    defaultPath = null
                }
                VarDecl(name, string(fields["type"], "$path.type") ?: "", default,
                    boolean(fields["secret"], "$path.secret") ?: false, location(node))
            })
            val triggers = frozenList(items(top["when"], "when", Kind.TRIGGER).map { (id, params, pos) -> Trigger(id, params, pos) })
            val conditions = frozenList(items(top["if"], "if", Kind.CONDITION).map { (id, params, pos) -> Condition(id, params, pos) })
            val steps = steps(top["do"], "do")
            val onError = steps(top["on_error"], "on_error")
            val doc = MacroDoc(metadata, variables, triggers, conditions, steps, onError, frozenMap(positions))
            if (errors.isNotEmpty()) return ParseResult.Failure(errors)
            if (checkRoundTrip) {
                val canonical = MacroWriter().write(doc)
                if (canonical != text) {
                    val reopened = Reader(canonical.toByteArray(Charsets.UTF_8).size).parse(canonical, checkRoundTrip = false)
                    if (reopened !is ParseResult.Success || reopened.document != doc) {
                        return failure("정규 형식으로 저장한 문서를 다시 읽을 수 없습니다")
                    }
                }
            }
            return ParseResult.Success(doc)
        }

        private fun steps(node: Node?, path: String): List<Step> = frozenList(sequence(node, path).mapIndexedNotNull { index, item ->
            val itemPath = "$path[$index]"
            val outer = mapping(item, itemPath)
            if (outer.size != 1) {
                issue(item, itemPath, "단계는 타입 하나만 가진 맵이어야 합니다")
                return@mapIndexedNotNull null
            }
            val (id, bodyNode) = outer.entries.first()
            val pos = location(item)
            val bodyPath = itemPath
            when (id) {
                "if" -> {
                    val fields = mapping(bodyNode, bodyPath, setOf("cond", "then", "else"))
                    requireField(fields, "then", "$bodyPath.then", bodyNode)
                    Step.If(string(fields["cond"], "$bodyPath.cond") ?: "", steps(fields["then"], "$bodyPath.then"),
                        steps(fields["else"], "$bodyPath.else"), pos)
                }
                "repeat" -> {
                    val fields = mapping(bodyNode, bodyPath, setOf("times", "while", "do"))
                    requireField(fields, "do", "$bodyPath.do", bodyNode)
                    Step.Repeat(integer(fields["times"], "$bodyPath.times"), string(fields["while"], "$bodyPath.while"),
                        steps(fields["do"], "$bodyPath.do"), pos)
                }
                "call" -> {
                    val fields = mapping(bodyNode, bodyPath, setOf("macro", "args"))
                    Step.Call(string(fields["macro"], "$bodyPath.macro") ?: "", values(fields["args"], "$bodyPath.args"), pos)
                }
                "stop" -> {
                    mapping(bodyNode, bodyPath, emptySet())
                    Step.Stop(pos)
                }
                else -> {
                    val allowed = Registry.find(id, Kind.ACTION)?.parameters?.map { it.name }?.toSet()?.plus(COMMON_OPTIONS)
                    val fields = mapping(bodyNode, bodyPath, allowed)
                    Step.Action(id, frozenMap(fields.filterKeys { it !in COMMON_OPTIONS }.mapValues { (key, child) -> value(child, "$bodyPath.$key") }),
                        options(fields, bodyPath), pos)
                }
            }
        })

        private fun options(fields: Map<String, Node>, path: String): StepOptions {
            val retry = fields["retry"]?.let { node ->
                val config = mapping(node, "$path.retry", setOf("max", "backoff", "when_offline"))
                requireField(config, "max", "$path.retry.max", node)
                val offline = config["when_offline"]?.let { child ->
                    val text = string(child, "$path.retry.when_offline")
                    WhenOffline.of(text ?: "").also {
                        if (text != null && it == null) issue(child, "$path.retry.when_offline", "fail 또는 queue여야 합니다")
                    }
                }
                RetryPolicy(int32(config["max"], "$path.retry.max") ?: 0,
                    string(config["backoff"], "$path.retry.backoff") ?: "0ms", offline)
            }
            return StepOptions(string(fields["timeout"], "$path.timeout"), retry,
                string(fields["save_as"], "$path.save_as"), boolean(fields["continue_on_error"], "$path.continue_on_error") ?: false)
        }

        private fun items(node: Node?, path: String, kind: Kind): List<Triple<String, Map<String, Any?>, SourcePosition>> =
            sequence(node, path).mapIndexedNotNull { index, item ->
                val itemPath = "$path[$index]"
                val outer = mapping(item, itemPath)
                if (outer.size != 1) {
                    issue(item, itemPath, "항목은 타입 하나만 가진 맵이어야 합니다")
                    return@mapIndexedNotNull null
                }
                val (id, paramsNode) = outer.entries.first()
                val allowed = Registry.find(id, kind)?.parameters?.map { it.name }?.toSet()
                val params = mapping(paramsNode, itemPath, allowed)
                Triple(id, frozenMap(params.mapValues { (key, child) -> value(child, "$itemPath.$key") }), location(item))
            }

        private fun values(node: Node?, path: String): Map<String, Any?> = frozenMap(mapping(node, path).mapValues { (key, child) -> value(child, "$path.$key") })

        private fun requireField(fields: Map<String, Node>, key: String, path: String, node: Node) {
            if (key !in fields) issue(node, path, "필수 키 '$key'를 입력하세요")
        }

        private fun mapping(node: Node?, path: String, allowed: Set<String>? = null): Map<String, Node> {
            if (node == null || node is ScalarNode && node.tag == Tag.NULL) return emptyMap()
            recordPosition(path, node)
            if (node !is MappingNode) {
                issue(node, path, "맵 형식이어야 합니다")
                return emptyMap()
            }
            budget(node.value.size + 1)
            if (node.tag != Tag.MAP) issue(node, path, "허용되지 않은 YAML 태그입니다")
            val result = linkedMapOf<String, Node>()
            for (tuple in node.value) {
                val keyNode = tuple.keyNode
                if (keyNode !is ScalarNode || keyNode.tag != Tag.STR) {
                    issue(keyNode, path, "키는 문자열이어야 합니다")
                    continue
                }
                val key = keyNode.value
                budgetBytes(key)
                val keyPath = if (path.isEmpty()) key else "$path.$key"
                recordPosition(keyPath, keyNode)
                if (allowed != null && key !in allowed) issue(keyNode, keyPath, "알 수 없는 키 '$key'입니다")
                if (key in result) issue(keyNode, keyPath, if (defaultPath != null) "기본값에 중복된 키가 있습니다" else "중복된 키 '$key'입니다")
                result[key] = tuple.valueNode
            }
            return result
        }

        private fun sequence(node: Node?, path: String): List<Node> {
            if (node == null) return emptyList()
            recordPosition(path, node)
            if (node !is SequenceNode) {
                issue(node, path, "목록 형식이어야 합니다")
                return emptyList()
            }
            budget(node.value.size + 1)
            if (node.tag != Tag.SEQ) issue(node, path, "허용되지 않은 YAML 태그입니다")
            return node.value
        }

        private fun value(node: Node?, path: String, depth: Int = 0): Any? {
            if (node == null) return null
            recordPosition(path, node)
            budget(1)
            if (depth > 50) throw ParseLimitException()
            return when (node) {
                is ScalarNode -> {
                    budgetBytes(node.value)
                    when (node.tag) {
                        Tag.STR -> node.value
                        Tag.NULL -> null
                        Tag.BOOL -> when (node.value.lowercase()) {
                            "true" -> true
                            "false" -> false
                            else -> { issue(node, path, "참/거짓 형식을 확인하세요"); null }
                        }
                        Tag.INT -> node.value.replace("_", "").toLongOrNull().also { if (it == null) issue(node, path, "정수 형식을 확인하세요") }
                        Tag.FLOAT -> node.value.replace("_", "").toDoubleOrNull()?.takeIf { it.isFinite() }
                            .also { if (it == null) issue(node, path, "숫자 형식을 확인하세요") }
                        else -> { issue(node, path, "허용되지 않은 YAML 태그입니다"); null }
                    }
                }
                is SequenceNode -> {
                    if (node.tag != Tag.SEQ) issue(node, path, "허용되지 않은 YAML 태그입니다")
                    frozenList(node.value.mapIndexed { index, child -> value(child, "$path[$index]", depth + 1) })
                }
                is MappingNode -> frozenMap(mapping(node, path).mapValues { (key, child) -> value(child, "$path.$key", depth + 1) })
                else -> { issue(node, path, "허용되지 않은 YAML 값입니다"); null }
            }
        }

        private fun string(node: Node?, path: String): String? {
            if (node == null) return null
            val parsed = value(node, path)
            if (parsed !is String) issue(node, path, "문자열이어야 합니다")
            return parsed as? String
        }

        private fun boolean(node: Node?, path: String): Boolean? {
            if (node == null) return null
            val parsed = value(node, path)
            if (parsed !is Boolean) issue(node, path, "참/거짓이어야 합니다")
            return parsed as? Boolean
        }

        private fun integer(node: Node?, path: String): Long? {
            if (node == null) return null
            val parsed = value(node, path)
            if (parsed !is Long) issue(node, path, "정수여야 합니다")
            return parsed as? Long
        }

        private fun int32(node: Node?, path: String): Int? {
            val number = integer(node, path) ?: return null
            if (number < Int.MIN_VALUE.toLong() || number > Int.MAX_VALUE.toLong()) {
                issue(node!!, path, "정수 범위를 확인하세요")
                return null
            }
            return number.toInt()
        }

        private fun issue(node: Node, path: String, message: String) { errors += ParseError(location(node), message, defaultPath ?: path) }
        private fun failure(message: String) = ParseResult.Failure(listOf(ParseError(SourcePosition(), message)))
        private fun location(node: Node) = SourcePosition(node.startMark.map { it.line + 1 }.orElse(1), node.startMark.map { it.column + 1 }.orElse(1))
        private fun recordPosition(path: String, node: Node) {
            if (defaultPath != null && path != defaultPath) return
            if (path !in positions) {
                // Each expanded child stores its ancestor names again in its full path.
                positionBudget -= path.length
                if (positionBudget < 0) throw ParseLimitException()
            }
            positions[path] = location(node)
        }
        private fun budget(count: Int) {
            visited += count
            if (visited > 20_000) throw ParseLimitException()
            chargeExpanded(count)
        }
        private fun budgetBytes(value: String) {
            chargeExpanded(value.toByteArray(Charsets.UTF_8).size)
        }
        private fun chargeExpanded(size: Int) {
            expansionBudget -= size
            if (expansionBudget < 0) throw ParseLimitException()
        }
        private fun <T> frozenList(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
        private fun <K, V> frozenMap(values: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(values))

        private class ParseLimitException : RuntimeException(LIMIT_MESSAGE)

        private companion object {
            val TOP_KEYS = setOf("dalkak", "id", "name", "version", "description", "enabled", "vars", "when", "if", "do", "on_error")
            val COMMON_OPTIONS = setOf("timeout", "retry", "save_as", "continue_on_error")
        }
    }
}
