package app.dalkak.ui.editor

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult

sealed interface BlockEditResult {
    /** [text] is the whole new file, built from the current text with the edit applied and read back to the same model. */
    data class Applied(val text: String, val document: MacroDoc) : BlockEditResult
    /** The current text does not parse, the edit no longer fits it, or the result could not be opened again. */
    data class Rejected(val reason: RejectReason, val message: String? = null) : BlockEditResult
}

enum class RejectReason {
    /** The text in the editor does not parse. */
    TextUnreadable,
    /** The edit target is gone (the code tab changed it). */
    EditNoLongerFits,
    /** The edited file would not read back to the same macro (a size or nesting limit, say). */
    WouldNotReopen,
    /** The user cancelled the comment warning, so the edit was not made. Nothing is wrong, and nothing is said. */
    CommentsDeclined,
}

/**
 * Applies a block edit to what is in the editor right now, not to an earlier parse. The screen
 * checks the text on a delay, so a block edit made just after a change on the code tab would
 * otherwise write the older text back. The written text is parsed again and must give the same
 * model; if it does not, nothing is applied and the current text stays.
 */
fun applyBlockEdit(currentText: String, edit: (MacroDoc) -> MacroDoc?): BlockEditResult {
    val base = (MacroParser().parse(currentText) as? ParseResult.Success)?.document
        ?: return BlockEditResult.Rejected(RejectReason.TextUnreadable)
    val next = edit(base) ?: return BlockEditResult.Rejected(RejectReason.EditNoLongerFits)
    val text = try {
        MacroWriter().write(next)
    } catch (failure: IllegalArgumentException) {
        return BlockEditResult.Rejected(RejectReason.WouldNotReopen, failure.message)
    }
    val reopened = (MacroParser().parse(text) as? ParseResult.Success)?.document
    if (reopened != next) return BlockEditResult.Rejected(RejectReason.WouldNotReopen)
    return BlockEditResult.Applied(text, next)
}
