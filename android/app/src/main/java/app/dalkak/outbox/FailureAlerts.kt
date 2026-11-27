package app.dalkak.outbox

import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.store.RunKind
import java.util.concurrent.ConcurrentHashMap

/** Shows one notification. A notification with the same [tag] replaces the one before it. */
interface AlertPoster {
    fun post(tag: String, title: String, text: String, macroId: String, runId: String)
}

/** The words of the notifications; the app fills them from resources. */
interface AlertText {
    fun runFailed(macroName: String, consecutive: Int): String
    fun runFailedBody(reason: String?): String
    fun dropped(macroName: String): String
    fun droppedBody(): String
    fun deliveryFailed(macroName: String): String
    fun deliveryFailedBody(method: String, host: String, reason: FailReason?): String
}

/**
 * "A macro that ran in the background failed" as a system notification. Manual runs and dry runs say so on the screen
 * and never notify, except a manual run the widget or the tile started ([startedAway]). Failures of one macro in a row share one notification (the same tag), which is updated with the
 * count. A run that was dropped (the queue was full or the trigger came too often) notifies once a day per macro.
 * A queued request that could not be delivered notifies as well, with its own tag. The notification names no
 * request content: the method and the host at most.
 */
class FailureAlerts(
    private val enabled: () -> Boolean,
    private val poster: AlertPoster,
    private val text: AlertText,
    private val nameOf: (String) -> String,
    /** True when the once-a-day notice for [key] may be shown now (and notes that it was). */
    private val dailyAllowed: (String) -> Boolean,
) {
    private val streak = ConcurrentHashMap<String, Int>()

    /**
     * [startedAway] is true for a run the widget or the tile started (read from the firing's `source` in the ledger, so
     * it holds after a restart too): a manual run as well, but the user is not looking at the app, so it notifies.
     */
    fun runRecorded(record: RunRecord, kind: RunKind, startedAway: Boolean = false) {
        if (record.dryRun || (record.triggerType == "manual" && !startedAway)) return
        when (record.status) {
            RunStatus.SUCCESS -> streak.remove(record.macroId)
            RunStatus.SKIPPED, RunStatus.CANCELLED -> Unit
            RunStatus.FAILED -> if (kind == RunKind.DROPPED) {
                if (enabled() && dailyAllowed("alert_dropped:${record.macroId}")) {
                    poster.post("dropped:${record.macroId}", text.dropped(nameOf(record.macroId)), text.droppedBody(), record.macroId, record.id)
                }
            } else {
                val count = streak.merge(record.macroId, 1, Int::plus) ?: 1
                if (enabled()) {
                    val reason = record.errorMessage ?: record.steps.lastOrNull { it.errorMessage != null }?.errorMessage
                    poster.post("run:${record.macroId}", text.runFailed(nameOf(record.macroId), count), text.runFailedBody(reason), record.macroId, record.id)
                }
            }
        }
    }

    fun deliveryFailed(result: DeliveryResult) {
        if (!enabled()) return
        poster.post(
            "delivery:${result.macroId}", text.deliveryFailed(nameOf(result.macroId)),
            text.deliveryFailedBody(result.method, result.host, result.reason), result.macroId, result.runId,
        )
    }
}
