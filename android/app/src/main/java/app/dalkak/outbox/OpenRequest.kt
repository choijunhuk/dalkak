package app.dalkak.outbox

private val MACRO_ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
private val RUN_ID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private const val MAX_MACRO_ID = 64

/** `POST_NOTIFICATIONS` exists from Android 13 (API 33). Before that a notification needs no permission, so none may be asked for. */
fun notificationPermissionRequired(sdkInt: Int): Boolean = sdkInt >= 33

/**
 * The data of the intent a notification opens. It differs for each run, so the pending intents of two runs are never
 * the same one (a request code from a hash could collide and open the wrong run). Both ids are of the checked shape.
 */
fun alertTapUri(macroId: String, runId: String): String = "dalkak-alert://$macroId/$runId"

/**
 * The run a failure notification asks to open, or null. The activity that reads it is exported, so any app can send it
 * anything: both ids must have the shape of this app's own ids (a macro id as the macro rules have it, a run id is a
 * UUID) before they go into a navigation path. Anything else is ignored.
 */
fun openRequestOf(macroId: String?, runId: String?): Pair<String, String>? {
    if (macroId == null || runId == null) return null
    if (macroId.length > MAX_MACRO_ID || !MACRO_ID.matches(macroId) || !RUN_ID.matches(runId)) return null
    return macroId to runId
}
