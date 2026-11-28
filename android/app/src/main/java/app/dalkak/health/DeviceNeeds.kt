package app.dalkak.health

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step

/** What the actions of the given (enabled) macros need from the device settings, for the status check. */
data class DeviceNeeds(val opensScreens: Boolean, val mayBeSilent: Boolean, val sendsSms: Boolean = false) {
    companion object {
        private val SCREEN_ACTIONS = setOf("app.open", "url.open", "settings.open_panel")

        fun of(docs: List<MacroDoc>): DeviceNeeds {
            var opens = false
            var silent = false
            var sms = false
            fun visit(steps: List<Step>) {
                steps.forEach { step ->
                    when (step) {
                        is Step.Action -> {
                            if (step.typeId in SCREEN_ACTIONS) opens = true
                            if (step.typeId == "sms.send") sms = true
                            // A mode filled in at run time (a template) may be silent too.
                            val mode = step.parameters["mode"]
                            if (step.typeId == "ringer.set" && (mode == "silent" || (mode is String && "{{" in mode))) silent = true
                        }
                        is Step.If -> { visit(step.thenSteps); visit(step.elseSteps) }
                        is Step.Repeat -> visit(step.steps)
                        else -> Unit
                    }
                }
            }
            docs.forEach { visit(it.steps); visit(it.onError) }
            return DeviceNeeds(opens, silent, sms)
        }
    }
}
