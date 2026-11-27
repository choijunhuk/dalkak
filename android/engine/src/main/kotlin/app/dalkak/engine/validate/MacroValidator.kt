package app.dalkak.engine.validate

import app.dalkak.engine.FORMAT_VERSION
import app.dalkak.engine.expr.Expressions
import app.dalkak.engine.expr.Templates
import app.dalkak.engine.model.Condition
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MAX_CALL_DEPTH
import app.dalkak.engine.model.MAX_REPEAT
import app.dalkak.engine.model.MAX_RETRIES
import app.dalkak.engine.model.MAX_RETRY_BACKOFF_MILLIS
import app.dalkak.engine.model.SourcePosition
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.WhenOffline
import app.dalkak.engine.model.durationMillis
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.NO_RETRY_ACTIONS
import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.registry.Risk
import app.dalkak.engine.registry.accepts
import app.dalkak.engine.spi.MacroLookup
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult

enum class Severity { ERROR, WARNING }

/**
 * What kind of problem an issue is, so callers can word it for their own screen without reading
 * [ValidationIssue.message]. [OTHER] is any problem without its own code.
 */
enum class IssueCode {
    OTHER, FORMAT_VERSION, ID_INVALID, ID_TOO_LONG, NAME_EMPTY, VERSION_EMPTY, WHEN_EMPTY, DO_EMPTY,
    VARIABLE_DUPLICATE, VARIABLE_NAME_INVALID, VARIABLE_TYPE_UNSUPPORTED, VARIABLE_DEFAULT_MISMATCH,
    VARIABLE_SECRET_NOT_STRING, SECRET_DEFAULT_EMPTY, SECRET_DEFAULT_SHORT, UNDECLARED_VARIABLE, VAR_SET_VALUE_MISMATCH,
    REPEAT_COUNT_OR_WHILE, REPEAT_TIMES_RANGE, CALL_SELF, CALL_ID_INVALID,
    RETRY_MAX_RANGE, RETRY_BACKOFF_RANGE, WHEN_OFFLINE_UNSUPPORTED, QUEUED_SAVE_AS, SAVE_AS_CLASH, SAVE_AS_INVALID, CREDENTIAL_UNPROTECTED,
    UNKNOWN_ITEM_TYPE, PARAM_REQUIRED, PARAM_UNKNOWN, PARAM_TYPE, PARAM_ELEMENTS, PARAM_CONSTRAINT,
    DURATION_INVALID, EXPRESSION_INVALID, EXPRESSION_QUOTED_TEMPLATE, TEMPLATE_INVALID,
    REF_UNDECLARED_VARIABLE, REF_FIELD_NEEDED, REF_UNDEFINED_SAVE_AS, REF_UNKNOWN_FIELD,
}

/**
 * [detail] is the one value the message is about, when there is one: the variable type for the
 * variable and var.set mismatch codes, the parameter type (`string`, `integer`, ...) for [IssueCode.PARAM_TYPE],
 * the unknown type id, or the reference text.
 */
data class ValidationIssue(
    val severity: Severity,
    val path: String,
    val position: SourcePosition,
    val message: String,
    val code: IssueCode = IssueCode.OTHER,
    val detail: String? = null,
) {
    val line: Int get() = position.line
    val column: Int get() = position.column
}

object MacroValidator {
    private val idPattern = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    private val namePattern = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val exactReference = Regex("^\\{\\{[\\t\\n\\u000B\\f\\r\\u001C-\\u001F \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]*[A-Za-z_][A-Za-z0-9_.]*[\\t\\n\\u000B\\f\\r\\u001C-\\u001F \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]*\\}\\}$")
    private val builtinRoots = setOf("vars", "trigger", "run", "macro", "error")

    /** True when the whole text is one `{{name}}` reference. The block editor uses the same rule as the validator. */
    fun isExactReference(value: String): Boolean = exactReference.matches(value)

    fun validate(text: String): List<ValidationIssue> = when (val parsed = MacroParser().parse(text)) {
        is ParseResult.Success -> validate(parsed.document)
        is ParseResult.Failure -> parsed.errors.map { ValidationIssue(Severity.ERROR, it.path, it.position, it.message) }
    }

