package app.dalkak.ui.editor

import app.dalkak.engine.model.Condition
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.model.VarDecl

// Pure model edits for the block editor. No Compose and no Android types, so they run in JVM tests.
// Every function returns a new MacroDoc, or null when the target does not exist.

enum class Root(val key: String) { DO("do"), ON_ERROR("on_error") }

/** `then` and `else` of an if step, `do` of a repeat step. */
enum class Branch(val key: String) { THEN("then"), ELSE("else"), BODY("do") }

/** One list of steps: a top-level list, or the branch of the if/repeat step reached through `trail`. */
data class StepList(val root: Root, val trail: List<Pair<Int, Branch>> = emptyList()) {
    fun inside(index: Int, branch: Branch) = StepList(root, trail + (index to branch))

    /** Same text the validator uses in issue paths, e.g. `do[1].then`. */
    val path: String get() = buildString {
        append(root.key)
        trail.forEach { (index, branch) -> append("[$index].${branch.key}") }
    }
}

data class StepRef(val list: StepList, val index: Int) {
    val path: String get() = "${list.path}[$index]"
}

/** An item the user can open: its [path] is the key for issues and scrolling. */
sealed interface ItemId {
    val path: String
    data class TriggerAt(val index: Int) : ItemId { override val path get() = "when[$index]" }
    data class ConditionAt(val index: Int) : ItemId { override val path get() = "if[$index]" }
    data class StepAt(val ref: StepRef) : ItemId { override val path get() = ref.path }
}

fun MacroDoc.stepsAt(list: StepList): List<Step>? {
    var current = if (list.root == Root.DO) steps else onError
    for ((index, branch) in list.trail) {
        current = when (val step = current.getOrNull(index)) {
            is Step.If -> if (branch == Branch.THEN) step.thenSteps else if (branch == Branch.ELSE) step.elseSteps else return null
            is Step.Repeat -> if (branch == Branch.BODY) step.steps else return null
            else -> return null
        }
    }
    return current
}

fun MacroDoc.stepAt(ref: StepRef): Step? = stepsAt(ref.list)?.getOrNull(ref.index)

private fun List<Step>.update(trail: List<Pair<Int, Branch>>, change: (List<Step>) -> List<Step>?): List<Step>? {
    if (trail.isEmpty()) return change(this)
    val (index, branch) = trail.first()
    val rest = trail.drop(1)
    val replaced: Step = when (val step = getOrNull(index)) {
        is Step.If -> when (branch) {
            Branch.THEN -> step.copy(thenSteps = step.thenSteps.update(rest, change) ?: return null)
            Branch.ELSE -> step.copy(elseSteps = step.elseSteps.update(rest, change) ?: return null)
            Branch.BODY -> return null
        }
        is Step.Repeat -> if (branch == Branch.BODY) step.copy(steps = step.steps.update(rest, change) ?: return null) else return null
        else -> return null
    }
    return toMutableList().also { it[index] = replaced }
}

fun MacroDoc.updateSteps(list: StepList, change: (List<Step>) -> List<Step>?): MacroDoc? = when (list.root) {
    Root.DO -> steps.update(list.trail, change)?.let { copy(steps = it) }
    Root.ON_ERROR -> onError.update(list.trail, change)?.let { copy(onError = it) }
}

/** Inserts at [index]; an index past the end appends. */
fun MacroDoc.insertStep(list: StepList, index: Int, step: Step): MacroDoc? = updateSteps(list) {
    it.toMutableList().apply { add(index.coerceIn(0, size), step) }
}

fun MacroDoc.removeStep(ref: StepRef): MacroDoc? = updateSteps(ref.list) {
    if (ref.index in it.indices) it.toMutableList().apply { removeAt(ref.index) } else null
}

fun MacroDoc.replaceStep(ref: StepRef, step: Step): MacroDoc? = updateSteps(ref.list) {
    if (ref.index in it.indices) it.toMutableList().apply { this[ref.index] = step } else null
}

/** Moves one place within its own list: [delta] -1 is up, +1 is down. Null at either end. */
fun MacroDoc.moveStep(ref: StepRef, delta: Int): MacroDoc? = updateSteps(ref.list) {
    val target = ref.index + delta
    if (ref.index in it.indices && target in it.indices) {
        it.toMutableList().apply { add(target, removeAt(ref.index)) }
    } else null
}

fun MacroDoc.addTrigger(trigger: Trigger): MacroDoc = copy(triggers = triggers + trigger)
fun MacroDoc.addCondition(condition: Condition): MacroDoc = copy(conditions = conditions + condition)

