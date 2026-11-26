package app.dalkak.ui.editor

import app.dalkak.engine.validate.Severity
import app.dalkak.engine.validate.ValidationIssue

/** What closing a settings sheet by back, outside tap, or swipe does. */
enum class CloseAction { Close, Apply, Ask }

/**
 * Nothing changed: just close. Changed, every box readable and no validation error: keep the
 * input. Changed but a box is unreadable ([valid] false) or the draft has a validation error
 * ([hasErrors]): ask, so back never quietly applies something the sheet shows as wrong. The
 * "완료" button is the user's own choice and applies a draft with validation errors.
 */
fun closeAction(changed: Boolean, valid: Boolean, hasErrors: Boolean = false): CloseAction = when {
    !changed -> CloseAction.Close
    valid && !hasErrors -> CloseAction.Apply
    else -> CloseAction.Ask
}

/** True when any of [this] is an error (a warning does not stop a sheet from closing by back). */
fun List<ValidationIssue>.hasErrors(): Boolean = any { it.severity == Severity.ERROR }

/** The add sheet ignores picks for a moment after it opens, so the tap that opened it cannot choose an item. */
const val ADD_PICK_GRACE_MILLIS = 300L

fun acceptsPick(openedAtMillis: Long, nowMillis: Long): Boolean = nowMillis - openedAtMillis >= ADD_PICK_GRACE_MILLIS
