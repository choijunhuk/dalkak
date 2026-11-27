package app.dalkak.engine.run

import app.dalkak.engine.expr.Expressions
import app.dalkak.engine.expr.Templates
import app.dalkak.engine.expr.valuesEqual
import app.dalkak.engine.model.Condition
import app.dalkak.engine.model.MAX_CALL_DEPTH
import app.dalkak.engine.model.MAX_REPEAT
import app.dalkak.engine.model.MAX_RETRIES
import app.dalkak.engine.model.MAX_RETRY_BACKOFF_MILLIS
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.WhenOffline
import app.dalkak.engine.spi.QueueParams
import app.dalkak.engine.model.durationMillis
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.NO_RETRY_ACTIONS
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.registry.TIMEOUT_AWARE_ACTIONS
import app.dalkak.engine.registry.accepts
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.engine.spi.Clock
import app.dalkak.engine.spi.ConditionProbe
import app.dalkak.engine.spi.MacroLookup
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.Severity
import app.dalkak.engine.validate.variableType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

private const val MAX_RUN_STEPS = 100_000
private const val RECORDS_PER_END = 1_000

/** Ids the executor runs itself. Any other action or condition goes to the platform handlers. */
object BuiltIns {
    val actions: Set<String> = BuiltInAction.entries.map { it.id }.toSet()
    val conditions: Set<String> = BuiltInCondition.entries.map { it.id }.toSet()
}

// The executor branches on these enums with exhaustive `when`s, so an id cannot be listed in
// BuiltIns without a branch that runs it, and a branch cannot exist without being listed.
internal enum class BuiltInAction(val id: String) {
    VAR_SET("var.set"), LOG("log"), WAIT("wait");

    companion object { fun of(id: String): BuiltInAction? = entries.firstOrNull { it.id == id } }
}

internal enum class BuiltInCondition(val id: String) {
    EXPR("expr"), VAR_EQUALS("var.equals");

    companion object { fun of(id: String): BuiltInCondition? = entries.firstOrNull { it.id == id } }
}

