package app.dalkak.ui.editor

/** What closing a settings sheet by back, outside tap, or swipe does. */
enum class CloseAction { Close, Apply, Ask }

/** Nothing changed: just close. Changed and valid: keep the input. Changed but not valid: ask. */
fun closeAction(changed: Boolean, valid: Boolean): CloseAction = when {
    !changed -> CloseAction.Close
    valid -> CloseAction.Apply
    else -> CloseAction.Ask
}

/** The add sheet ignores picks for a moment after it opens, so the tap that opened it cannot choose an item. */
const val ADD_PICK_GRACE_MILLIS = 300L

fun acceptsPick(openedAtMillis: Long, nowMillis: Long): Boolean = nowMillis - openedAtMillis >= ADD_PICK_GRACE_MILLIS
