package app.dalkak.ui.editor

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult

sealed interface BlockEditResult {
    /** [text] is the whole new file, built from the current text with the edit applied. */
    data class Applied(val text: String, val document: MacroDoc) : BlockEditResult
    /** The current text does not parse, or the edit no longer fits it. */
    data class Rejected(val message: String? = null) : BlockEditResult
}

/**
 * Applies a block edit to what is in the editor right now, not to an earlier parse. The screen
 * checks the text on a delay, so a block edit made just after a change on the code tab would
 * otherwise write the older text back.
 */
fun applyBlockEdit(currentText: String, edit: (MacroDoc) -> MacroDoc?): BlockEditResult {
    val base = (MacroParser().parse(currentText) as? ParseResult.Success)?.document ?: return BlockEditResult.Rejected()
    val next = edit(base) ?: return BlockEditResult.Rejected()
    val text = try { MacroWriter().write(next) } catch (failure: IllegalArgumentException) { return BlockEditResult.Rejected(failure.message) }
    return BlockEditResult.Applied(text, next)
}