    fun validate(doc: MacroDoc): List<ValidationIssue> = Inspector(doc).inspect()

    /**
     * The `save_as` names a step at [stepPath] (`do[2]`, `do[0].then[1]`, `on_error[0]`) may
     * reference, by the same rules [validate] applies: a name set in only one branch of an `if` is
     * not available after it, and a branch that ends in `stop` does not limit what follows. Steps
     * written after a `stop` are still inspected, so their `save_as` names are included for the steps
     * after them. Each name maps to its known output fields, or null when
     * any field is accepted. Null when no step is at [stepPath].
     */
    fun availableOutputs(doc: MacroDoc, stepPath: String): Map<String, Set<String>?>? =
        Inspector(doc, stepPath).apply { inspect() }.probed

    fun permissions(doc: MacroDoc): Set<String> = buildSet {
        doc.triggers.forEach { Registry.find(it.typeId, Kind.TRIGGER)?.requiredPermissions(it.parameters)?.let(::addAll) }
        doc.conditions.forEach { Registry.find(it.typeId, Kind.CONDITION)?.requiredPermissions(it.parameters)?.let(::addAll) }
        visitSteps(doc.steps) { step ->
            if (step is Step.Action) Registry.find(step.typeId, Kind.ACTION)?.requiredPermissions(step.parameters)?.let(::addAll)
        }
        visitSteps(doc.onError) { step ->
            if (step is Step.Action) Registry.find(step.typeId, Kind.ACTION)?.requiredPermissions(step.parameters)?.let(::addAll)
        }
    }

    suspend fun permissions(doc: MacroDoc, lookup: MacroLookup): Set<String> {
        val visited = mutableMapOf<String, Int>()
        val active = mutableSetOf<String>()
        val result = mutableSetOf<String>()

        suspend fun collect(macro: MacroDoc, depth: Int): Int {
            val id = macro.metadata.id
            val knownHeight = visited[id]
            require(depth + (knownHeight ?: 0) <= MAX_CALL_DEPTH) { "매크로 호출 깊이가 $MAX_CALL_DEPTH 단계를 넘었습니다: $id" }
            require(id !in active) { "매크로 호출이 순환합니다: $id" }
            if (knownHeight != null) return knownHeight
            active += id
            result += permissions(macro)
            val calls = mutableListOf<Step.Call>()
            visitSteps(macro.steps) { if (it is Step.Call) calls += it }
            visitSteps(macro.onError) { if (it is Step.Call) calls += it }
            var height = 0
            for (call in calls) {
                val target = lookup.find(call.macro)
                    ?: throw IllegalArgumentException("호출할 매크로를 찾을 수 없습니다: ${call.macro}")
                require(target.metadata.id == call.macro) { "호출한 매크로 id가 일치하지 않습니다: ${call.macro}" }
                height = maxOf(height, 1 + collect(target, depth + 1))
            }
            active -= id
            visited[id] = height
            return height
        }

        collect(doc, 0)
        return result
    }

    fun risk(doc: MacroDoc): Risk {
        var result = Risk.LOW
        doc.triggers.forEach { Registry.find(it.typeId, Kind.TRIGGER)?.risk?.let { risk -> if (risk.ordinal > result.ordinal) result = risk } }
        doc.conditions.forEach { Registry.find(it.typeId, Kind.CONDITION)?.risk?.let { risk -> if (risk.ordinal > result.ordinal) result = risk } }
        visitSteps(doc.steps) { step ->
            if (step is Step.Call) result = Risk.HIGH
            if (step is Step.Action) Registry.find(step.typeId, Kind.ACTION)?.risk?.let { risk -> if (risk.ordinal > result.ordinal) result = risk }
        }
        visitSteps(doc.onError) { step ->
            if (step is Step.Call) result = Risk.HIGH
            if (step is Step.Action) Registry.find(step.typeId, Kind.ACTION)?.risk?.let { risk -> if (risk.ordinal > result.ordinal) result = risk }
        }
        return result
    }

