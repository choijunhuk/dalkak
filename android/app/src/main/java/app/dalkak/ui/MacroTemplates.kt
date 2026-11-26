package app.dalkak.ui

import android.content.Context
import app.dalkak.R
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.yaml.MacroWriter
import java.util.UUID

/** [Blank] has no triggers and steps, so the block editor opens its add sheet right away. */
internal enum class MacroTemplate { Blank, Starter, Deposit, Charge, Evening }

internal fun newMacroId(): String = "macro-${UUID.randomUUID().toString().substring(0, 13)}"

internal fun MacroTemplate.yaml(context: Context, id: String): String {
    val title = context.getString(
        when (this) {
            MacroTemplate.Blank -> R.string.blank_title
            MacroTemplate.Starter -> R.string.starter_title
            MacroTemplate.Deposit -> R.string.suggest_deposit_title
            MacroTemplate.Charge -> R.string.suggest_charge_title
            MacroTemplate.Evening -> R.string.suggest_evening_title
        },
    )
    val trigger = when (this) {
        MacroTemplate.Blank -> null
        MacroTemplate.Starter -> Trigger("manual")
        MacroTemplate.Deposit -> Trigger("notification.received", mapOf("text_contains" to context.getString(R.string.deposit_keyword)))
        MacroTemplate.Charge -> Trigger("power.connected")
        MacroTemplate.Evening -> Trigger("time.at", mapOf("at" to "18:00"))
    }
    val steps = when (this) {
        MacroTemplate.Blank -> emptyList()
        MacroTemplate.Starter, MacroTemplate.Evening -> listOf(
            Step.Action("notify", mapOf("title" to title, "text" to context.getString(R.string.starter_notification))),
            Step.Action("log", mapOf("message" to context.getString(R.string.starter_log))),
        )
        MacroTemplate.Deposit -> listOf(
            Step.Action("http.request", mapOf("method" to "POST", "url" to "https://example.invalid/deposit")),
        )
        MacroTemplate.Charge -> listOf(Step.Action("ringer.set", mapOf("mode" to "silent")))
    }
    return MacroWriter().write(MacroDoc(MacroMetadata(id, title, "1.0.0"), triggers = listOfNotNull(trigger), steps = steps))
}
