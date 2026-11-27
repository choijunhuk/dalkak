package app.dalkak.launchers

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.runtime.TriggerRuntime
import app.dalkak.store.RunKind
import app.dalkak.store.RunSummary
import app.dalkak.store.StoredMacro
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherRulesTest {
    private fun doc(id: String, enabled: Boolean = true, vararg triggers: Trigger) =
        MacroDoc(MacroMetadata(id, "Name of $id", "1.0.0", enabled = enabled), triggers = triggers.toList())

    private fun manual(source: Any? = null) = Trigger("manual", if (source == null) emptyMap() else mapOf("source" to source))
    private val timer = Trigger("time.every", mapOf("interval" to "15m"))

    // ---- which macros are targets ----

    @Test
    fun aManualTriggerWithoutASourceOrWithTheRightOneMakesATarget() {
        assertTrue(launchableFrom(doc("a", true, manual()), LauncherSource.WIDGET))
        assertTrue(launchableFrom(doc("a", true, manual("")), LauncherSource.TILE))
        assertTrue(launchableFrom(doc("a", true, manual("widget")), LauncherSource.WIDGET))
        assertTrue(launchableFrom(doc("a", true, manual("tile")), LauncherSource.TILE))
        assertTrue(launchableFrom(doc("a", true, timer, manual("tile")), LauncherSource.TILE))
    }

    @Test
    fun aMacroThatIsAppOnlyOrForTheOtherPlaceIsNotATarget() {
        assertFalse(launchableFrom(doc("a", true, manual("app")), LauncherSource.WIDGET))
        assertFalse(launchableFrom(doc("a", true, manual("app")), LauncherSource.TILE))
        assertFalse(launchableFrom(doc("a", true, manual("tile")), LauncherSource.WIDGET))
        assertFalse(launchableFrom(doc("a", true, manual("widget")), LauncherSource.TILE))
        // A value that is not text is no "empty" value.
        assertFalse(launchableFrom(doc("a", true, manual(5)), LauncherSource.WIDGET))
    }

    @Test
    fun aMacroWithoutAManualTriggerOrTurnedOffIsNotATarget() {
        assertFalse(launchableFrom(doc("a", true, timer), LauncherSource.WIDGET))
        assertFalse(launchableFrom(doc("a", true), LauncherSource.WIDGET))
        assertFalse(launchableFrom(doc("a", false, manual()), LauncherSource.WIDGET))
    }

    @Test
    fun aMacroBeingDeletedIsNotOffered() {
        val docs = listOf(doc("keep", true, manual()), doc("going", true, manual()))
        assertEquals(listOf("keep"), launchables(docs, setOf("going"), LauncherSource.WIDGET).map { it.metadata.id })
    }

    // ---- the state a widget shows ----

    private fun summary(macro: String, status: RunStatus, ended: Long, kind: RunKind = RunKind.NORMAL, dryRun: Boolean = false) =
        RunSummary("r$ended", macro, "1.0.0", "manual", Instant.ofEpochSecond(ended), Instant.ofEpochSecond(ended), status, dryRun, null, null, kind)

    @Test
    fun aWidgetPointingAtAMissingTurnedOffOrNoLongerManualMacroSaysItCannotBeFound() {
        val none = emptyList<RunSummary>()
        assertEquals(LauncherState.Missing, launcherState("gone", LauncherSource.WIDGET, emptyList(), emptySet(), none, false))
        assertEquals(LauncherState.Missing, launcherState("a", LauncherSource.WIDGET, listOf(doc("a", false, manual())), emptySet(), none, false))
        assertEquals(LauncherState.Missing, launcherState("a", LauncherSource.WIDGET, listOf(doc("a", true, timer)), emptySet(), none, false))
        assertEquals(LauncherState.Missing, launcherState("a", LauncherSource.WIDGET, listOf(doc("a", true, manual("app"))), emptySet(), none, false))
        // Deletion has begun: gone, whatever the list still says.
        assertEquals(LauncherState.Missing, launcherState("a", LauncherSource.WIDGET, listOf(doc("a", true, manual())), setOf("a"), none, false))
        assertEquals(LauncherState.Unset, launcherState(null, LauncherSource.TILE, emptyList(), emptySet(), none, false))
    }

    @Test
    fun aReadyWidgetShowsTheNameTheNewestRealRunAndWhetherARunIsGoing() {
        val records = listOf(
            summary("a", RunStatus.SUCCESS, 10),
            summary("a", RunStatus.FAILED, 30),
            summary("a", RunStatus.SUCCESS, 50, dryRun = true),
            summary("other", RunStatus.SUCCESS, 90),
        )
        val state = launcherState("a", LauncherSource.WIDGET, listOf(doc("a", true, manual())), emptySet(), records, running = true)
        assertEquals(LauncherState.Ready("Name of a", true, LastRun(RunStatus.FAILED, RunKind.NORMAL, Instant.ofEpochSecond(30))), state)
        val first = launcherState("a", LauncherSource.WIDGET, listOf(doc("a", true, manual())), emptySet(), emptyList(), false)
        assertEquals(LauncherState.Ready("Name of a", false, null), first)
    }

    @Test
    fun aDroppedRunIsNotASuccessEvenWhenItsStatusWords() {
        assertFalse(LastRun(RunStatus.SUCCESS, RunKind.DROPPED, Instant.EPOCH).succeeded)
        assertTrue(LastRun(RunStatus.SUCCESS, RunKind.NORMAL, Instant.EPOCH).succeeded)
    }

    // ---- what the picker accepts ----

    private val ownTile = "app.dalkak/.launchers.LauncherTileService"

    @Test
    fun theWidgetConfigureIntentNeedsARealWidgetId() {
        assertEquals(PickerRequest.Widget(7), pickerRequestOf(ACTION_WIDGET_CONFIGURE, 7, null, ownTile))
        assertNull(pickerRequestOf(ACTION_WIDGET_CONFIGURE, 0, null, ownTile))
        assertNull(pickerRequestOf(ACTION_WIDGET_CONFIGURE, -3, null, ownTile))
    }

    @Test
    fun theTilePreferencesIntentMayNameOnlyThisAppsTile() {
        assertEquals(PickerRequest.Tile, pickerRequestOf(ACTION_TILE_PREFERENCES, 0, null, ownTile))
        assertEquals(PickerRequest.Tile, pickerRequestOf(ACTION_TILE_PREFERENCES, 0, ownTile, ownTile))
        assertNull(pickerRequestOf(ACTION_TILE_PREFERENCES, 0, "other.app/.Tile", ownTile))
        assertNull(pickerRequestOf(ACTION_TILE_PREFERENCES, 0, "?", ownTile))
    }

    @Test
    fun anyOtherIntentIsRefused() {
        assertNull(pickerRequestOf(null, 7, null, ownTile))
        assertNull(pickerRequestOf("android.intent.action.VIEW", 7, ownTile, ownTile))
    }

    @Test
    fun onlyAMacroThatIsOfferedCanBeStored() {
        val offered = listOf(doc("a", true, manual()), doc("b", true, manual()))
        assertEquals("a", pickedMacroId("a", offered))
        assertNull(pickedMacroId("../a", offered))
        assertNull(pickedMacroId("c", offered))
        assertNull(pickedMacroId(null, offered))
    }

    // ---- a press ----

    private class Rig(val macros: List<StoredMacro>, var result: TriggerRuntime.Manual = TriggerRuntime.Manual.REQUESTED) {
        val runs = LauncherRuns()
        val submitted = mutableListOf<Triple<String, TriggerEvent, String>>()
        var deleting = emptySet<String>()
        val tapper = LauncherTapper(
            macros = { macros }, deleting = { it in deleting }, runs = runs,
            submit = { macro, event, runId -> submitted += Triple(macro.document.metadata.id, event, runId); result },
            newRunId = { "run-${submitted.size + 1}" },
        )
    }

    private fun stored(id: String, vararg triggers: Trigger) = StoredMacro("", doc(id, true, *triggers))

    @Test
    fun aPressSubmitsAManualRunWithTheSourceInTheTriggerValuesAndMarksItRunning() {
        val rig = Rig(listOf(stored("a", manual())))
        assertEquals(TapResult.STARTED, rig.tapper.tap("a", LauncherSource.WIDGET))
        val (id, event, runId) = rig.submitted.single()
        assertEquals("a", id)
        assertEquals("manual", event.typeId)
        assertEquals(mapOf("source" to "widget"), event.values)
        assertEquals("run-1", runId)
        assertTrue(rig.runs.running("a"))
        assertTrue(rig.runs.isLauncherRun("run-1"))
        assertEquals("a", rig.runs.finish("run-1"))
        assertFalse(rig.runs.running("a"))
    }

    @Test
    fun theTileSendsItsOwnSource() {
        val rig = Rig(listOf(stored("a", manual("tile"))))
        rig.tapper.tap("a", LauncherSource.TILE)
        assertEquals(mapOf("source" to "tile"), rig.submitted.single().second.values)
    }

    @Test
    fun aPressOnAMacroThatIsNotATargetSubmitsNothing() {
        val rig = Rig(listOf(stored("app-only", manual("app")), stored("timer", timer), stored("going", manual())))
        rig.deleting = setOf("going")
        assertEquals(TapResult.NOT_FOUND, rig.tapper.tap("app-only", LauncherSource.WIDGET))
        assertEquals(TapResult.NOT_FOUND, rig.tapper.tap("timer", LauncherSource.WIDGET))
        assertEquals(TapResult.NOT_FOUND, rig.tapper.tap("going", LauncherSource.WIDGET))
        assertEquals(TapResult.NOT_FOUND, rig.tapper.tap("nope", LauncherSource.TILE))
        assertTrue(rig.submitted.isEmpty())
        assertFalse(rig.runs.running("app-only"))
    }

    @Test
    fun aRunTheLedgerDidNotAcceptIsNotRunning() {
        val rig = Rig(listOf(stored("a", manual())), TriggerRuntime.Manual.NOT_ACCEPTED)
        assertEquals(TapResult.NOT_ACCEPTED, rig.tapper.tap("a", LauncherSource.WIDGET))
        assertFalse(rig.runs.running("a"))
        assertFalse(rig.runs.isLauncherRun("run-1"))
    }

    @Test
    fun aFullQueueIsReportedAndLeavesTheEndToTheDroppedRecord() {
        val rig = Rig(listOf(stored("a", manual())), TriggerRuntime.Manual.QUEUE_FULL)
        assertEquals(TapResult.QUEUE_FULL, rig.tapper.tap("a", LauncherSource.WIDGET))
        assertTrue(rig.runs.isLauncherRun("run-1"))
    }

    @Test
    fun aRunWhoseRecordNeverCameStopsShowingAsRunningAfterAWhile() {
        var now = 0L
        val runs = LauncherRuns { now }
        runs.begin("r", "a")
        now = 14 * 60_000L
        assertTrue(runs.running("a"))
        now = 16 * 60_000L
        assertFalse(runs.running("a"))
    }
}