    private fun visitSteps(steps: List<Step>, visit: (Step) -> Unit) {
        steps.forEach { step ->
            visit(step)
            when (step) {
                is Step.If -> {
                    visitSteps(step.thenSteps, visit)
                    visitSteps(step.elseSteps, visit)
                }
                is Step.Repeat -> visitSteps(step.steps, visit)
                else -> Unit
            }
        }
    }

    private class Inspector(private val doc: MacroDoc, private val probePath: String? = null) {
        private val issues = mutableListOf<ValidationIssue>()
        var probed: Map<String, Set<String>?>? = null
            private set
        private val declared = doc.variables.map { it.name }.toSet()

        fun inspect(): List<ValidationIssue> {
            if (doc.metadata.formatVersion != FORMAT_VERSION) error("dalkak", doc.metadata.position, "지원하지 않는 형식 버전입니다: ${doc.metadata.formatVersion}", IssueCode.FORMAT_VERSION)
            if (!idPattern.matches(doc.metadata.id)) error("id", doc.metadata.position, "id는 소문자, 숫자, 하이픈만 사용할 수 있습니다.", IssueCode.ID_INVALID)
            if (doc.metadata.id.length > 64) error("id", doc.metadata.position, "id는 64자 이하여야 합니다.", IssueCode.ID_TOO_LONG)
            if (doc.metadata.name.isBlank()) error("name", doc.metadata.position, "name이 비어 있습니다.", IssueCode.NAME_EMPTY)
            if (doc.metadata.version.isBlank()) error("version", doc.metadata.position, "version이 비어 있습니다.", IssueCode.VERSION_EMPTY)
            if (doc.triggers.isEmpty()) error("when", doc.positions["when"] ?: doc.metadata.position, "when에는 트리거가 하나 이상 필요합니다.", IssueCode.WHEN_EMPTY)
            if (doc.steps.isEmpty()) error("do", doc.positions["do"] ?: doc.metadata.position, "do에는 단계가 하나 이상 필요합니다.", IssueCode.DO_EMPTY)

            val seenVariables = mutableSetOf<String>()
            doc.variables.forEach { variable ->
                val path = "vars.${variable.name}"
                if (!seenVariables.add(variable.name)) error(path, variable.position, "변수 이름이 중복됩니다: ${variable.name}", IssueCode.VARIABLE_DUPLICATE)
                if (!namePattern.matches(variable.name) || variable.name in builtinRoots) error(path, variable.position, "변수 이름은 영문자 또는 밑줄로 시작해야 하며 예약된 이름은 사용할 수 없습니다.", IssueCode.VARIABLE_NAME_INVALID)
                val parameterType = variableType(variable.type)
                if (parameterType == null) {
                    error("$path.type", variable.position, "지원하지 않는 변수 타입입니다: ${variable.type}", IssueCode.VARIABLE_TYPE_UNSUPPORTED, variable.type)
                } else if (variable.default != null && !parameterType.accepts(variable.default)) {
                    error("$path.default", variable.position, "기본값이 변수 타입 ${variable.type}과 맞지 않습니다.", IssueCode.VARIABLE_DEFAULT_MISMATCH, variable.type)
                }
                if (variable.secret && parameterType != ParameterType.STRING) {
                    error("$path.secret", variable.position, "비밀 변수는 string 타입이어야 합니다.", IssueCode.VARIABLE_SECRET_NOT_STRING)
                }
                val secretDefault = variable.default as? String
                if (variable.secret && secretDefault != null && secretDefault.codePointCount(0, secretDefault.length) < 4) {
                    val message = if (secretDefault.isEmpty()) "빈 비밀 기본값은 기록에서 마스킹되지 않습니다."
                        else "4자 미만의 비밀 기본값은 기록 값 전체가 일치할 때만 마스킹됩니다."
                    warning("$path.default", variable.position, message,
                        if (secretDefault.isEmpty()) IssueCode.SECRET_DEFAULT_EMPTY else IssueCode.SECRET_DEFAULT_SHORT)
                }
            }

            doc.triggers.forEachIndexed { index, trigger -> inspectItem(trigger.typeId, trigger.parameters, Kind.TRIGGER, "when[$index]", trigger.position, emptyMap()) }
            doc.conditions.forEachIndexed { index, condition -> inspectCondition(condition, "if[$index]") }
            inspectSteps(doc.steps, "do", emptyMap())
            inspectSteps(doc.onError, "on_error", emptyMap())
            inspectSmsLoop()
            return issues
        }

