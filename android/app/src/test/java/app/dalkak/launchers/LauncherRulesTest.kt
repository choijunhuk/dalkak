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
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** Preferences in memory: [LauncherBindings] only needs the interface. */
private class MemoryPreferences : android.content.SharedPreferences {
    val values = mutableMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = values.toMutableMap()
    override fun getString(key: String, defValue: String?): String? = values[key] as String? ?: defValue
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String, defValue: Int) = defValue
    override fun getLong(key: String, defValue: Long) = defValue
    override fun getFloat(key: String, defValue: Float) = defValue
    override fun getBoolean(key: String, defValue: Boolean) = defValue
    override fun contains(key: String) = key in values
    override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
        private val puts = mutableMapOf<String, Any?>()
        private val removes = mutableSetOf<String>()
        override fun putString(key: String, value: String?) = apply { puts[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?) = apply { puts[key] = values }
        override fun putInt(key: String, value: Int) = apply { puts[key] = value }
        override fun putLong(key: String, value: Long) = apply { puts[key] = value }
        override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
        override fun remove(key: String) = apply { removes += key }
        override fun clear() = apply { values.clear() }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            removes.forEach(values::remove)
            values.putAll(puts)
        }
    }
}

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

    private fun request(action: String?, widgetId: Int = 0, tile: String? = null) =
        pickerRequestOf(action, { widgetId }, { tile }, ownTile)

    @Test
    fun theWidgetConfigureIntentNeedsARealWidgetId() {
        assertEquals(PickerRequest.Widget(7), request(ACTION_WIDGET_CONFIGURE, 7))
        assertNull(request(ACTION_WIDGET_CONFIGURE, 0))
        assertNull(request(ACTION_WIDGET_CONFIGURE, -3))
    }

    @Test
    fun theTilePreferencesIntentMayNameOnlyThisAppsTile() {
        assertEquals(PickerRequest.Tile, request(ACTION_TILE_PREFERENCES))
        assertEquals(PickerRequest.Tile, request(ACTION_TILE_PREFERENCES, tile = ownTile))
        assertNull(request(ACTION_TILE_PREFERENCES, tile = "other.app/.Tile"))
        assertNull(request(ACTION_TILE_PREFERENCES, tile = "?"))
    }

    @Test
    fun anyOtherIntentIsRefused() {
        assertNull(request(null, 7))
        assertNull(request("android.intent.action.VIEW", 7, ownTile))
    }

    // What another app sends can be damaged: reading the extras throws (BadParcelableException is a RuntimeException).
    private class Damaged : RuntimeException("damaged extras")

    @Test
    fun damagedExtrasRefuseTheRequestInsteadOfCrashingThePicker() {
        assertNull(pickerRequestOf(ACTION_WIDGET_CONFIGURE, { throw Damaged() }, { null }, ownTile))
        assertNull(pickerRequestOf(ACTION_TILE_PREFERENCES, { 0 }, { throw Damaged() }, ownTile))
    }

    @Test
    fun onlyTheExtrasOfTheActionAreRead() {
        // A tile request never touches the widget id, and a widget request never touches the tile component.
        assertEquals(PickerRequest.Tile, pickerRequestOf(ACTION_TILE_PREFERENCES, { throw Damaged() }, { null }, ownTile))
        assertEquals(PickerRequest.Widget(4), pickerRequestOf(ACTION_WIDGET_CONFIGURE, { 4 }, { throw Damaged() }, ownTile))
        // An action that is neither reads nothing at all.
        assertNull(pickerRequestOf("android.intent.action.VIEW", { throw Damaged() }, { throw Damaged() }, ownTile))
        assertNull(pickerRequestOf(null, { throw Damaged() }, { throw Damaged() }, ownTile))
    }

    // ---- a widget's press and its pick ----

    @Test
    fun aPressStartsOnlyTheMacroTheWidgetWasDrawnWith() {
        assertEquals("a", tapTarget("a", "a"))
        // The pick changed after the widget was drawn: the old press starts nothing.
        assertNull(tapTarget("a", "b"))
        assertNull(tapTarget(null, "b"))
        assertNull(tapTarget("a", null))
    }

    @Test
    fun aDrawThatOverlapsAPickNeverPutsTheOldMacroBackAndTheOldPressRunsNothing() {
        val bindings = LauncherBindings(MemoryPreferences())
        bindings.bindWidget(1, "old", "Old")
        // A draw reads the binding; the pick stores another one before the draw ends. The draw only reads.
        val drawnWith = bindings.widgetMacro(1)
        bindings.bindWidget(1, "new", "New")
        assertEquals("new", bindings.widgetMacro(1))
        // A press from the old draw does nothing; a press from the new draw runs the new macro.
        assertNull(tapTarget(drawnWith, bindings.widgetMacro(1)))
        assertEquals("new", tapTarget("new", bindings.widgetMacro(1)))
    }

    // ---- deleting a macro ----

    @Test
    fun aDeletedMacroLeavesNoWidgetOrTilePointingAtItSoTheSameIdMadeAgainIsNotRunByThem() {
        val bindings = LauncherBindings(MemoryPreferences())
        bindings.bindWidget(1, "deposit", "Deposit")
        bindings.bindWidget(2, "other", "Other")
        bindings.bindWidget(3, "deposit", "Deposit")
        bindings.bindTile("deposit", "Deposit")
        bindings.forgetMacro("deposit")
        assertNull(bindings.widgetMacro(1))
        assertNull(bindings.widgetName(1))
        assertNull(bindings.widgetMacro(3))
        assertNull(bindings.tileMacro())
        assertNull(bindings.tileName())
        assertEquals("other", bindings.widgetMacro(2))
        assertEquals("Other", bindings.widgetName(2))
        // The old widget says "cannot be found"; the tile asks for a choice.
        val remade = listOf(doc("deposit", true, manual()))
        assertEquals(LauncherState.Unset, launcherState(bindings.widgetMacro(1), LauncherSource.WIDGET, remade, emptySet(), emptyList(), false))
        assertEquals(LauncherState.Unset, launcherState(bindings.tileMacro(), LauncherSource.TILE, remade, emptySet(), emptyList(), false))
    }

    @Test
    fun aMacroOtherThanTheTilesIsLeftWhenAnotherIsForgotten() {
        val bindings = LauncherBindings(MemoryPreferences())
        bindings.bindTile("keep", "Keep")
        bindings.forgetMacro("other")
        assertEquals("keep", bindings.tileMacro())
    }

    // ---- what the surfaces show after a change ----

    @Test
    fun aRenameTurnOffOrTriggerChangeShowsOnTheSurfaceAtTheNextDraw() {
        val none = emptyList<RunSummary>()
        val renamed = MacroDoc(MacroMetadata("a", "New name", "1.0.1"), triggers = listOf(manual()))
        assertEquals(LauncherState.Ready("New name", false, null), launcherState("a", LauncherSource.WIDGET, listOf(renamed), emptySet(), none, false))
        assertEquals(LauncherState.Missing, launcherState("a", LauncherSource.WIDGET, listOf(doc("a", false, manual())), emptySet(), none, false))
        assertEquals(LauncherState.Missing, launcherState("a", LauncherSource.TILE, listOf(doc("a", true, timer)), emptySet(), none, false))
        // A new record shows as the last result.
        val ready = launcherState("a", LauncherSource.WIDGET, listOf(doc("a", true, manual())), emptySet(), listOf(summary("a", RunStatus.FAILED, 40)), false)
        assertEquals(LastRun(RunStatus.FAILED, RunKind.NORMAL, Instant.ofEpochSecond(40)), (ready as LauncherState.Ready).last)
    }

    @Test
    fun aRefusedPressShowsUntilTheNextPressOrTheTimeIsOut() {
        var now = 0L
        val runs = LauncherRuns { now }
        runs.refuse("a")
        assertTrue(runs.refused("a"))
        now = LauncherRuns.REFUSED_MILLIS + 1
        assertFalse(runs.refused("a"))
        runs.refuse("a")
        runs.begin("r", "a")
        assertFalse(runs.refused("a"))
        val state = launcherState("a", LauncherSource.WIDGET, listOf(doc("a", true, manual())), emptySet(), emptyList(), running = false, refused = true)
        assertEquals(LauncherState.Ready("Name of a", false, null, refused = true), state)
    }

    @Test
    fun onlyTheWidgetAndTheTileAreLauncherSources() {
        assertTrue(isLauncherSource("widget"))
        assertTrue(isLauncherSource("tile"))
        assertFalse(isLauncherSource("app"))
        assertFalse(isLauncherSource(null))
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
        var ledgerReady = true

        /** Files read for presses: only the chosen one is ever asked for. */
        val loaded = mutableListOf<String>()
        private val real = LauncherTapper(
            load = { id -> loaded += id; macros.firstOrNull { it.document.metadata.id == id } },
            deleting = { it in deleting }, runs = runs, ledgerReady = { ledgerReady },
            submit = { macro, event, runId -> submitted += Triple(macro.document.metadata.id, event, runId); result },
            newRunId = { "run-${submitted.size + 1}" },
        )
        val tapper = Blocking(real)
    }

    private class Blocking(private val real: LauncherTapper) {
        fun tap(macroId: String, source: LauncherSource) = runBlocking { real.tap(macroId, source) }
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
    fun aPressReadsOnlyTheChosenMacroFileSoALoadingHistoryOrListDoesNotHoldIt() {
        // The rig has no list of macros and no run history at all: the press needs the one file and the ledger.
        val rig = Rig(listOf(stored("a", manual()), stored("b", manual())))
        assertEquals(TapResult.STARTED, rig.tapper.tap("b", LauncherSource.TILE))
        assertEquals(listOf("b"), rig.loaded)
        assertEquals("b", rig.submitted.single().first)
    }

    @Test
    fun aPressThatTheLedgerIsNotReadyForInTimeIsRefusedAndShownAsSuchNeverLost() {
        val rig = Rig(listOf(stored("a", manual())))
        rig.ledgerReady = false
        assertEquals(TapResult.NOT_READY, rig.tapper.tap("a", LauncherSource.WIDGET))
        assertTrue(rig.submitted.isEmpty())
        assertTrue(rig.runs.refused("a"))
        assertFalse(rig.runs.running("a"))
    }

    @Test
    fun aPressTheLedgerDidNotAcceptIsShownAsCouldNotRun() {
        val rig = Rig(listOf(stored("a", manual())), TriggerRuntime.Manual.NOT_ACCEPTED)
        rig.tapper.tap("a", LauncherSource.WIDGET)
        assertTrue(rig.runs.refused("a"))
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
