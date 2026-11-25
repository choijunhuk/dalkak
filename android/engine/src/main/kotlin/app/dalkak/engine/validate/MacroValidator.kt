package app.dalkak.engine.validate

import app.dalkak.engine.FORMAT_VERSION
import app.dalkak.engine.expr.Expressions
import app.dalkak.engine.expr.Templates
import app.dalkak.engine.model.Condition
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MAX_CALL_DEPTH
import app.dalkak.engine.model.MAX_REPEAT
import app.dalkak.engine.model.SourcePosition
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.durationMillis
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.registry.Risk
import app.dalkak.engine.spi.MacroLookup
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult

enum class Severity { ERROR, WARNING }

data class ValidationIssue(
    val severity: Severity,
    val path: String,
    val position: SourcePosition,
    val message: String,
) {
    val line: Int get() = position.line
    val column: Int get() = position.column
}

object MacroValidator {
    private val idPattern = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    private val namePattern = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val exactReference = Regex("^\\{\\{\\s*[A-Za-z_][A-Za-z0-9_.]*\\s*}}$")
    private val builtinRoots = setOf("vars", "trigger", "run", "macro", "error")

    fun validate(text: String): List<ValidationIssue> = when (val parsed = MacroParser().parse(text)) {
        is ParseResult.Success -> validate(parsed.document)
        is ParseResult.Failure -> parsed.errors.map { ValidationIssue(Severity.ERROR, it.path, it.position, it.message) }
    }

    fun validate(doc: MacroDoc): List<ValidationIssue> = Inspector(doc).inspect()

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

    private class Inspector(private val doc: MacroDoc) {
        private val issues = mutableListOf<ValidationIssue>()
        private val declared = doc.variables.map { it.name }.toSet()

        fun inspect(): List<ValidationIssue> {
            if (doc.metadata.formatVersion != FORMAT_VERSION) error("dalkak", doc.metadata.position, "지원하지 않는 형식 버전입니다: ${doc.metadata.formatVersion}")
            if (!idPattern.matches(doc.metadata.id)) error("id", doc.metadata.position, "id는 소문자, 숫자, 하이픈만 사용할 수 있습니다.")
            if (doc.metadata.name.isBlank()) error("name", doc.metadata.position, "name이 비어 있습니다.")
            if (doc.metadata.version.isBlank()) error("version", doc.metadata.position, "version이 비어 있습니다.")
            if (doc.triggers.isEmpty()) error("when", doc.positions["when"] ?: doc.metadata.position, "when에는 트리거가 하나 이상 필요합니다.")
            if (doc.steps.isEmpty()) error("do", doc.positions["do"] ?: doc.metadata.position, "do에는 단계가 하나 이상 필요합니다.")

            val seenVariables = mutableSetOf<String>()
            doc.variables.forEach { variable ->
                val path = "vars.${variable.name}"
                if (!seenVariables.add(variable.name)) error(path, variable.position, "변수 이름이 중복됩니다: ${variable.name}")
                if (!namePattern.matches(variable.name) || variable.name in builtinRoots) error(path, variable.position, "변수 이름은 영문자 또는 밑줄로 시작해야 하며 예약된 이름은 사용할 수 없습니다.")
                val parameterType = variableType(variable.type)
                if (parameterType == null) {
                    error("$path.type", variable.position, "지원하지 않는 변수 타입입니다: ${variable.type}")
                } else if (variable.default != null && !parameterType.accepts(variable.default)) {
                    error("$path.default", variable.position, "기본값이 변수 타입 ${variable.type}과 맞지 않습니다.")
                }
            }

            doc.triggers.forEachIndexed { index, trigger -> inspectItem(trigger.typeId, trigger.parameters, Kind.TRIGGER, "when[$index]", trigger.position, emptySet()) }
            doc.conditions.forEachIndexed { index, condition -> inspectCondition(condition, "if[$index]") }
            inspectSteps(doc.steps, "do", emptySet())
            inspectSteps(doc.onError, "on_error", emptySet())
            return issues
        }