        /** A macro that answers every message with a message can answer the answers (another phone's auto reply, a service number). */
        private fun inspectSmsLoop() {
            var sends = false
            visitSteps(doc.steps) { if (it is Step.Action && it.typeId == "sms.send") sends = true }
            visitSteps(doc.onError) { if (it is Step.Action && it.typeId == "sms.send") sends = true }
            if (!sends) return
            doc.triggers.forEachIndexed { index, trigger ->
                if (trigger.typeId == "sms.received" && (trigger.parameters["from"] as? String).isNullOrBlank()) {
                    warning("when[$index]", trigger.position, "문자를 받으면 문자를 보내는 매크로는 서로 주고받기를 반복할 수 있어요. 받는 번호를 정해 주세요")
                }
            }
        }

        private fun inspectCondition(condition: Condition, path: String) {
            inspectItem(condition.typeId, condition.parameters, Kind.CONDITION, path, condition.position, emptyMap())
            if (condition.typeId == "expr") {
                val expression = condition.parameters["cond"]
                if (expression is String) checkExpression(expression, "$path.cond", condition.position, emptyMap())
            }
            if (condition.typeId == "var.equals") {
                val name = condition.parameters["name"]
                if (name is String && !name.contains("{{") && name !in declared) error("$path.name", condition.position, "선언되지 않은 변수입니다: $name", IssueCode.UNDECLARED_VARIABLE, name.toString())
            }
        }

        private fun inspectSteps(
            steps: List<Step>,
            prefix: String,
            available: Map<String, Set<String>?>,
        ): Map<String, Set<String>?>? {
            var current = available
            var canContinue = true
            steps.forEachIndexed { index, step ->
                val path = "$prefix[$index]"
                if (path == probePath) probed = current
                when (step) {
                    is Step.Action -> {
                        inspectItem(step.typeId, step.parameters, Kind.ACTION, path, step.position, current)
                        inspectOptions(step.options, path, step.position, step.typeId)
                        if (step.typeId == "http.request") inspectHttpCredentials(step, path)
                        if (step.typeId == "var.set") {
                            val name = step.parameters["name"]
                            val literalName = (name as? String)?.takeUnless { "{{" in it }
                            val declaration = doc.variables.firstOrNull { it.name == literalName }
                            if (literalName != null && declaration == null) error("$path.name", step.position, "선언되지 않은 변수입니다: $name", IssueCode.UNDECLARED_VARIABLE, name.toString())
                            val value = step.parameters["value"]
                            val declaredType = declaration?.type
                            val type = declaredType?.let(::variableType)
                            if (step.parameters.containsKey("value") && !(value is String && "{{" in value)
                                && type != null && !type.accepts(value)) {
                                error("$path.value", step.position, "값이 변수 타입 ${declaredType}과 맞지 않습니다.", IssueCode.VAR_SET_VALUE_MISMATCH, declaredType)
                            }
                        }
                        val saveAs = step.options.saveAs
                        if (saveAs != null && !step.options.continueOnError && validSaveAs(saveAs)) {
                            current = current + (saveAs to Registry.find(step.typeId, Kind.ACTION)?.outputFields)
                        } else if (saveAs != null && step.options.continueOnError && validSaveAs(saveAs) && saveAs in current) {
                            current = sharedOutputs(current, current + (saveAs to Registry.find(step.typeId, Kind.ACTION)?.outputFields))
                        }
                    }
                    is Step.If -> {
                        checkExpression(step.cond, "$path.cond", step.position, current)
                        val thenAvailable = inspectSteps(step.thenSteps, "$path.then", current)
                        val elseAvailable = inspectSteps(step.elseSteps, "$path.else", current)
                        when {
                            thenAvailable != null && elseAvailable != null -> current = sharedOutputs(thenAvailable, elseAvailable)
                            thenAvailable != null -> current = thenAvailable
                            elseAvailable != null -> current = elseAvailable
                            else -> canContinue = false
                        }
                    }
                    is Step.Repeat -> {
                        if ((step.times == null) == (step.whileCondition == null)) error(path, step.position, "repeat에는 times 또는 while 중 하나만 필요합니다.", IssueCode.REPEAT_COUNT_OR_WHILE)
                        if (step.times != null && step.times !in 0L..MAX_REPEAT.toLong()) error("$path.times", step.position, "repeat.times는 0부터 $MAX_REPEAT 사이여야 합니다.", IssueCode.REPEAT_TIMES_RANGE)
                        step.whileCondition?.let { checkExpression(it, "$path.while", step.position, current) }
                        val afterBody = inspectSteps(step.steps, "$path.do", current)
                        if ((step.times ?: 0) > 0) {
                            if (afterBody == null) canContinue = false else current = afterBody
                        } else if (step.whileCondition != null && afterBody != null) {
                            current = sharedOutputs(current, afterBody)
                        }
                    }
                    is Step.Call -> {
                        if (step.macro == doc.metadata.id) error("$path.macro", step.position, "매크로가 자신을 호출할 수 없습니다.", IssueCode.CALL_SELF)
                        if (!idPattern.matches(step.macro) || step.macro.length > 64) error("$path.macro", step.position, "호출할 매크로의 올바른 id를 입력하세요. (64자 이하)", IssueCode.CALL_ID_INVALID)
                        checkValue(step.args, "$path.args", step.position, current)
                    }
                    is Step.Stop -> canContinue = false
                }
            }
            return current.takeIf { canContinue }
        }

