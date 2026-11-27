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

/** True for the `source` of a run the widget or the tile started (the failure alert is for those). */
fun isLauncherSource(source: String?): Boolean = LauncherSource.entries.any { it.value == source }

/**
 * The macro a press may start: the one the widget points at now, and only when it is the one the press was drawn
 * with. A press drawn before the pick was stored (or by an older draw) starts nothing; the widget is drawn again.
 */
fun tapTarget(drawnWith: String?, current: String?): String? = current?.takeIf { it == drawnWith }

/** What a widget or the tile shows. */
sealed interface LauncherState {
    /** The tile has no macro yet. */
    data object Unset : LauncherState

    /** The macro was deleted, turned off, or lost its `manual` trigger for this place. */
    data object Missing : LauncherState

    /** [refused]: the last press could not be started (it was not accepted, or the start took too long). */
    data class Ready(val name: String, val running: Boolean, val last: LastRun?, val refused: Boolean = false) : LauncherState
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
    refused: Boolean = false,
): LauncherState {
    if (macroId == null) return LauncherState.Unset
    val doc = launchables(docs, deleting, source).firstOrNull { it.metadata.id == macroId } ?: return LauncherState.Missing
    val last = records.filter { it.macroId == macroId && !it.dryRun }.maxByOrNull { it.endedAt }
        ?.let { LastRun(it.status, it.kind, it.endedAt) }
    return LauncherState.Ready(doc.metadata.name, running, last, refused)
}

/** What opened the picker. The picker's activity is exported: only these two shapes are accepted. */
sealed interface PickerRequest {
    data class Widget(val widgetId: Int) : PickerRequest
    data object Tile : PickerRequest
}

const val ACTION_WIDGET_CONFIGURE = "android.appwidget.action.APPWIDGET_CONFIGURE"
const val ACTION_TILE_PREFERENCES = "android.service.quicksettings.action.QS_TILE_PREFERENCES"

/**
 * The request in an intent, or null. The action is checked first, and only then are the extras of that action read
 * ([widgetId], [tileComponent]): extras another app sent can be damaged, and reading them can throw (below API 33 a
 * damaged one surfaces as a [RuntimeException], `BadParcelableException`); a failed read refuses the request.
 * A widget needs a real widget id (above 0). A tile request may name the tile component (the system does) and then
 * it must be this app's own tile. Any other action is refused.
 */
fun pickerRequestOf(action: String?, widgetId: () -> Int, tileComponent: () -> String?, ownTile: String): PickerRequest? = try {
    when (action) {
        ACTION_WIDGET_CONFIGURE -> widgetId().let { if (it > 0) PickerRequest.Widget(it) else null }
        ACTION_TILE_PREFERENCES -> tileComponent().let { if (it == null || it == ownTile) PickerRequest.Tile else null }
        else -> null
    }
} catch (_: RuntimeException) {
    null
}

/** The id a picker may store: one of the macros it offers now. */
fun pickedMacroId(raw: String?, offered: List<MacroDoc>): String? = offered.firstOrNull { it.metadata.id == raw }?.metadata?.id

/**
 * The runs the widget and the tile started that have no record yet (in memory only). They tell the widget and tile
 * "running". An entry older than [STALE_MILLIS] is ignored, so a record that never came cannot keep "running" for
 * good (the surfaces are drawn again at that time). A press that could not be started is noted too ([refuse]): the
 * surface says "could not run" for [REFUSED_MILLIS] or until the next press.
 */
class LauncherRuns(private val now: () -> Long = System::currentTimeMillis) {
    private val started = ConcurrentHashMap<String, Pair<String, Long>>()
    private val refusedAt = ConcurrentHashMap<String, Long>()

    fun begin(runId: String, macroId: String) {
        started[runId] = macroId to now()
        refusedAt.remove(macroId)
    }

    fun refuse(macroId: String) {
        refusedAt[macroId] = now()
    }

    fun refused(macroId: String): Boolean = refusedAt[macroId]?.let { now() - it < REFUSED_MILLIS } == true

    fun isLauncherRun(runId: String): Boolean = started.containsKey(runId)

    /** The run has its record (or was refused). Returns the macro it belonged to. */
    fun finish(runId: String): String? = started.remove(runId)?.first

    fun running(macroId: String): Boolean = started.values.any { it.first == macroId && now() - it.second < STALE_MILLIS }

    companion object {
        const val STALE_MILLIS = 15 * 60_000L
        const val REFUSED_MILLIS = 2 * 60_000L
    }
}

enum class TapResult { STARTED, QUEUE_FULL, NOT_FOUND, NOT_ACCEPTED, NOT_READY }

/**
 * A press on the widget or the tile: the same way a run from the screen goes in (the firing is accepted in the ledger,
 * then queued per macro), with `source` in the trigger values. It reads the one macro file that was chosen
 * ([load]) and never the list of macros or their run history, so a slow first start does not hold it. Only the
 * ledger must be ready before the firing is accepted ([ledgerReady] waits for it up to a deadline and says false
 * after that: the press is refused and noted, never lost silently). Blocking in [load] and [submit]: call it off the main thread.
 */
class LauncherTapper(
    private val load: (String) -> StoredMacro?,
    private val deleting: (String) -> Boolean,
    private val runs: LauncherRuns,
    private val ledgerReady: suspend () -> Boolean = { true },
    private val submit: (StoredMacro, TriggerEvent, String) -> TriggerRuntime.Manual,
    private val newRunId: () -> String = { UUID.randomUUID().toString() },
) {
    suspend fun tap(macroId: String, source: LauncherSource): TapResult {
        val macro = load(macroId)
        if (macro == null || macro.document.metadata.id != macroId || deleting(macroId) || !launchableFrom(macro.document, source)) return TapResult.NOT_FOUND
        if (!ledgerReady()) {
            runs.refuse(macroId)
            return TapResult.NOT_READY
        }
        val runId = newRunId()
        runs.begin(runId, macroId)
        return when (submit(macro, launcherEvent(source), runId)) {
            TriggerRuntime.Manual.REQUESTED -> TapResult.STARTED
            // The dropped run gets its own record, which ends its entry in [runs].
            TriggerRuntime.Manual.QUEUE_FULL -> TapResult.QUEUE_FULL
            TriggerRuntime.Manual.NOT_ACCEPTED -> {
                runs.finish(runId)
                runs.refuse(macroId)
                TapResult.NOT_ACCEPTED
            }
        }
    }
}