class Executor(
    private val actionHandler: ActionHandler = ActionHandler { id, _ -> error("No handler for '$id'") },
    private val conditionProbe: ConditionProbe = ConditionProbe { id, _ -> error("No probe for '$id'") },
    private val clock: Clock = Clock.SYSTEM,
    private val macroLookup: MacroLookup = MacroLookup { null },
    private val summarizeActionInput: (String, Map<String, Any?>, StepOptions) -> Map<String, Any?> =
        { _, parameters, _ -> parameters },
) {
    /**
     * The completion callback also sees cancelled records when a cancelled coroutine's caller
     * cannot retrieve its return value (for example through Deferred.await).
     */
    suspend fun run(
        document: MacroDoc,
        context: RunContext,
        onCompletion: (RunRecord) -> Unit = {},
    ): RunRecord = Execution(context).run(document).also(onCompletion)

    private inner class Execution(private val context: RunContext) {
        private val started = clock.now()
        private val triggerValues = context.trigger.values
        private val mask = SecretMask()
        private val firstRecords = ArrayList<Trace>(RECORDS_PER_END)
        private val lastRecords = ArrayDeque<Trace>(RECORDS_PER_END)
        private var executedSteps = 0
        private var recoverySteps = 0
        private var recoveringFromLimit = false
        private var rootMacroId = ""
        private val deliveryCalls = HashMap<String, Int>()

        suspend fun run(document: MacroDoc): RunRecord {
            rootMacroId = document.metadata.id
            var errorMessage: String? = null
            val status = try {
                runMacro(document, context.variables, "", 0, false)
            } catch (_: CancellationException) {
                RunStatus.CANCELLED
            } catch (failure: Exception) {
                errorMessage = failure.message ?: "Macro execution failed"
                RunStatus.FAILED
            }
            return RunRecord(
                context.runId, document.metadata.id, document.metadata.version, context.trigger.typeId,
                started, clock.now(), status,
                (firstRecords + lastRecords).map(::record), context.dryRun,
                errorMessage?.let(mask::text), executedSteps + recoverySteps - firstRecords.size - lastRecords.size,
            )
        }

        private fun record(trace: Trace): StepRecord = StepRecord(
            trace.path, trace.typeId, trace.status, trace.attempts, trace.elapsedMillis,
            mask.fields(trace.input), mask.fields(trace.output), trace.error?.let(mask::text),
            trace.attemptErrors.map(mask::text),
        )

        private suspend fun runMacro(
            document: MacroDoc,
            arguments: Map<String, Any?>,
            prefix: String,
            depth: Int,
            possible: Boolean,
        ): RunStatus {
            val frame = Frame(document, possible)
            for (declaration in document.variables) {
                val default = snapshotValue(declaration.default)
                if (declaration.secret) {
                    mask.add(default)
                    mask.add(snapshotValue(arguments[declaration.name]))
                }
                frame.vars[declaration.name] = default ?: UnknownValue
            }
            currentCoroutineContext().ensureActive()
            if (!document.metadata.enabled) return RunStatus.SKIPPED
            val issue = MacroValidator.validate(document).firstOrNull { it.severity == Severity.ERROR }
            if (issue != null) throw StepFailure("${issue.path}: ${issue.message}")
            arguments.forEach { (name, value) -> assign(frame, name, value) }

            var uncertainCondition = false
            for (condition in document.conditions) {
                when (conditionMatches(frame, condition)) {
                    false -> return RunStatus.SKIPPED
                    null -> uncertainCondition = true
                    true -> Unit
                }
            }
            frame.possible = frame.possible || uncertainCondition

            try {
                steps(frame, document.steps, "${prefix}do", depth)
            } catch (failure: StepFailure) {
                frame.error = failure.message
                val wasRecovering = recoveringFromLimit
                recoveringFromLimit = wasRecovering || failure is StepLimitExceeded
                try {
                    steps(frame, document.onError, "${prefix}on_error", depth)
                } catch (recovery: StepFailure) {
                    if (recovery is StepLimitExceeded && failure !is StepLimitExceeded) throw recovery
                } finally {
                    recoveringFromLimit = wasRecovering
                }
                throw failure
            }
            if (context.dryRun && frame.mayFail && document.onError.isNotEmpty()) {
                frame.error = null
                speculate(frame) { steps(frame, document.onError, "${prefix}on_error", depth) }
            }
            return RunStatus.SUCCESS
        }

        private suspend fun conditionMatches(frame: Frame, condition: Condition): Boolean? {
            currentCoroutineContext().ensureActive()
            return when (BuiltInCondition.of(condition.typeId)) {
                BuiltInCondition.EXPR -> evaluate(frame, condition.parameters.getValue("cond") as String)
                BuiltInCondition.VAR_EQUALS -> {
                    val params = resolved(frame, condition.typeId, Kind.CONDITION, condition.parameters)
                    val name = params.getValue("name")
                    val expected = params.getValue("value")
                    if (name == UnknownValue || expected == UnknownValue) return null
                    if (!frame.vars.containsKey(name)) throw StepFailure("Undeclared variable '$name'")
                    val actual = frame.vars[name]
                    if (actual == UnknownValue) null else valuesEqual(actual, expected)
                }
                null -> {
                    val params = resolved(frame, condition.typeId, Kind.CONDITION, condition.parameters)
                    if (context.dryRun) null else conditionProbe.matches(condition.typeId, params)
                }
            }
        }

        private suspend fun steps(frame: Frame, items: List<Step>, path: String, depth: Int): Flow {
            for ((index, item) in items.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (step(frame, item, "$path[$index]", depth) == Flow.STOP) return Flow.STOP
            }
            return Flow.NEXT
        }

        private suspend fun step(frame: Frame, item: Step, path: String, depth: Int): Flow {
            if (recoveringFromLimit) {
                // Recovery must still be able to run after exhaustion, with its own shared bound.
                if (recoverySteps == MAX_RUN_STEPS) throw StepLimitExceeded()
                recoverySteps++
            } else {
                if (executedSteps == MAX_RUN_STEPS) throw StepLimitExceeded()
                executedSteps++
            }
            val trace = Trace(path, item.typeId)
            if (firstRecords.size < RECORDS_PER_END) {
                firstRecords.add(trace)
            } else {
                if (lastRecords.size == RECORDS_PER_END) lastRecords.removeFirst()
                lastRecords.addLast(trace)
            }
            val start = clock.monotonicMillis()
            val options = (item as? Step.Action)?.options ?: StepOptions()
            val retries = if (context.dryRun || item.typeId in NO_RETRY_ACTIONS) 0 else options.retry?.max?.coerceIn(0, MAX_RETRIES) ?: 0
            try {
                while (true) {
                    trace.attempts++
                    try {
                        val timeout = options.timeout
                        val last = trace.attempts > retries
                        val flow = if (timeout == null || context.dryRun) {
                            execute(frame, item, trace, depth, last)
                        } else {
                            val limit = durationMillis(timeout)!!
                            val attemptStarted = clock.monotonicMillis()
                            val completed = withTimeoutOrNull(limit) { execute(frame, item, trace, depth, last) }
                            if (completed == null || clock.monotonicMillis() - attemptStarted >= limit) {
                                trace.output = emptyMap()
                                throw StepFailure("Step timed out after $timeout")
                            }
                            completed
                        }
                        currentCoroutineContext().ensureActive()
                        options.saveAs?.let { name ->
                            frame.outputs[name] = if (context.dryRun && frame.outputUnavailable) UnknownValue else trace.output
                        }
                        trace.status = when {
                            !context.dryRun -> StepStatus.SUCCESS
                            frame.possible -> StepStatus.POSSIBLE
                            else -> StepStatus.WOULD_RUN
                        }
                        return flow
                    } catch (failure: Exception) {
                        if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                        currentCoroutineContext().ensureActive()
                        val message = failure.message ?: "Step execution failed"
                        trace.attemptErrors += message
                        if (failure is StepLimitExceeded || trace.attempts > retries) {
                            trace.error = message
                            trace.status = StepStatus.FAILED
                            if (failure is StepLimitExceeded) throw failure
                            if (options.continueOnError) return Flow.NEXT
                            throw StepFailure(message)
                        }
                    }
                    val backoff = durationMillis(options.retry!!.backoff)!!.coerceAtMost(MAX_RETRY_BACKOFF_MILLIS)
                    if (backoff == 0L) yield() else delay(backoff)
                }
            } catch (cancelled: CancellationException) {
                trace.status = StepStatus.CANCELLED
                throw cancelled
            } finally {
                trace.elapsedMillis = (clock.monotonicMillis() - start).coerceAtLeast(0)
            }
        }

        private suspend fun execute(frame: Frame, item: Step, trace: Trace, depth: Int, lastAttempt: Boolean): Flow {
            frame.outputUnavailable = false
            return when (item) {
                is Step.Action -> {
                    val params = resolved(frame, item.typeId, Kind.ACTION, item.parameters)
                    trace.input = snapshotFields(summarizeActionInput(item.typeId, params, item.options))
                    val http = item.typeId == "http.request"
                    val timeout = if (item.typeId in TIMEOUT_AWARE_ACTIONS) item.options.timeout?.let(::durationMillis) else null
                    val queued = http && item.options.retry?.whenOffline == WhenOffline.QUEUE
                    var actionParams = if (timeout == null) params else params + ("timeout" to timeout)
                    if (queued) {
                        // Decided on the first attempt of this call of the step, the same on every attempt after it.
                        val delivery = trace.delivery ?: deliveryId(trace.path).also { trace.delivery = it }
                        actionParams = actionParams + mapOf(
                            QueueParams.WHEN_OFFLINE to QueueParams.QUEUE, QueueParams.LAST_ATTEMPT to lastAttempt,
                            QueueParams.RUN_ID to context.runId, QueueParams.MACRO_ID to rootMacroId,
                            QueueParams.STEP_PATH to trace.path, QueueParams.DELIVERY_ID to delivery,
                        )
                    }
                    // `sms.send` learns which macro started the run, to keep a count of messages for each macro.
                    if (item.typeId == "sms.send") actionParams = actionParams + (QueueParams.MACRO_ID to rootMacroId)
                    trace.output = action(frame, item.typeId, actionParams)
                    Flow.NEXT
                }
                is Step.Stop -> Flow.STOP
                is Step.If -> branch(frame, item, trace, depth)
                is Step.Repeat -> repeat(frame, item, trace, depth)
                is Step.Call -> {
                    val args = snapshotFields(item.args.mapValues { (_, value) -> resolve(frame, value) })
                    trace.input = mapOf("macro" to item.macro, "args" to args)
                    if (depth >= MAX_CALL_DEPTH) throw StepFailure("Call depth exceeds $MAX_CALL_DEPTH")
                    val target = macroLookup.find(item.macro) ?: throw StepFailure("Macro '${item.macro}' was not found")
                    if (target.metadata.id != item.macro) throw StepFailure("Macro lookup returned the wrong ID")
                    val status = runMacro(target, args, "${trace.path}.call.", depth + 1, frame.possible)
                    trace.output = mapOf("status" to status.name.lowercase())
                    if (context.dryRun && status != RunStatus.SKIPPED) frame.mayFail = true
                    Flow.NEXT
                }
            }
        }

        /**
         * The delivery id of one call of a queued step: from the run, the step's path and how many times that path was
         * called before in this run (a repeat runs the same path again). Always 32 hex digits, so it is a safe file name.
         */
        private fun deliveryId(path: String): String {
            val occurrence = deliveryCalls.merge(path, 1, Int::plus)!!
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest("${context.runId}\n$path\n$occurrence".toByteArray(Charsets.UTF_8))
            return digest.take(16).joinToString("") { "%02x".format(it) }
        }

        private suspend fun action(frame: Frame, typeId: String, params: Map<String, Any?>): Map<String, Any?> =
            when (BuiltInAction.of(typeId)) {
                BuiltInAction.VAR_SET -> {
                    val name = params.getValue("name")
                    val value = params.getValue("value")
                    if (name == UnknownValue) {
                        frame.vars.replaceAll { _, _ -> UnknownValue }
                        frame.mayFail = true
                    } else {
                        assign(frame, name as String, value)
                    }
                    mapOf("value" to value)
                }
                BuiltInAction.LOG -> mapOf("message" to params.getValue("message"))
                BuiltInAction.WAIT -> {
                    if (!context.dryRun) delay(durationMillis(params.getValue("for") as String)!!)
                    emptyMap()
                }
                null -> {
                    if (context.dryRun) {
                        frame.outputUnavailable = true
                        frame.mayFail = true
                        emptyMap()
                    } else {
                        snapshotFields(actionHandler.execute(typeId, params))
                    }
                }
            }

        private suspend fun branch(frame: Frame, item: Step.If, trace: Trace, depth: Int): Flow {
            trace.input = mapOf("cond" to item.cond)
            val matches = evaluate(frame, item.cond)
            trace.output = mapOf("matched" to (matches ?: UnknownValue))
            return when (matches) {
                true -> steps(frame, item.thenSteps, "${trace.path}.then", depth)
                false -> steps(frame, item.elseSteps, "${trace.path}.else", depth)
                null -> {
                    val then = speculate(frame) { steps(frame, item.thenSteps, "${trace.path}.then", depth) }
                    val orElse = speculate(frame) { steps(frame, item.elseSteps, "${trace.path}.else", depth) }
                    merge(frame, then, orElse)
                }
            }
        }

        private suspend fun repeat(frame: Frame, item: Step.Repeat, trace: Trace, depth: Int): Flow {
            val times = item.times
            val condition = item.whileCondition
            trace.input = if (times != null) mapOf("times" to times) else mapOf("while" to condition)
            var iterations = 0
            try {
                while (times == null || iterations < times) {
                    currentCoroutineContext().ensureActive()
                    val matches = condition?.let { evaluate(frame, it) }
                    if (matches == false) break
                    if (iterations >= MAX_REPEAT) throw StepFailure("Repeat exceeds $MAX_REPEAT iterations")
                    if (condition != null && matches == null) {
                        val zero = frame.state()
                        val body = speculate(frame) { steps(frame, item.steps, "${trace.path}.do", depth) }
                        return merge(frame, zero, body)
                    }
                    iterations++
                    if (steps(frame, item.steps, "${trace.path}.do", depth) == Flow.STOP) return Flow.STOP
                }
                return Flow.NEXT
            } finally {
                trace.output = mapOf("iterations" to iterations)
            }
        }

        private suspend fun speculate(frame: Frame, body: suspend () -> Flow): FrameState? {
            val originalState = frame.state()
            val wasPossible = frame.possible
            frame.possible = true
            return try {
                if (body() == Flow.NEXT) frame.state() else null
            } catch (failure: StepFailure) {
                if (failure is StepLimitExceeded) throw failure
                frame.mayFail = true
                null
            } finally {
                frame.restore(originalState)
                frame.possible = wasPossible
            }
        }

        private fun merge(frame: Frame, first: FrameState?, second: FrameState?): Flow {
            if (first == null && second == null) return Flow.STOP
            if (first == null || second == null) {
                frame.restore(first ?: second!!)
                frame.possible = true
            } else {
                frame.restore(FrameState(join(first.vars, second.vars), join(first.outputs, second.outputs)))
            }
            return Flow.NEXT
        }

        private fun join(first: Map<String, Any?>, second: Map<String, Any?>): Map<String, Any?> =
            (first.keys + second.keys).associateWith { name ->
                if (first.containsKey(name) && second.containsKey(name) && valuesEqual(first[name], second[name])) {
                    first[name]
                } else {
                    UnknownValue
                }
            }

        private fun evaluate(frame: Frame, source: String): Boolean? = try {
            Expressions.parse(source).evaluate { reference -> read(frame, reference) }
        } catch (_: UnavailableValue) {
            null
        }

        private fun resolve(frame: Frame, value: Any?): Any? = try {
            Templates.resolve(value) { reference -> read(frame, reference) }
        } catch (_: UnavailableValue) {
            UnknownValue
        }

        private fun resolved(
            frame: Frame,
            typeId: String,
            kind: Kind,
            supplied: Map<String, Any?>,
        ): Map<String, Any?> = snapshotFields(buildMap {
            for (spec in Registry.find(typeId, kind)!!.parameters) {
                if (!supplied.containsKey(spec.name) && spec.default == null) continue
                val value = if (supplied.containsKey(spec.name)) resolve(frame, supplied[spec.name]) else spec.default
                if (value != UnknownValue && !spec.accepts(value)) {
                    val expected = spec.constraintDescription().takeIf { spec.type.accepts(value) }
                        ?: spec.type.name.lowercase()
                    throw StepFailure("Parameter '${spec.name}' must be $expected")
                }
                put(spec.name, value)
            }
        })

        private fun assign(frame: Frame, name: String, value: Any?) {
            val declaration = frame.doc.variables.firstOrNull { it.name == name }
                ?: throw StepFailure("Undeclared variable '$name'")
            val snapshot = snapshotValue(value)
            if (declaration.secret) mask.add(snapshot)
            if (snapshot != UnknownValue && variableType(declaration.type)?.accepts(snapshot) != true) {
                throw StepFailure("Variable '$name' must be ${declaration.type}")
            }
            frame.vars[name] = snapshot
        }

        private fun read(frame: Frame, reference: String): Any? {
            val parts = reference.split('.')
            val root = parts.first()
            var value: Any? = when (root) {
                "vars" -> frame.vars
                "trigger" -> triggerValues
                "macro" -> mapOf(
                    "id" to frame.doc.metadata.id, "name" to frame.doc.metadata.name,
                    "version" to frame.doc.metadata.version, "description" to frame.doc.metadata.description,
                    "enabled" to frame.doc.metadata.enabled,
                )
                "run" -> mapOf("id" to context.runId, "started_at" to started.toString())
                "error" -> mapOf("message" to (frame.error ?: UnknownValue))
                else -> if (frame.outputs.containsKey(root)) frame.outputs[root] else missing(reference)
            }
            for (key in parts.drop(1)) {
                val map = value as? Map<*, *> ?: return missing(reference)
                if (!map.containsKey(key)) return missing(reference)
                value = map[key]
            }
            if (value == UnknownValue) return missing(reference)
            return value
        }

        private fun missing(reference: String): Nothing {
            if (context.dryRun) throw UnavailableValue()
            throw StepFailure("Value for '$reference' is unavailable")
        }
    }

    private enum class Flow { NEXT, STOP }
    private open class StepFailure(message: String) : RuntimeException(message)
    private class StepLimitExceeded : StepFailure("Run exceeds $MAX_RUN_STEPS executed steps")
    private class UnavailableValue : RuntimeException()

    private class Trace(val path: String, val typeId: String) {
        var status = StepStatus.FAILED
        var attempts = 0
        var elapsedMillis = 0L
        var input = emptyMap<String, Any?>()
        var output = emptyMap<String, Any?>()
        var error: String? = null
        val attemptErrors = mutableListOf<String>()

        /** The delivery id of a queued step, set on its first attempt. */
        var delivery: String? = null
    }

    private class Frame(val doc: MacroDoc, var possible: Boolean) {
        val vars = mutableMapOf<String, Any?>()
        val outputs = mutableMapOf<String, Any?>()
        var error: String? = null
        var mayFail = false
        var outputUnavailable = false

        fun state() = FrameState(vars.toMap(), outputs.toMap())

        fun restore(state: FrameState) {
            vars.clear()
            vars.putAll(state.vars)
            outputs.clear()
            outputs.putAll(state.outputs)
        }
    }

    private data class FrameState(val vars: Map<String, Any?>, val outputs: Map<String, Any?>)
}