        private fun inspectOptions(options: StepOptions, path: String, fallback: SourcePosition, typeId: String) {
            options.timeout?.let { checkDuration(it, "$path.timeout", fallback, allowZero = false) }
            options.retry?.let { retry ->
                if (retry.whenOffline != null && typeId != "http.request") {
                    error("$path.retry.when_offline", fallback, "when_offline은 http.request에서만 쓸 수 있어요.", IssueCode.WHEN_OFFLINE_UNSUPPORTED)
                }
                if (retry.whenOffline == WhenOffline.QUEUE && options.saveAs != null) {
                    error("$path.save_as", fallback, "대기열로 보낸 요청은 응답을 다음 단계에 넘길 수 없어요", IssueCode.QUEUED_SAVE_AS)
                }
                if (typeId in NO_RETRY_ACTIONS && retry.max > 0) {
                    warning("$path.retry", fallback, "${typeId}는 같은 문자가 두 번 가지 않도록 다시 시도하지 않아요. retry는 무시돼요.")
                }
                if (retry.max !in 0..MAX_RETRIES) error("$path.retry.max", fallback, "retry.max는 0부터 $MAX_RETRIES 사이여야 합니다.", IssueCode.RETRY_MAX_RANGE)
                if (durationMillis(retry.backoff)?.let { it <= MAX_RETRY_BACKOFF_MILLIS } != true) {
                    error("$path.retry.backoff", fallback, "retry.backoff는 0ms부터 1h 사이여야 합니다.", IssueCode.RETRY_BACKOFF_RANGE)
                }
            }
            options.saveAs?.let { saveAs ->
                if (saveAs in declared) error("$path.save_as", fallback, "save_as 이름이 선언된 변수와 겹칩니다: $saveAs", IssueCode.SAVE_AS_CLASH, saveAs)
                else if (!validSaveAs(saveAs)) error("$path.save_as", fallback, "save_as는 영문자 또는 밑줄로 시작해야 하며 예약된 이름을 사용할 수 없습니다.", IssueCode.SAVE_AS_INVALID)
            }
        }

        private fun validSaveAs(name: String): Boolean = namePattern.matches(name) && name !in builtinRoots && name !in declared