fun MacroDoc.replaceTrigger(index: Int, trigger: Trigger): MacroDoc? =
    if (index in triggers.indices) copy(triggers = triggers.toMutableList().also { it[index] = trigger }) else null

fun MacroDoc.replaceCondition(index: Int, condition: Condition): MacroDoc? =
    if (index in conditions.indices) copy(conditions = conditions.toMutableList().also { it[index] = condition }) else null

fun MacroDoc.removeTrigger(index: Int): MacroDoc? =
    if (index in triggers.indices) copy(triggers = triggers.toMutableList().also { it.removeAt(index) }) else null

fun MacroDoc.removeCondition(index: Int): MacroDoc? =
    if (index in conditions.indices) copy(conditions = conditions.toMutableList().also { it.removeAt(index) }) else null

fun MacroDoc.remove(id: ItemId): MacroDoc? = when (id) {
    is ItemId.TriggerAt -> removeTrigger(id.index)
    is ItemId.ConditionAt -> removeCondition(id.index)
    is ItemId.StepAt -> removeStep(id.ref)
}

fun MacroDoc.withVariables(variables: List<VarDecl>): MacroDoc = copy(variables = variables)

/** Sets or clears one parameter; a null [value] removes the key so the YAML stays short. */
fun Map<String, Any?>.withParam(name: String, value: Any?): Map<String, Any?> =
    if (value == null) this - name else this + (name to value)

fun Step.Action.withOptions(options: StepOptions): Step.Action = copy(options = options)

/**
 * Name and description edit. A new macro (id not locked) gets an id derived from the name; a saved
 * macro keeps its id because the file name and run records depend on it.
 */
fun MacroDoc.rename(
    name: String,
    description: String?,
    existingIds: Set<String>,
    idLocked: Boolean,
    randomSuffix: () -> String,
): MacroDoc {
    val id = if (idLocked || !followsName(metadata.id, metadata.name)) metadata.id else idFromName(name, existingIds - metadata.id, metadata.id, randomSuffix)
    return copy(metadata = metadata.copy(id = id, name = name, description = description?.takeIf { it.isNotBlank() }))
}

/**
 * True when [id] is one the app made: `macro-...` or the name's own id with an optional `-2`, `-3`.
 * An id the user typed in the code tab is not, and a rename leaves it alone.
 */
fun followsName(id: String, name: String): Boolean =
    AUTO_ID.matches(id) || id.replace(Regex("-[0-9]+$"), "").let { it == nameSlug(name) || id == nameSlug(name) }

private fun nameSlug(name: String) = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(MAX_ID - 4).trim('-')

private val AUTO_ID = Regex("macro-[0-9a-f]+(?:-[0-9a-f]+)*")
private const val MAX_ID = 64

/**
 * Id rule for new macros: the ASCII letters and digits of the name, lower-cased, runs of anything
 * else collapsed to one hyphen. A name with no ASCII letters or digits (for example Korean only)
 * keeps the current generated `macro-...` id, or gets `macro-` plus a short random value.
 * A taken id gets `-2`, `-3`, ... appended.
 */
fun idFromName(name: String, existingIds: Set<String>, currentId: String, randomSuffix: () -> String): String {
    val slug = nameSlug(name)
    val base = when {
        slug.isNotEmpty() -> slug
        AUTO_ID.matches(currentId) && currentId.length <= MAX_ID -> currentId
        else -> "macro-${randomSuffix()}"
    }
    if (base !in existingIds) return base
    return generateSequence(2) { it + 1 }.map { "$base-$it" }.first { it !in existingIds }
}

/**
 * The change a settings sheet makes when applied: new parameters (and options, for a step) on the
 * item at [id], looked up in the document the change is applied to. Null when the item is gone.
 */
fun applyItemParams(id: ItemId, params: Map<String, Any?>, options: StepOptions?): (MacroDoc) -> MacroDoc? = { d ->
    when (id) {
        is ItemId.TriggerAt -> d.triggers.getOrNull(id.index)?.let { d.replaceTrigger(id.index, it.copy(parameters = params)) }
        is ItemId.ConditionAt -> d.conditions.getOrNull(id.index)?.let { d.replaceCondition(id.index, it.copy(parameters = params)) }
        is ItemId.StepAt -> (d.stepAt(id.ref) as? Step.Action)?.let { d.replaceStep(id.ref, it.copy(parameters = params, options = options ?: it.options)) }
    }
}