        private fun inspectCondition(condition: Condition, path: String) {
            inspectItem(condition.typeId, condition.parameters, Kind.CONDITION, path, condition.position, emptySet())
            if (condition.typeId == "expr") {
                val expression = condition.parameters["cond"]
                if (expression is String) checkExpression(expression, "$path.cond", condition.position, emptySet())
            }
            if (condition.typeId == "var.equals") {
                val name = condition.parameters["name"]
                if (name is String && !name.contains("{{") && name !in declared) error("$path.name", condition.position, "선언되지 않은 변수입니다: $name")
            }
        }

        private fun inspectSteps(steps: List<Step>, prefix: String, available: Set<String>): Set<String>? {
            var current = available
            var canContinue = true
            steps.forEachIndexed { index, step ->
                val path = "$prefix[$index]"
                when (step) {
                    is Step.Action -> {
                        inspectItem(step.typeId, step.parameters, Kind.ACTION, path, step.position, current)
                        inspectOptions(step.options, path, step.position)
                        if (step.typeId == "var.set") {
                            val name = step.parameters["name"]
                            if (name is String && !name.contains("{{") && name !in declared) error("$path.name", step.position, "선언되지 않은 변수입니다: $name")
                        }
                        val saveAs = step.options.saveAs
                        if (saveAs != null && !step.options.continueOnError && validSaveAs(saveAs)) current = current + saveAs
                    }
                    is Step.Wait -> {
                        inspectItem("wait", mapOf("for" to step.duration), Kind.ACTION, path, step.position, current)
                        inspectOptions(step.options, path, step.position)
                        val saveAs = step.options.saveAs
                        if (saveAs != null && !step.options.continueOnError && validSaveAs(saveAs)) current = current + saveAs
                    }
                    is Step.If -> {
                        checkExpression(step.cond, "$path.cond", step.position, current)
                        val thenAvailable = inspectSteps(step.thenSteps, "$path.then", current)
                        val elseAvailable = inspectSteps(step.elseSteps, "$path.else", current)
                        when {
                            thenAvailable != null && elseAvailable != null -> current = thenAvailable intersect elseAvailable
                            thenAvailable != null -> current = thenAvailable
                            elseAvailable != null -> current = elseAvailable
                            else -> canContinue = false
                        }
                    }
                    is Step.Repeat -> {
                        if ((step.times == null) == (step.whileCondition == null)) error(path, step.position, "repeat에는 times 또는 while 중 하나만 필요합니다.")
                        if (step.times != null && step.times !in 0L..MAX_REPEAT.toLong()) error("$path.times", step.position, "repeat.times는 0부터 $MAX_REPEAT 사이여야 합니다.")
                        step.whileCondition?.let { checkExpression(it, "$path.while", step.position, current) }
                        val afterBody = inspectSteps(step.steps, "$path.do", current)
                        if ((step.times ?: 0) > 0) {
                            if (afterBody == null) canContinue = false else current = afterBody
                        }
                    }
                    is Step.Call -> {
                        if (step.macro == doc.metadata.id) error("$path.macro", step.position, "매크로가 자신을 호출할 수 없습니다.")
                        if (!idPattern.matches(step.macro)) error("$path.macro", step.position, "호출할 매크로의 id를 입력하세요.")
                        checkValue(step.args, "$path.args", step.position, current)
                    }
                    is Step.Stop -> canContinue = false
                }
            }
            return current.takeIf { canContinue }
        }

        private fun inspectOptions(options: StepOptions, path: String, fallback: SourcePosition) {
            options.timeout?.let { checkDuration(it, "$path.timeout", fallback, allowZero = false) }
            options.retry?.let { retry ->
                if (retry.max !in 0 until Int.MAX_VALUE) error("$path.retry.max", fallback, "retry.max는 0 이상 ${Int.MAX_VALUE - 1} 이하여야 합니다.")
                checkDuration(retry.backoff, "$path.retry.backoff", fallback, allowZero = true)
            }
            options.saveAs?.let { saveAs ->
                if (saveAs in declared) error("$path.save_as", fallback, "save_as 이름이 선언된 변수와 겹칩니다: $saveAs")
                else if (!validSaveAs(saveAs)) error("$path.save_as", fallback, "save_as는 영문자 또는 밑줄로 시작해야 하며 예약된 이름을 사용할 수 없습니다.")
            }
        }

        private fun validSaveAs(name: String): Boolean = namePattern.matches(name) && name !in builtinRoots && name !in declared