        private fun inspectHttpCredentials(step: Step.Action, path: String) {
            val secretNames = doc.variables.filter { it.secret }.map { it.name }.toSet()
            fun referencesSecret(value: Any?): Boolean = (value as? String)?.let { text ->
                try {
                    Templates.references(text).any { reference ->
                        reference.startsWith("vars.") && reference.substringAfter("vars.") in secretNames
                    }
                } catch (_: IllegalArgumentException) {
                    false
                }
            } == true
            val message = "인증 정보는 secret: true로 표시한 변수에 넣으세요."
            (step.parameters["headers"] as? Map<*, *>)?.forEach { (name, value) ->
                val header = name as? String ?: return@forEach
                if (credentialLike(header) && !referencesSecret(value)) warning("$path.headers.$header", step.position, message, IssueCode.CREDENTIAL_UNPROTECTED)
            }
            val url = step.parameters["url"] as? String ?: return
            val query = url.substringBefore('#').substringAfter('?', "")
            query.split('&').forEach { parameter ->
                val key = try {
                    java.net.URLDecoder.decode(parameter.substringBefore('='), "UTF-8")
                } catch (_: IllegalArgumentException) {
                    return@forEach
                }
                val value = parameter.substringAfter('=', "")
                if (credentialLike(key) && value.isNotEmpty() && !referencesSecret(value)) {
                    warning("$path.url", step.position, message, IssueCode.CREDENTIAL_UNPROTECTED)
                }
            }
        }

        private fun credentialLike(name: String): Boolean {
            val lower = name.lowercase()
            return lower in setOf("authorization", "proxy-authorization", "cookie") ||
                listOf("token", "secret", "key", "password").any(lower::contains)
        }

        private fun sharedOutputs(
            first: Map<String, Set<String>?>,
            second: Map<String, Set<String>?>,
        ): Map<String, Set<String>?> = (first.keys intersect second.keys).associateWith { name ->
            val firstFields = first[name]
            val secondFields = second[name]
            if (firstFields != null && secondFields != null) firstFields intersect secondFields else null
        }

        private fun inspectItem(typeId: String, parameters: Map<String, Any?>, kind: Kind, path: String, fallback: SourcePosition, available: Map<String, Set<String>?>) {
            val definition = Registry.find(typeId, kind)
            if (definition == null) {
                error(path, fallback, "알 수 없는 ${kind.name.lowercase()} 타입입니다: $typeId", IssueCode.UNKNOWN_ITEM_TYPE, typeId)
                parameters.forEach { (name, value) -> checkValue(value, "$path.$name", fallback, available) }
                return
            }
            definition.parameters.forEach { spec ->
                if (spec.required && !parameters.containsKey(spec.name)) error("$path.${spec.name}", fallback, "필수 파라미터가 없습니다: ${spec.name}", IssueCode.PARAM_REQUIRED)
            }
            parameters.forEach { (name, value) ->
                val parameterPath = "$path.$name"
                val spec = definition.parameters.find { it.name == name }
                when {
                    spec == null -> error(parameterPath, fallback, "알 수 없는 파라미터입니다: $name", IssueCode.PARAM_UNKNOWN)
                    value is String && isExactReference(value) -> Unit
                    value is String && "{{" in value && spec.type in setOf(ParameterType.STRING, ParameterType.DURATION, ParameterType.ANY) -> Unit
                    !spec.type.accepts(value) -> error(parameterPath, fallback, "${name}의 타입이 ${spec.type.name.lowercase()}과 맞지 않습니다.", IssueCode.PARAM_TYPE, spec.type.name.lowercase())
                    spec.allowedElements != null && value is List<*> && value.any { element ->
                        element !is String || ("{{" !in element && element !in spec.allowedElements)
                    } -> error(parameterPath, fallback, "${name}은(는) ${spec.constraintDescription()} 값이어야 합니다.", IssueCode.PARAM_ELEMENTS)
                    hasTemplate(value) -> Unit
                    !spec.accepts(value) -> error(parameterPath, fallback,
                        "${name}은(는) ${spec.constraintDescription() ?: spec.type.name.lowercase()} 값이어야 합니다.", IssueCode.PARAM_CONSTRAINT)
                }
                if (!(kind == Kind.CONDITION && typeId == "expr" && name == "cond")) {
                    checkValue(value, parameterPath, fallback, available)
                }
            }
        }

        private fun isExactReference(value: String) = MacroValidator.isExactReference(value)

