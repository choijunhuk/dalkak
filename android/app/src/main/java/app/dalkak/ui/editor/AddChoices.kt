package app.dalkak.ui.editor

import app.dalkak.BuildConfig
import app.dalkak.R
import app.dalkak.actions.ANDROID_ACTION_IDS
import app.dalkak.actions.ANDROID_CONDITION_IDS
import app.dalkak.triggers.ANDROID_TRIGGER_IDS
import app.dalkak.engine.model.Condition
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.registry.BuildVariant
import app.dalkak.engine.registry.Definition
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.run.BuiltIns
import app.dalkak.ui.components.Role

/** Where the add sheet was opened from. */
sealed interface AddTarget {
    val role: Role
    val preferKind: Kind
    data object Triggers : AddTarget { override val role = Role.When; override val preferKind = Kind.TRIGGER }
    data object Conditions : AddTarget { override val role = Role.If; override val preferKind = Kind.CONDITION }
    data class Steps(val list: StepList) : AddTarget { override val role = Role.Do; override val preferKind = Kind.ACTION }
}

/** Control steps are not in the registry; the add sheet offers them next to actions. */
enum class ControlStep(val keywords: Set<String>) {
    If(setOf("만약", "조건", "분기", "if", "else")),
    Repeat(setOf("반복", "횟수", "repeat", "loop", "while")),
    Call(setOf("호출", "다른 매크로", "call", "macro")),
    Stop(setOf("종료", "중지", "멈추기", "stop", "end")),
}

sealed interface AddChoice {
    val role: Role
    data class Item(val definition: Definition) : AddChoice {
        override val role get() = when (definition.kind) {
            Kind.TRIGGER -> Role.When
            Kind.CONDITION -> Role.If
            Kind.ACTION -> Role.Do
        }
    }
    data class Control(val step: ControlStep) : AddChoice { override val role get() = Role.Do }
}

// What the app can really do today: the engine's built-ins plus what the Android handlers run.
// Those id sets live next to the handlers (actions/AndroidActions.kt, actions/AndroidConditions.kt,
// triggers/TriggerPlan.kt) and in the engine's BuiltIns, so a list cannot name something nothing handles.
private val RUNNABLE_TRIGGERS = ANDROID_TRIGGER_IDS
private val RUNNABLE_CONDITIONS = ANDROID_CONDITION_IDS + BuiltIns.conditions
private val RUNNABLE_ACTIONS = ANDROID_ACTION_IDS + BuiltIns.actions

fun Definition.runsToday(): Boolean = id in when (kind) {
    Kind.TRIGGER -> RUNNABLE_TRIGGERS
    Kind.CONDITION -> RUNNABLE_CONDITIONS
    Kind.ACTION -> RUNNABLE_ACTIONS
}

/**
 * What the editor says next to an item that does not run: null when it runs. An item the registry marks `full` only,
 * in the `play` build, says so; any other says it is not implemented yet.
 */
fun Definition.notRunningText(isFull: Boolean = BuildConfig.IS_FULL): Int? = when {
    runsToday() -> null
    buildVariantOf(isFull) !in variants -> R.string.not_in_play_build
    else -> R.string.not_running_yet
}

/** The flavor comes from the build (`BuildConfig.IS_FULL`), not from the package name. */
fun buildVariantOf(isFull: Boolean): BuildVariant = if (isFull) BuildVariant.FULL else BuildVariant.PLAY

/** Ids shown under "자주 쓰는 것" for each place the sheet can be opened from. */
fun frequentIds(target: AddTarget): List<Pair<Kind, String>> = when (target) {
    AddTarget.Triggers -> listOf("time.at", "power.connected", "wifi.connected", "manual").map { Kind.TRIGGER to it }
    AddTarget.Conditions -> listOf("battery.above", "time.between", "day.of_week", "power.is_charging").map { Kind.CONDITION to it }
    is AddTarget.Steps -> listOf("notify", "http.request", "wait", "ringer.set").map { Kind.ACTION to it }
}

fun frequentChoices(target: AddTarget, variant: BuildVariant): List<AddChoice> =
    frequentIds(target).mapNotNull { (kind, id) -> Registry.find(id, kind) }
        .filter { variant in it.variants }.map(AddChoice::Item)

/**
 * Search across every section. Results from the section being added to come first. [controlTitle]
 * gives the shown title of a control step so searching matches what the user reads.
 */
fun searchChoices(
    query: String,
    target: AddTarget,
    variant: BuildVariant,
    controlTitle: (ControlStep) -> String,
): List<AddChoice> {
    val terms = query.trim().lowercase().split(Regex("\\s+")).filter(String::isNotEmpty)
    val definitions = Registry.search(query, target.preferKind).filter { variant in it.variants }.map(AddChoice::Item)
    val controls = ControlStep.entries.filter { control ->
        val title = controlTitle(control).lowercase()
        terms.all { term -> term in title || control.keywords.any { term in it } }
    }.map(AddChoice::Control)
    val (preferred, others) = definitions.partition { it.role == target.role }
    if (target.role != Role.Do) return preferred + others + controls
    // A word that is exactly a control's keyword ("if", "반복") beats partial matches such as "notify".
    val (exact, partial) = controls.partition { choice -> terms.any { it in (choice as AddChoice.Control).step.keywords } }
    return exact + preferred + partial + others
}

/** Parameters a new item starts with: required toggles and fixed-choice lists get a first value. */
fun defaultParams(definition: Definition): Map<String, Any?> = buildMap {
    definition.parameters.filter { it.required }.forEach { spec ->
        when {
            spec.allowedValues != null -> put(spec.name, spec.allowedValues!!.first())
            spec.type == ParameterType.BOOLEAN -> put(spec.name, true)
        }
    }
}

data class AddOutcome(val doc: MacroDoc, val id: ItemId, val role: Role)

/** Adds [choice] to the end of the section it belongs to; steps go to [stepTarget]. */
fun MacroDoc.add(choice: AddChoice, stepTarget: StepList): AddOutcome? = when (choice) {
    is AddChoice.Item -> when (choice.definition.kind) {
        Kind.TRIGGER -> AddOutcome(addTrigger(Trigger(choice.definition.id, defaultParams(choice.definition))),
            ItemId.TriggerAt(triggers.size), Role.When)
        Kind.CONDITION -> AddOutcome(addCondition(Condition(choice.definition.id, defaultParams(choice.definition))),
            ItemId.ConditionAt(conditions.size), Role.If)
        Kind.ACTION -> addStep(stepTarget, Step.Action(choice.definition.id, defaultParams(choice.definition)))
    }
    is AddChoice.Control -> addStep(stepTarget, when (choice.step) {
        ControlStep.If -> Step.If("", emptyList())
        ControlStep.Repeat -> Step.Repeat(times = 3, steps = emptyList())
        ControlStep.Call -> Step.Call("")
        ControlStep.Stop -> Step.Stop()
    })
}

private fun MacroDoc.addStep(list: StepList, step: Step): AddOutcome? {
    val index = stepsAt(list)?.size ?: return null
    val doc = insertStep(list, index, step) ?: return null
    return AddOutcome(doc, ItemId.StepAt(StepRef(list, index)), Role.Do)
}
