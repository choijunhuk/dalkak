package app.dalkak.ui.editor

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.VarDecl

// Variable names appear in two forms: `{{vars.name}}` inside text and expressions, and as the plain
// `name` of var.set and var.equals. Both are followed here.

private fun refPattern(names: Collection<String>) =
    Regex("(\\{\\{\\s*vars\\.)(" + names.joinToString("|") { Regex.escape(it) } + ")(?![A-Za-z0-9_])")

private fun MacroDoc.mapEverything(text: (String) -> String, plainName: (String) -> String): MacroDoc {
    fun value(v: Any?): Any? = when (v) {
        is String -> text(v)
        is Map<*, *> -> v.entries.associate { it.key.toString() to value(it.value) }
        is List<*> -> v.map { value(it) }
        else -> v
    }
    fun params(typeId: String, kinds: String, p: Map<String, Any?>) =
        p.mapValues { (k, v) -> if (k == "name" && typeId == kinds && v is String) plainName(v) else value(v) }
    fun steps(list: List<Step>): List<Step> = list.map { step ->
        when (step) {
            is Step.Action -> step.copy(parameters = params(step.typeId, "var.set", step.parameters))
            is Step.If -> step.copy(cond = text(step.cond), thenSteps = steps(step.thenSteps), elseSteps = steps(step.elseSteps))
            is Step.Repeat -> step.copy(whileCondition = step.whileCondition?.let(text), steps = steps(step.steps))
            is Step.Call -> step.copy(args = value(step.args) as Map<String, Any?>)
            is Step.Stop -> step
        }
    }
    return copy(
        triggers = triggers.map { it.copy(parameters = params(it.typeId, "", it.parameters)) },
        conditions = conditions.map { it.copy(parameters = params(it.typeId, "var.equals", it.parameters)) },
        steps = steps(steps),
        onError = steps(onError),
    )
}

/** Renames variables everywhere they are used. All renames apply at once, so two names can swap. */
fun MacroDoc.renameVariableRefs(renames: Map<String, String>): MacroDoc {
    val changes = renames.filter { it.key != it.value }
    if (changes.isEmpty()) return this
    val pattern = refPattern(changes.keys)
    return mapEverything(
        text = { pattern.replace(it) { m -> m.groupValues[1] + changes.getValue(m.groupValues[2]) } },
        plainName = { changes[it] ?: it },
    )
}

/** How many places use the variable [name]: references in text plus var.set / var.equals targets. */
fun MacroDoc.countVariableUses(name: String): Int {
    var count = 0
    val pattern = refPattern(listOf(name))
    mapEverything(
        text = { count += pattern.findAll(it).count(); it },
        plainName = { if (it == name) count++; it },
    )
    return count
}

/** Old name to new name for the variables whose name was edited. [drafts] pairs each draft's original index (or null if new) with its name now. */
fun variableRenames(initial: List<VarDecl>, drafts: List<Pair<Int?, String>>): Map<String, String> =
    drafts.mapNotNull { (index, name) ->
        val old = index?.let { initial.getOrNull(it)?.name }
        if (old != null && old != name.trim()) old to name.trim() else null
    }.toMap()

/** Names that appear on more than one row. */
fun duplicateNames(names: List<String>): Set<String> =
    names.map { it.trim() }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount().filter { it.value > 1 }.keys