        private fun hasTemplate(value: Any?): Boolean = when (value) {
            is String -> "{{" in value
            is List<*> -> value.any(::hasTemplate)
            is Map<*, *> -> value.values.any(::hasTemplate)
            else -> false
        }

        private fun checkDuration(value: String, path: String, fallback: SourcePosition, allowZero: Boolean) {
            val millis = durationMillis(value)
            if (millis == null || (!allowZero && millis == 0L)) {
                error(path, fallback, "기간은 500ms, 15s, 5m, 2h 형식의 ${if (allowZero) "음수가 아닌" else "양수"} 값이어야 합니다.", IssueCode.DURATION_INVALID)
            }
        }

        private fun checkExpression(source: String, path: String, fallback: SourcePosition, available: Map<String, Set<String>?>) {
            try {
                val expression = Expressions.parse(source)
                expression.references.forEach { checkReference(it, path, fallback, available) }
                if (expression.quotedTemplate) warning(path, fallback, "조건식의 따옴표 안에 있는 {{ 참조는 치환되지 않습니다.", IssueCode.EXPRESSION_QUOTED_TEMPLATE)
            } catch (failure: IllegalArgumentException) {
                error(path, fallback, "조건식이 올바르지 않습니다: ${failure.message ?: "구문을 확인하세요."}", IssueCode.EXPRESSION_INVALID)
            }
        }

        private fun checkValue(value: Any?, path: String, fallback: SourcePosition, available: Map<String, Set<String>?>) {
            when (value) {
                is String -> try {
                    Templates.references(value).forEach { checkReference(it, path, fallback, available) }
                } catch (failure: IllegalArgumentException) {
                    error(path, fallback, "템플릿이 올바르지 않습니다: ${failure.message ?: "참조를 확인하세요."}", IssueCode.TEMPLATE_INVALID)
                }
                is Map<*, *> -> value.forEach { (key, nested) -> checkValue(nested, "$path.$key", fallback, available) }
                is List<*> -> value.forEachIndexed { index, nested -> checkValue(nested, "$path[$index]", fallback, available) }
                else -> Unit
            }
        }

        private fun checkReference(reference: String, path: String, fallback: SourcePosition, available: Map<String, Set<String>?>) {
            val root = reference.substringBefore('.')
            when {
                root == "vars" -> {
                    val name = reference.substringAfter('.', "").substringBefore('.')
                    if (name.isEmpty() || name !in declared) error(path, fallback, "선언되지 않은 변수를 참조합니다: $reference", IssueCode.REF_UNDECLARED_VARIABLE, reference)
                }
                root in builtinRoots -> if (!reference.contains('.')) error(path, fallback, "참조에 필드 이름이 필요합니다: $reference", IssueCode.REF_FIELD_NEEDED, reference)
                root !in available -> error(path, fallback, "아직 정의되지 않은 save_as 값을 참조합니다: $reference", IssueCode.REF_UNDEFINED_SAVE_AS, reference)
                reference.contains('.') && available[root] != null &&
                    reference.substringAfter('.').substringBefore('.') !in available.getValue(root)!! ->
                    error(path, fallback, "알 수 없는 출력 필드입니다: $reference", IssueCode.REF_UNKNOWN_FIELD, reference)
            }
        }

        private fun error(path: String, fallback: SourcePosition, message: String, code: IssueCode = IssueCode.OTHER, detail: String? = null) {
            issues += ValidationIssue(Severity.ERROR, path, doc.positions[path] ?: fallback, message, code, detail)
        }

        private fun warning(path: String, fallback: SourcePosition, message: String, code: IssueCode = IssueCode.OTHER, detail: String? = null) {
            issues += ValidationIssue(Severity.WARNING, path, doc.positions[path] ?: fallback, message, code, detail)
        }
    }
}

internal fun variableType(name: String): ParameterType? = when (name.lowercase()) {
    "string" -> ParameterType.STRING
    "integer" -> ParameterType.INTEGER
    "number" -> ParameterType.NUMBER
    "boolean" -> ParameterType.BOOLEAN
    "map" -> ParameterType.MAP
    "list" -> ParameterType.LIST
    else -> null
}
