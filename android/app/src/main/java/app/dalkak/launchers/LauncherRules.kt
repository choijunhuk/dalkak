package app.dalkak.launchers

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.runtime.TriggerRuntime
import app.dalkak.store.RunKind
import app.dalkak.store.RunSummary
import app.dalkak.store.StoredMacro
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Everything here is pure: no Android classes. The widget, the tile and their pickers only ask these functions
 * what to do, so the decisions can be tested on the JVM.
 */

/** Where a one-tap run came from; the value is the `source` of the `manual` trigger and `trigger.source` in the run. */
enum class LauncherSource(val value: String) { WIDGET("widget"), TILE("tile") }

/**
 * True when [doc] may be started from [source]: it is turned on and has a `manual` trigger whose `source` is
 * empty (any place) or exactly this one. A macro with `source: app` only never shows on a widget or tile.
 */
fun launchableFrom(doc: MacroDoc, source: LauncherSource): Boolean = doc.metadata.enabled && doc.triggers.any {
    val declared = it.parameters["source"]
    it.typeId == "manual" && (declared == null || declared == "" || declared == source.value)
}

/** The macros a picker offers. A macro whose deletion has begun is deleted already, whatever the list says. */
fun launchables(docs: List<MacroDoc>, deleting: Set<String>, source: LauncherSource): List<MacroDoc> =
    docs.filter { it.metadata.id !in deleting && launchableFrom(it, source) }

fun launcherEvent(source: LauncherSource) = TriggerEvent("manual", mapOf("source" to source.value))

/** What a widget or the tile shows. */
sealed interface LauncherState {
    /** The tile has no macro yet. */
    data object Unset : LauncherState

    /** The macro was deleted, turned off, or lost its `manual` trigger for this place. */
    data object Missing : LauncherState

    data class Ready(val name: String, val running: Boolean, val last: LastRun?) : LauncherState
}

data class LastRun(val status: RunStatus, val kind: RunKind, val endedAt: Instant) {
    val succeeded: Boolean get() = status == RunStatus.SUCCESS && kind == RunKind.NORMAL
}

fun launcherState(
    macroId: String?,
    source: LauncherSource,
    docs: List<MacroDoc>,
    deleting: Set<String>,
    records: List<RunSummary>,
    running: Boolean,
): LauncherState {
    if (macroId == null) return LauncherState.Unset
    val doc = launchables(docs, deleting, source).firstOrNull { it.metadata.id == macroId } ?: return LauncherState.Missing
    val last = records.filter { it.macroId == macroId && !it.dryRun }.maxByOrNull { it.endedAt }
        ?.let { LastRun(it.status, it.kind, it.endedAt) }
    return LauncherState.Ready(doc.metadata.name, running, last)
}

/** What opened the picker. The picker's activity is exported: only these two shapes are accepted. */
sealed interface PickerRequest {
    data class Widget(val widgetId: Int) : PickerRequest
    data object Tile : PickerRequest
}

const val ACTION_WIDGET_CONFIGURE = "android.appwidget.action.APPWIDGET_CONFIGURE"
const val ACTION_TILE_PREFERENCES = "android.service.quicksettings.action.QS_TILE_PREFERENCES"

/**
 * The request in an intent, or null. A widget needs a real widget id (above 0). A tile request may name the tile
 * component (the system does) and then it must be this app's own tile. Any other action is refused.
 */
fun pickerRequestOf(action: String?, widgetId: Int, tileComponent: String?, ownTile: String): PickerRequest? = when (action) {
    ACTION_WIDGET_CONFIGURE -> if (widgetId > 0) PickerRequest.Widget(widgetId) else null
    ACTION_TILE_PREFERENCES -> if (tileComponent == null || tileComponent == ownTile) PickerRequest.Tile else null
    else -> null
}

/** The id a picker may store: one of the macros it offers now. */
fun pickedMacroId(raw: String?, offered: List<MacroDoc>): String? = offered.firstOrNull { it.metadata.id == raw }?.metadata?.id

/**
 * The runs the widget and the tile started that have no record yet (in memory only). They tell the widget and tile
 * "running", and the failure alert that a `manual` run was one the user started away from the app. An entry
 * older than [STALE_MILLIS] is ignored, so a record that never came cannot keep "running" for good.
 */
class LauncherRuns(private val now: () -> Long = System::currentTimeMillis) {
    private val started = ConcurrentHashMap<String, Pair<String, Long>>()

    fun begin(runId: String, macroId: String) {
        started[runId] = macroId to now()
    }

    fun isLauncherRun(runId: String): Boolean = started.containsKey(runId)

    /** The run has its record (or was refused). Returns the macro it belonged to. */
    fun finish(runId: String): String? = started.remove(runId)?.first

    fun running(macroId: String): Boolean = started.values.any { it.first == macroId && now() - it.second < STALE_MILLIS }

    private companion object {
        const val STALE_MILLIS = 15 * 60_000L
    }
}

enum class TapResult { STARTED, QUEUE_FULL, NOT_FOUND, NOT_ACCEPTED }

/**
 * A press on the widget or the tile: the same way a run from the screen goes in (the firing is accepted in the ledger,
 * then queued per macro), with `source` in the trigger values. Blocking: call it off the main thread.
 */
class LauncherTapper(
    private val macros: () -> List<StoredMacro>,
    private val deleting: (String) -> Boolean,
    private val runs: LauncherRuns,
    private val submit: (StoredMacro, TriggerEvent, String) -> TriggerRuntime.Manual,
    private val newRunId: () -> String = { UUID.randomUUID().toString() },
) {
    fun tap(macroId: String, source: LauncherSource): TapResult {
        val macro = macros().firstOrNull { it.document.metadata.id == macroId }
        if (macro == null || deleting(macroId) || !launchableFrom(macro.document, source)) return TapResult.NOT_FOUND
        val runId = newRunId()
        runs.begin(runId, macroId)
        return when (submit(macro, launcherEvent(source), runId)) {
            TriggerRuntime.Manual.REQUESTED -> TapResult.STARTED
            // The dropped run gets its own record, which ends its entry in [runs].
            TriggerRuntime.Manual.QUEUE_FULL -> TapResult.QUEUE_FULL
            TriggerRuntime.Manual.NOT_ACCEPTED -> {
                runs.finish(runId)
                TapResult.NOT_ACCEPTED
            }
        }
    }
}