        private fun inspectItem(typeId: String, parameters: Map<String, Any?>, kind: Kind, path: String, fallback: SourcePosition, available: Set<String>) {
            val definition = Registry.find(typeId, kind)
            if (definition == null) {
                error(path, fallback, "알 수 없는 ${kind.name.lowercase()} 타입입니다: $typeId")
                parameters.forEach { (name, value) -> checkValue(value, "$path.$name", fallback, available) }
                return
            }
            definition.parameters.forEach { spec ->
                if (spec.required && !parameters.containsKey(spec.name)) error("$path.${spec.name}", fallback, "필수 파라미터가 없습니다: ${spec.name}")
            }
            parameters.forEach { (name, value) ->
                val parameterPath = "$path.$name"
                val spec = definition.parameters.find { it.name == name }
                when {
                    spec == null -> error(parameterPath, fallback, "알 수 없는 파라미터입니다: $name")
                    value is String && isExactReference(value) -> Unit
                    spec.type == ParameterType.DURATION && value is String -> checkDuration(value, parameterPath, fallback, allowZero = true)
                    !spec.type.accepts(value) -> error(parameterPath, fallback, "${name}의 타입이 ${spec.type.name.lowercase()}과 맞지 않습니다.")
                }
                if (!(kind == Kind.CONDITION && typeId == "expr" && name == "cond")) {
                    checkValue(value, parameterPath, fallback, available)
                }
            }
        }

        private fun isExactReference(value: String) = exactReference.matches(value)

        private fun checkDuration(value: String, path: String, fallback: SourcePosition, allowZero: Boolean) {
            val millis = durationMillis(value)
            if (millis == null || (!allowZero && millis == 0L)) error(path, fallback, "기간은 500ms, 15s, 5m, 2h 형식의 ${if (allowZero) "음수가 아닌" else "양수"} 값이어야 합니다.")
        }

        private fun checkExpression(source: String, path: String, fallback: SourcePosition, available: Set<String>) {
            try {
                Expressions.parse(source).references.forEach { checkReference(it, path, fallback, available) }
            } catch (failure: IllegalArgumentException) {
                error(path, fallback, "조건식이 올바르지 않습니다: ${failure.message ?: "구문을 확인하세요."}")
            }
        }

        private fun checkValue(value: Any?, path: String, fallback: SourcePosition, available: Set<String>) {
            when (value) {
                is String -> try {
                    Templates.references(value).forEach { checkReference(it, path, fallback, available) }
                } catch (failure: IllegalArgumentException) {
                    error(path, fallback, "템플릿이 올바르지 않습니다: ${failure.message ?: "참조를 확인하세요."}")
                }
                is Map<*, *> -> value.forEach { (key, nested) -> checkValue(nested, "$path.$key", fallback, available) }
                is List<*> -> value.forEachIndexed { index, nested -> checkValue(nested, "$path[$index]", fallback, available) }
                else -> Unit
            }
        }

        private fun checkReference(reference: String, path: String, fallback: SourcePosition, available: Set<String>) {
            val root = reference.substringBefore('.')
            when {
                root == "vars" -> {
                    val name = reference.substringAfter('.', "").substringBefore('.')
                    if (name.isEmpty() || name !in declared) error(path, fallback, "선언되지 않은 변수를 참조합니다: $reference")
                }
                root in builtinRoots -> if (!reference.contains('.')) error(path, fallback, "참조에 필드 이름이 필요합니다: $reference")
                root !in available -> error(path, fallback, "아직 정의되지 않은 save_as 값을 참조합니다: $reference")
            }
        }

        private fun error(path: String, fallback: SourcePosition, message: String) {
            issues += ValidationIssue(Severity.ERROR, path, doc.positions[path] ?: fallback, message)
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

internal fun ParameterType.accepts(value: Any?): Boolean = when (this) {
    ParameterType.STRING -> value is String
    ParameterType.INTEGER -> value is Byte || value is Short || value is Int || value is Long
    ParameterType.NUMBER -> value is Number
    ParameterType.BOOLEAN -> value is Boolean
    ParameterType.MAP -> value is Map<*, *>
    ParameterType.LIST -> value is List<*>
    ParameterType.DURATION -> value is String && durationMillis(value) != null
    ParameterType.ANY -> true
}
