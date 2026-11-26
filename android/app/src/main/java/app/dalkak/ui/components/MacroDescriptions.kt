package app.dalkak.ui.components

import android.content.Context
import app.dalkak.R
import app.dalkak.engine.model.Step
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry

fun describeMacroPart(kind: Kind, typeId: String, parameters: Map<String, Any?>): String =
    Registry.find(typeId, kind)?.describe(parameters) ?: typeId

fun describeStep(context: Context, step: Step): String = when (step) {
    is Step.Action -> describeMacroPart(Kind.ACTION, step.typeId, step.parameters)
    is Step.If -> context.getString(R.string.editor_step_if, step.cond)
    is Step.Repeat -> if (step.times != null) {
        context.getString(R.string.editor_step_repeat_times, step.times)
    } else {
        context.getString(R.string.editor_step_repeat_while, step.whileCondition)
    }
    is Step.Call -> context.getString(R.string.editor_step_call, step.macro)
    is Step.Stop -> context.getString(R.string.editor_step_stop)
}
