package app.dalkak.runtime

import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.service.ServiceSupervisor
import app.dalkak.store.JsonRunStore
import app.dalkak.store.MacroStore
import app.dalkak.store.RunKind
import app.dalkak.triggers.AlarmSlot
import app.dalkak.triggers.Firing
import app.dalkak.triggers.FiringLedger
import app.dalkak.triggers.LedgerJson
import app.dalkak.triggers.LedgerState
import app.dalkak.triggers.NotificationInfo
import app.dalkak.triggers.Outcome
import app.dalkak.triggers.ProblemKind
import app.dalkak.triggers.Registration
import app.dalkak.triggers.Stage
import app.dalkak.triggers.TriggerEvents
import app.dalkak.triggers.TriggerSpec
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The assembly of start, ledger, alarms, queue and service, with the device replaced by fakes.
 * "A restart" is a new [Process] on the same [Device]: nothing in memory survives, the files do.
 */
class TriggerRuntimeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val utc = ZoneId.of("UTC")

    /** What survives a process: the folder, the ledger file, the boot counter. */
    private inner class Device(val clock: FakeClock = FakeClock(morning)) {
        val dir: File = temporary.newFolder()
        val ledgerFile = MemoryLedgerFile()
        @Volatile var bootCount: Int? = 1

        fun process(
            handler: ActionHandler = ActionHandler { _, _ -> emptyMap() },
            maxPending: Int = 10,
            waitMillis: Long = 9_000L,
            intentEnabled: () -> Boolean = { true },
            listingKnown: () -> Boolean = { true },
        ) = Process(this, handler, maxPending, waitMillis, intentEnabled, listingKnown)

        /** Writes the ledger a process that died left: [firings] were its own (another session). */
        fun leave(state: LedgerState) {
            ledgerFile.text = LedgerJson.encode(state)
        }
    }

    private inner class Process(
        val device: Device,
        val handler: ActionHandler,
        maxPending: Int,
        waitMillis: Long,
        intentEnabled: () -> Boolean,
        listingKnown: () -> Boolean,
    ) {
        val clock = device.clock
        val macros = MacroStore(File(device.dir, "macros"))
        val source = FlakyMacros(macros)
        val ledger = FiringLedger(device.ledgerFile) { clock.wallMillis }
        val runs = FlakyRunStore(JsonRunStore(File(device.dir, "runs"), protect = {
            val state = ledger.current() ?: throw IOException("unknown")
            ({ id: String -> id in state.firings || state.slots.values.any { it.firingId == id } })
        }))
        val alarms = FakeAlarms()
        val service = FakeService()
        val notices = FakeNotices()
        val wake = FakeWake()
        val serviceRunning = MutableStateFlow(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** What the pipeline reported for each saved record: the record, its kind and the source its firing carried. */
        val savedWithSource: MutableList<Triple<RunRecord, RunKind, String?>> = Collections.synchronizedList(mutableListOf())
        val pipeline = RunPipeline(
            scope = scope, macros = source, runs = runs, ledger = ledger,
            executorFor = { lookup -> Executor(handler, macroLookup = lookup) },
            messages = TestMessages, hashOf = { "hash" }, clock = { clock.now() }, maxPending = maxPending, wake = wake,
            retryPause = { delay(20) },
            onRecordSaved = { record, kind, source -> savedWithSource += Triple(record, kind, source) },
        )
        val triggers = TriggerRuntime(
            scope, source, pipeline, ledger, alarms, ServiceSupervisor(service, notices, serviceRunning), notices, TestMessages, clock,
            docs = { macros.listAll().macros.map { it.document } },
            unreadableIds = { macros.listAll().broken.map { it.id }.toSet() },
            listingKnown = listingKnown, bootCount = { device.bootCount }, intentEnabled = intentEnabled, zone = { utc }, waitMillis = waitMillis,
            ownPackage = OWN_PACKAGE,
        )

        /** The same steps as `MacroRuntime.start`. */
        fun start() = runBlocking {
            triggers.recoverStale(macros.idsOnDisk())
            triggers.releaseStart()
        }

        fun records(id: String) = runs.history(id, 0, 300).records
        fun state() = checkNotNull(ledger.current())
        fun slot() = state().slots.values.single()
        fun firings() = state().firings

        fun waitUntil(what: String, condition: () -> Boolean) = runBlocking {
            try {
                withTimeout(5_000) { while (!condition()) delay(10) }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("timed out waiting for $what")
            }
        }

        fun idle() {
            waitUntil("no runs in flight") { pipeline.activeRuns() == 0 }
            waitUntil("the ledger is settled") { ledger.current()?.firings.orEmpty().values.none { it.session != "dead" } }
        }
    }

    private fun yaml(id: String, whenClause: String, title: String = "t") = """
        dalkak: 1
        id: $id
        name: $id
        version: 1.0.0
        when: $whenClause
        do:
          - notify: { title: '$title', text: x }
    """.trimIndent()

    private fun alarmYaml(at: String = "08:30", id: String = "alarm") = yaml(id, "[{ time.at: { at: \"$at\" } }]")
    private val intentYaml = yaml("pc", "[{ intent.received: { action: app.test.GO } }]", title = "{{trigger.n}}")

    private fun firing(slot: AlarmSlot) = AlarmFiring(slot.firingId, slot.macroId, slot.index, slot.revision, slot.typeId, slot.macroVersion)

    private val OWN_PACKAGE = "app.dalkak"
    private val morning = Instant.parse("2026-11-27T07:00:00Z").toEpochMilli()
    private val dueToday = Instant.parse("2026-11-27T08:30:00Z").toEpochMilli()
    private val dueTomorrow = Instant.parse("2026-11-28T08:30:00Z").toEpochMilli()

    private fun deliver(process: Process, slot: AlarmSlot) {
        val ticket = process.triggers.commitAlarm(firing(slot)) ?: return
        val finished = CompletableDeferred<Unit>()
        process.triggers.dispatchAlarm(ticket) { finished.complete(Unit) }
        runBlocking { withTimeout(5_000) { finished.await() } }
    }

    private fun countingHandler(ran: AtomicInteger) = ActionHandler { _, _ -> ran.incrementAndGet(); emptyMap() }

    /** A firing of a process that died, at [stage]. */
    private fun deadFiring(slot: AlarmSlot, stage: Stage, outcome: Outcome? = null) = Firing(
        slot.firingId, slot.macroId, 0, slot.macroVersion, slot.typeId, slot.revision, stage, dueToday + 1_000, "dead", slot.dueMillis, outcome = outcome,
    )

    /** The ledger after the alarm's arrival, with the firing at [stage] and the slot moved on, as a dying process left it. */
    private fun diedAt(device: Device, stage: Stage, outcome: Outcome? = null): AlarmSlot {
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        device.clock.wallMillis = dueToday + 1_000
        val state = first.state()
        device.leave(state.copy(
            slots = state.slots + (slot.key to slot.after(device.clock.wallMillis, utc)),
            firings = mapOf(slot.firingId to deadFiring(slot, stage, outcome)),
        ))
        return slot
    }

    // ---- start order ----

    @Test
    fun aFreshProcessWokenByTheAlarmRunsAfterThePlanExistsAndRecordsOnce() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        assertEquals(dueToday, slot.dueMillis)

        // The process dies. The alarm wakes a new one: the receiver commits before the plan exists.
        device.clock.wallMillis = dueToday + 2_000
        val second = device.process()
        val ticket = second.triggers.commitAlarm(firing(slot))!!
        val finished = CompletableDeferred<Unit>()
        second.triggers.dispatchAlarm(ticket) { finished.complete(Unit) }
        // The broadcast waits for the start; nothing ran yet and the arrival is on disk, in one write with the slot.
        val onDisk = LedgerJson.decode(device.ledgerFile.text!!)
        assertEquals(Stage.ARRIVED, onDisk.firings.getValue(slot.firingId).stage)
        assertEquals(dueTomorrow, onDisk.slots.getValue(slot.key).dueMillis)
        assertTrue(second.records("alarm").isEmpty())
        // The next alarm was set from the committed slot, without the plan.
        assertEquals(dueTomorrow, second.alarms.sets.last().dueMillis)

        second.start()
        runBlocking { withTimeout(5_000) { finished.await() } }
        second.idle()
        val only = second.records("alarm").single()
        assertEquals(slot.firingId, only.id)
        assertEquals(RunKind.NORMAL, only.kind)
        assertEquals(RunStatus.SUCCESS, only.status)
        assertEquals("time.at", only.triggerType)
        assertTrue(second.firings().isEmpty())
    }

    @Test
    fun aPlanThatIsLateDoesNotLoseTheFiringEvenWhenTheBroadcastGivesUp() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        device.clock.wallMillis = dueToday
        // Process B: the broadcast ends after 50 ms because the start never came; only "arrived" is left.
        val second = device.process(waitMillis = 50)
        val finished = CompletableDeferred<Unit>()
        second.triggers.dispatchAlarm(second.triggers.commitAlarm(firing(slot))!!) { finished.complete(Unit) }
        runBlocking { withTimeout(5_000) { finished.await() } }
        assertEquals(Stage.ARRIVED, second.firings().getValue(slot.firingId).stage)
        assertTrue(second.records("alarm").isEmpty())
        // The process is killed. The next start settles it: one record, "not started".
        val third = device.process()
        third.start()
        val record = third.records("alarm").single()
        assertEquals(slot.firingId, record.id)
        assertEquals(RunKind.NOT_STARTED, record.kind)
        assertEquals("arrived only", record.failureReason)
        assertTrue(third.firings().isEmpty())
    }

    @Test
    fun aPlanThatIsLateButComesRunsTheFiringAfterwards() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        device.clock.wallMillis = dueToday
        val second = device.process(waitMillis = 50)
        val finished = CompletableDeferred<Unit>()
        second.triggers.dispatchAlarm(second.triggers.commitAlarm(firing(slot))!!) { finished.complete(Unit) }
        runBlocking { withTimeout(5_000) { finished.await() } }
        // The broadcast has ended, the start comes later: the run still happens, once.
        second.start()
        second.waitUntil("record") { second.records("alarm").isNotEmpty() }
        assertEquals(RunKind.NORMAL, second.records("alarm").single().kind)
        assertEquals(slot.firingId, second.records("alarm").single().id)
    }

    // ---- crash points ----

    private fun crashScenario(kind: RunKind, reason: String?, prepare: (Device) -> AlarmSlot) {
        val device = Device()
        val slot = prepare(device)
        val ran = AtomicInteger()
        val restarted = device.process(handler = countingHandler(ran))
        restarted.start()
        val records = restarted.records("alarm")
        assertEquals(records.toString(), 1, records.count { it.id == slot.firingId })
        assertEquals(1, records.size)
        // What the record says must be what happened, and nothing runs again.
        assertEquals(kind, records.single().kind)
        // A success has no failure reason in the list; the note that the steps are lost is on the record.
        assertEquals(reason, records.single().failureReason ?: restarted.runs.load("alarm", slot.firingId)!!.record.errorMessage)
        assertEquals(0, ran.get())
        assertTrue(restarted.firings().isEmpty())
        // The slot moved on with the arrival: no alarm is set again for the firing.
        assertTrue(restarted.alarms.sets.none { it.firingId == slot.firingId })
        // A second restart changes nothing.
        val again = device.process()
        again.start()
        assertEquals(1, again.records("alarm").size)
    }

    @Test
    fun aProcessKilledRightAfterTheArrivalLeavesExactlyOneRecord() = crashScenario(RunKind.NOT_STARTED, "arrived only") { device ->
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        device.clock.wallMillis = dueToday + 1_000
        // The real commit of a process that dies right after it.
        assertNotNull(device.process().triggers.commitAlarm(firing(slot)))
        slot
    }

    @Test
    fun aProcessKilledWhileTheRunWaitedInTheQueueLeavesOneNotStartedRecord() =
        crashScenario(RunKind.NOT_STARTED, "interrupted before start") { device -> diedAt(device, Stage.QUEUED) }

    @Test
    fun aProcessKilledWhileTheRunIsGoingOnLeavesExactlyOneInterruptedRecord() =
        crashScenario(RunKind.INTERRUPTED, "interrupted while running") { device -> diedAt(device, Stage.RUNNING) }

    @Test
    fun aProcessKilledWhileTheActionRanForRealLeavesOneInterruptedRecord() = crashScenario(RunKind.INTERRUPTED, "interrupted while running") { device ->
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        device.clock.wallMillis = dueToday + 1_000
        // The action never returns, as if the process died in the middle of it.
        val dying = device.process(handler = ActionHandler { _, _ -> CompletableDeferred<Unit>().await(); emptyMap() })
        dying.start()
        dying.triggers.dispatchAlarm(dying.triggers.commitAlarm(firing(slot))!!) {}
        dying.waitUntil("RUNNING") { dying.firings()[slot.firingId]?.stage == Stage.RUNNING }
        slot
    }

    @Test
    fun aProcessKilledAfterTheOutcomeButBeforeTheRecordMakesTheRecordFromTheLedger() =
        crashScenario(RunKind.NORMAL, "(no steps)") { device ->
            diedAt(device, Stage.DONE, Outcome(RunKind.NORMAL, RunStatus.SUCCESS, dueToday + 1_000, dueToday + 2_000, null))
        }

    @Test
    fun aProcessKilledAfterTheRecordWasSavedLeavesExactlyOneRecord() = crashScenario(RunKind.NORMAL, null) { device ->
        val slot = diedAt(device, Stage.DONE, Outcome(RunKind.NORMAL, RunStatus.SUCCESS, dueToday + 1_000, dueToday + 2_000, null))
        // The record reached the disk; only the removal from the ledger was missed.
        device.process().runs.saveIfAbsent(
            RunRecord(slot.firingId, "alarm", "1.0.0", "time.at", Instant.ofEpochMilli(dueToday + 1_000), Instant.ofEpochMilli(dueToday + 2_000), RunStatus.SUCCESS, emptyList(), false),
            null, RunKind.NORMAL,
        )
        slot
    }

    @Test
    fun reconcilingTwiceAddsNoRecords() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        device.clock.wallMillis = dueToday + 3 * 60 * 60_000L // far past the grace: lost
        device.leave(first.state().copy(firings = mapOf("run-x" to deadFiring(slot, Stage.QUEUED).copy(id = "run-x"))))
        val second = device.process()
        second.start()
        assertEquals(2, second.records("alarm").size) // the not-started one and the missed one
        runBlocking {
            second.triggers.recoverStale(second.macros.idsOnDisk())
            second.triggers.applyPlan(rearm = true)
            second.triggers.applyPlan(rearm = true)
        }
        assertEquals(2, second.records("alarm").size)
        assertEquals(1, second.records("alarm").count { it.id == slot.firingId })
    }

    // ---- plan updates ----

    @Test
    fun applyingThePlanWhileTodaysAlarmIsLateNeitherCancelsNorMovesIt() {
        val device = Device()
        val process = device.process()
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.slot()
        val setsBefore = process.alarms.sets.size
        // Screen opened five minutes after the time: the delayed alarm is still inside its grace.
        device.clock.wallMillis = dueToday + 5 * 60_000L
        runBlocking { repeat(3) { process.triggers.applyPlan() } }
        assertEquals(slot, process.slot())
        assertEquals(setsBefore, process.alarms.sets.size)
        assertTrue(process.alarms.cancels.isEmpty())
        assertTrue(process.records("alarm").isEmpty())
    }

    @Test
    fun aMacroSavedWithoutChangingItsTriggerKeepsItsAlarm() {
        val process = Device().process()
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.slot()
        val setsBefore = process.alarms.sets.size
        process.macros.save(alarmYaml().replace("name: alarm", "name: renamed").replace("version: 1.0.0", "version: 1.1.0"), "alarm")
        runBlocking { process.triggers.applyPlan() }
        assertEquals(slot.firingId, process.slot().firingId)
        assertEquals(slot.dueMillis, process.slot().dueMillis)
        assertEquals("1.1.0", process.slot().macroVersion)
        assertEquals(setsBefore, process.alarms.sets.size)
    }

    @Test
    fun anAlarmThatLostItsPlaceByAForceStopIsMissedOnceAndTheNextOneIsSet() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        // Force stopped (or the app was replaced): alarms are gone and nothing arrives. Back at 10:00.
        device.clock.wallMillis = Instant.parse("2026-11-27T10:00:00Z").toEpochMilli()
        val second = device.process()
        second.start()
        val missed = second.records("alarm").single()
        assertEquals(slot.firingId, missed.id)
        assertEquals(RunKind.MISSED, missed.kind)
        assertEquals(dueTomorrow, second.slot().dueMillis)
        assertTrue(second.alarms.sets.any { it.dueMillis == dueTomorrow })
        assertTrue(second.firings().isEmpty())
        val third = device.process()
        third.start()
        assertEquals(1, third.records("alarm").size)
    }

    @Test
    fun anAlarmThatIsOnlyLateWithinItsGraceIsSetAgainNotMissed() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        device.clock.wallMillis = dueToday + 4 * 60_000L
        val second = device.process()
        second.start()
        assertTrue(second.records("alarm").isEmpty())
        assertEquals(slot, second.slot())
        // Set again with its own time, which is in the past: Android delivers it at once.
        assertEquals(slot, second.alarms.sets.last())
    }

    @Test
    fun anAlarmOfASlotThatWasReplacedIsIgnoredAndTheNewSlotIsUntouched() {
        val device = Device()
        val ran = AtomicInteger()
        val process = device.process(handler = countingHandler(ran))
        process.macros.save(alarmYaml("08:30"))
        process.start()
        val old = process.slot()
        // The user moves the time to 09:00 before the old alarm rings.
        process.macros.save(alarmYaml("09:00"), "alarm")
        runBlocking { process.triggers.applyPlan() }
        val replacement = process.slot()
        assertTrue(replacement.revision != old.revision && replacement.firingId != old.firingId)
        val setsBefore = process.alarms.sets.size
        // The old alarm is delivered anyway: it was never accepted, so nothing runs and nothing is recorded.
        device.clock.wallMillis = dueToday
        assertNull(process.triggers.commitAlarm(firing(old)))
        assertEquals(0, ran.get())
        assertTrue(process.records("alarm").isEmpty())
        assertEquals(setsBefore, process.alarms.sets.size)
        assertEquals(replacement, process.slot())
    }

    @Test
    fun anAlarmForATriggerEditedWhileTheAppWasDeadIsNotStartedAndTheNewDefinitionIsSet() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml("08:30"))
        first.start()
        val old = first.slot()
        first.macros.save(alarmYaml("09:00"), "alarm") // edited on disk, the process then died
        device.clock.wallMillis = dueToday
        val second = device.process()
        val finished = CompletableDeferred<Unit>()
        second.triggers.dispatchAlarm(second.triggers.commitAlarm(firing(old))!!) { finished.complete(Unit) }
        second.start()
        runBlocking { withTimeout(5_000) { finished.await() } }
        second.waitUntil("record") { second.records("alarm").isNotEmpty() }
        assertEquals(RunKind.NOT_STARTED, second.records("alarm").single().kind)
        assertEquals("trigger changed", second.records("alarm").single().failureReason)
        assertEquals(Instant.parse("2026-11-27T09:00:00Z").toEpochMilli(), second.slot().dueMillis)
        assertEquals(9, second.slot().hour)
    }

    // ---- writes that fail ----

    private val intentRegistration get() = Registration("pc", "1.0.0", 0, TriggerSpec.IntentReceived("app.test.GO"))

    private fun triggerRun(process: Process, n: Int = 0) =
        process.triggers.fire(intentRegistration, TriggerEvent("intent.received", mapOf("n" to "run-$n")))

    @Test
    fun aRunWhoseRunningStageCannotBeWrittenDoesNotRunAndIsNotStarted() {
        val ran = AtomicInteger()
        val device = Device()
        val process = device.process(handler = countingHandler(ran))
        process.macros.save(intentYaml)
        process.start()
        device.ledgerFile.failWriteWhen = { "\"stage\":\"RUNNING\"" in it }
        assertTrue(triggerRun(process))
        process.idle()
        assertEquals(0, ran.get())
        val record = process.records("pc").single()
        assertEquals(RunKind.NOT_STARTED, record.kind)
        assertEquals("no journal", record.failureReason)
    }

    @Test
    fun aBroadcastWhoseArrivalCannotBeWrittenIsNotAcceptedAndTheUserIsTold() {
        val ran = AtomicInteger()
        val device = Device()
        val process = device.process(handler = countingHandler(ran))
        process.macros.save(intentYaml)
        process.start()
        device.ledgerFile.failWrite = true
        assertFalse(triggerRun(process))
        assertEquals(1, process.notices.lost.get())
        process.idle()
        assertEquals(0, ran.get())
        assertTrue(process.records("pc").isEmpty())
    }

    @Test
    fun aRecordThatCannotBeSavedIsTriedAgainInTheSameProcessAndTheActionRunsOnce() {
        val ran = AtomicInteger()
        val device = Device()
        val process = device.process(handler = countingHandler(ran))
        process.macros.save(intentYaml)
        process.start()
        process.runs.failNextSaves.set(5)
        assertTrue(triggerRun(process))
        process.idle()
        assertEquals(1, ran.get())
        assertEquals(listOf(RunKind.NORMAL), process.records("pc").map { it.kind })
        assertTrue(process.firings().isEmpty())
    }

    @Test
    fun aRecordThatCouldNotBeSavedBeforeAKillIsMadeFromTheLedgerWithoutRunningAgain() {
        val ran = AtomicInteger()
        val device = Device()
        val process = device.process(handler = countingHandler(ran))
        process.macros.save(intentYaml)
        process.start()
        process.runs.failNextSaves.set(Int.MAX_VALUE)
        assertTrue(triggerRun(process))
        process.waitUntil("outcome") { process.firings().values.singleOrNull()?.stage == Stage.DONE }
        // Killed while the record keeps failing.
        val restarted = device.process(handler = countingHandler(ran))
        restarted.start()
        val record = restarted.records("pc").single()
        assertEquals(RunKind.NORMAL, record.kind)
        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals("(no steps)", record.failureReason ?: restarted.runs.load("pc", record.id)!!.record.errorMessage)
        assertEquals(1, ran.get())
        assertTrue(restarted.firings().isEmpty())
    }

    @Test
    fun aNotStartedRecordThatCannotBeSavedIsKeptInTheLedgerAndWrittenLater() {
        val device = Device()
        val process = device.process()
        process.macros.save(intentYaml)
        process.start()
        File(device.dir, "macros/pc.yaml").writeText("dalkak: 1\nid: pc\nname: [broken\n")
        process.runs.failNextSaves.set(Int.MAX_VALUE)
        assertTrue(triggerRun(process))
        process.waitUntil("outcome") { process.firings().values.singleOrNull()?.stage == Stage.DONE }
        assertTrue(process.records("pc").isEmpty())
        val restarted = device.process()
        restarted.start()
        assertEquals(listOf(RunKind.NOT_STARTED), restarted.records("pc").map { it.kind })
        assertTrue(restarted.firings().isEmpty())
    }

    @Test
    fun anExceptionThatIsNotAnIoErrorBecomesTheFailureRecordOfThatRunOnly() {
        val calls = AtomicInteger()
        val process = Device().process(handler = ActionHandler { _, _ ->
            if (calls.incrementAndGet() == 1) throw IllegalStateException("boom") else emptyMap()
        })
        process.macros.save(intentYaml)
        process.start()
        triggerRun(process, n = 1)
        triggerRun(process, n = 2)
        process.idle()
        val records = process.records("pc")
        assertEquals(2, records.size)
        assertEquals(1, records.count { it.status == RunStatus.SUCCESS })
        assertEquals(1, records.count { it.status == RunStatus.FAILED })
        assertTrue(process.firings().isEmpty())
    }

    // ---- queue ----

    @Test
    fun threeHundredSubmissionsRunInTheOrderTheyWereSubmitted() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val process = Device().process(maxPending = 300, handler = ActionHandler { _, params ->
            seen += params.getValue("title") as String
            emptyMap()
        })
        process.macros.save(intentYaml)
        process.start()
        repeat(300) { assertTrue(triggerRun(process, n = it)) }
        process.idle()
        assertEquals((0 until 300).map { "run-$it" }, seen.toList())
        // The store keeps the newest 200 records; every run left one and the ledger is empty.
        assertEquals(200, process.runs.history("pc", 0, 300).records.size)
        assertTrue(process.firings().isEmpty())
        assertEquals(process.wake.acquired.get(), process.wake.released.get())
    }

    @Test
    fun aMacroDeletedAndMadeAgainDoesNotOverlapItsOldRunsAndKeepsItsOwnCount() {
        val gate = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val overlapped = AtomicInteger()
        val process = Device().process(maxPending = 3, handler = ActionHandler { _, _ ->
            if (running.incrementAndGet() > 1) overlapped.incrementAndGet()
            gate.await()
            running.decrementAndGet()
            emptyMap()
        })
        process.macros.save(intentYaml)
        process.start()
        (1..3).forEach { triggerRun(process, n = it) }
        process.waitUntil("first run started") { running.get() == 1 }
        // Delete, make again under the same id.
        runBlocking { process.triggers.deleteMacro("pc") }
        process.macros.save(intentYaml)
        runBlocking { process.triggers.applyPlan() }
        val newRegistration = process.triggers.plan.registrations.single()
        val accepted = (1..4).map { process.triggers.fire(newRegistration, TriggerEvent("intent.received", mapOf("n" to "new-$it"))) }
        assertEquals(listOf(true, true, true, true), accepted)
        gate.complete(Unit)
        process.idle()
        assertEquals(0, overlapped.get())
        // The new queue held three and dropped the fourth; the old runs left no trace in its count.
        assertEquals(1, process.records("pc").count { it.kind == RunKind.DROPPED })
        assertEquals(3, process.records("pc").count { it.kind == RunKind.NORMAL })
        assertEquals(process.wake.acquired.get(), process.wake.released.get())
    }

    // ---- widget and tile presses ----

    private fun tapperOf(process: Process, runs: app.dalkak.launchers.LauncherRuns = app.dalkak.launchers.LauncherRuns()) = object {
        // Only the chosen macro's file is read, as in the app: no list of macros, no run history.
        private val real = app.dalkak.launchers.LauncherTapper(
            load = process.macros::load, deleting = process.triggers::deletionPending, runs = runs,
            submit = { macro, event, runId -> process.triggers.submitManual(macro, false, event, runId) { true } },
        )

        fun tap(macroId: String, source: app.dalkak.launchers.LauncherSource) = runBlocking { real.tap(macroId, source) }
    }

    @Test
    fun aWidgetPressIsAcceptedInTheLedgerAndTheRunSeesTheSourceInItsTriggerValues() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val process = Device().process(handler = ActionHandler { _, params -> seen += params.getValue("title") as String; emptyMap() })
        process.macros.save(yaml("hello", "[{ manual: { source: widget } }]", title = "{{trigger.source}}"))
        process.start()
        val runs = app.dalkak.launchers.LauncherRuns()
        assertEquals(app.dalkak.launchers.TapResult.STARTED, tapperOf(process, runs).tap("hello", app.dalkak.launchers.LauncherSource.WIDGET))
        process.idle()
        assertEquals(listOf("widget"), seen.toList())
        val record = process.records("hello").single()
        assertEquals("manual", record.triggerType)
        assertEquals(RunKind.NORMAL, record.kind)
        // The id the press chose is the id of the record: the widget and the alert follow the run by it.
        assertTrue(runs.isLauncherRun(record.id))
        assertTrue(process.firings().isEmpty())
    }

    @Test
    fun aPressWhileTheStartIsNotFinishedIsAcceptedAndRunsOnceTheStartIsDone() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val process = Device().process(handler = ActionHandler { _, params -> seen += params.getValue("title") as String; emptyMap() })
        process.macros.save(yaml("hello", "[{ manual: { source: tile } }]", title = "{{trigger.source}}"))
        // No start yet: the firing is accepted (ARRIVED) and waits.
        assertEquals(app.dalkak.launchers.TapResult.STARTED, tapperOf(process).tap("hello", app.dalkak.launchers.LauncherSource.TILE))
        assertEquals(Stage.ARRIVED, process.firings().values.single().stage)
        assertTrue(seen.isEmpty())
        process.start()
        process.idle()
        assertEquals(listOf("tile"), seen.toList())
    }

    @Test
    fun aWidgetRunRecoveredAfterARestartStillNotifiesWhenItFailedToStartBecauseTheLedgerKeptWhereItCameFrom() {
        val device = Device()
        val first = device.process()
        first.macros.save(yaml("hello", "[{ manual: { source: widget } }]"))
        // Accepted in the ledger (ARRIVED), then the process dies before the run: nothing about it is left in memory.
        assertEquals(app.dalkak.launchers.TapResult.STARTED, tapperOf(first).tap("hello", app.dalkak.launchers.LauncherSource.WIDGET))
        assertEquals("widget", first.firings().values.single().source)
        device.leave(first.state())
        val second = device.process()
        second.start()
        second.waitUntil("the recovered record") { second.savedWithSource.isNotEmpty() }
        val (record, kind, source) = second.savedWithSource.single()
        assertEquals(RunStatus.FAILED, record.status)
        assertEquals("manual", record.triggerType)
        assertTrue(kind != RunKind.NORMAL)
        assertEquals("widget", source)
        // The failure alert decides from that value.
        val posted = mutableListOf<String>()
        val alerts = app.dalkak.outbox.FailureAlerts(
            enabled = { true },
            poster = object : app.dalkak.outbox.AlertPoster {
                override fun post(tag: String, title: String, text: String, macroId: String, runId: String) { posted += tag }
            },
            text = object : app.dalkak.outbox.AlertText {
                override fun runFailed(macroName: String, consecutive: Int) = macroName
                override fun runFailedBody(reason: String?) = reason.orEmpty()
                override fun dropped(macroName: String) = macroName
                override fun droppedBody() = ""
                override fun deliveryFailed(macroName: String) = macroName
                override fun deliveryFailedBody(method: String, host: String, reason: app.dalkak.outbox.FailReason?) = ""
            },
            nameOf = { it },
            dailyAllowed = { true },
        )
        alerts.runRecorded(record, kind, startedAway = app.dalkak.launchers.isLauncherSource(source))
        assertEquals(listOf("run:hello"), posted)
    }

    @Test
    fun aRunFromTheScreenCarriesNoSourceAndItsRecoveredFailureStaysQuiet() {
        val device = Device()
        val first = device.process()
        first.macros.save(yaml("hello", "[{ manual: {} }]"))
        val stored = checkNotNull(first.macros.load("hello"))
        assertEquals(TriggerRuntime.Manual.REQUESTED, first.triggers.submitManual(stored, false, TriggerEvent("manual")) { true })
        assertNull(first.firings().values.single().source)
        device.leave(first.state())
        val second = device.process()
        second.start()
        second.waitUntil("the recovered record") { second.savedWithSource.isNotEmpty() }
        assertNull(second.savedWithSource.single().third)
    }

    @Test
    fun pressingTenTimesFastQueuesTenAndTheRestAreDropped() {
        val gate = CompletableDeferred<Unit>()
        val process = Device().process(handler = ActionHandler { _, _ -> gate.await(); emptyMap() })
        process.macros.save(yaml("hello", "[{ manual: {} }]"))
        process.start()
        val tapper = tapperOf(process)
        val results = (1..12).map { tapper.tap("hello", app.dalkak.launchers.LauncherSource.WIDGET) }
        assertEquals(10, results.count { it == app.dalkak.launchers.TapResult.STARTED })
        assertEquals(2, results.count { it == app.dalkak.launchers.TapResult.QUEUE_FULL })
        gate.complete(Unit)
        process.idle()
        assertEquals(2, process.records("hello").count { it.kind == RunKind.DROPPED })
        assertEquals(10, process.records("hello").count { it.kind == RunKind.NORMAL })
    }

    // ---- service and wake lock ----

    @Test
    fun aRunKeepsTheServiceUpEvenForAMacroThatWaitsForNothing() {
        val gate = CompletableDeferred<Unit>()
        val process = Device().process(handler = ActionHandler { _, _ -> gate.await(); emptyMap() })
        process.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        process.start()
        assertEquals(0, process.service.starts.get())
        val stopsBefore = process.service.stops.get()
        process.triggers.submitManual(process.macros.load("pc")!!, false, TriggerEvent("manual")) { true }
        process.waitUntil("service asked for") { process.service.starts.get() >= 1 }
        assertEquals(1, process.pipeline.activeRuns())
        gate.complete(Unit)
        process.idle()
        process.waitUntil("service let go") { process.service.stops.get() > stopsBefore }
    }

    @Test
    fun aServiceStartThatAndroidRefusesIsReportedOnceAndTheStateStaysStopped() {
        val process = Device().process()
        process.service.refuse = true
        process.macros.save(yaml("pc", "[{ power.connected: {} }]"))
        process.start()
        runBlocking { process.triggers.applyPlan() }
        assertTrue(process.service.starts.get() >= 2)
        assertFalse(process.serviceRunning.value)
        assertEquals(1, process.notices.serviceFailed.get())
    }

    @Test
    fun theWakeLockIsHeldPerRunAndAlwaysLetGo() {
        val process = Device().process(maxPending = 2, handler = ActionHandler { _, _ -> throw IllegalStateException("x") })
        process.macros.save(intentYaml)
        process.start()
        (1..4).forEach { triggerRun(process, n = it) }
        process.idle()
        assertEquals(2, process.wake.acquired.get())
        assertEquals(2, process.wake.released.get())
    }

    @Test
    fun countedWakeHoldsUntilTheLastHolderLetsGo() {
        val locks = mutableListOf<String>()
        val wake = CountedWake(object : RawWakeLock {
            override fun acquire(timeoutMillis: Long) { locks += "acquire $timeoutMillis" }
            override fun release() { locks += "release" }
        }, 1000)
        wake.acquire(); wake.acquire(); wake.release()
        assertFalse("release" in locks)
        wake.release(); wake.release()
        assertEquals(listOf("acquire 1000", "acquire 1000", "release"), locks)
    }

    @Test
    fun countedWakeRenewsWhileHeldAndStopsRenewingAfterTheCeiling() {
        val locks = mutableListOf<String>()
        var renewTask: Runnable? = null
        var closed = false
        var now = 0L
        val wake = CountedWake(
            object : RawWakeLock {
                override fun acquire(timeoutMillis: Long) { locks += "acquire" }
                override fun release() { locks += "release" }
            },
            timeoutMillis = 1_000, ceilingMillis = 5_000,
            renewer = Renewer { period, task -> assertEquals(500L, period); renewTask = task; AutoCloseable { closed = true } },
            elapsedMillis = { now },
        )
        wake.acquire()
        now = 2_000; renewTask!!.run(); now = 4_000; renewTask!!.run()
        assertEquals(3, locks.count { it == "acquire" })
        now = 6_000; renewTask!!.run()
        assertEquals(3, locks.count { it == "acquire" })
        assertTrue(closed)
        wake.release()
        assertEquals("release", locks.last())
    }

    @Test
    fun countedWakeDoesNotRenewAfterTheLastHolderLetGo() {
        val locks = mutableListOf<String>()
        var renewTask: Runnable? = null
        val wake = CountedWake(
            object : RawWakeLock {
                override fun acquire(timeoutMillis: Long) { locks += "acquire" }
                override fun release() { locks += "release" }
            },
            1_000, renewer = Renewer { _, task -> renewTask = task; AutoCloseable { } },
        )
        wake.acquire(); wake.release()
        renewTask!!.run()
        assertEquals(listOf("acquire", "release"), locks)
    }

    @Test
    fun aRenewalThatCannotBeSetOrFailsDoesNotBreakTheRunThatAsksForTheLock() {
        val locks = mutableListOf<String>()
        val wake = CountedWake(
            object : RawWakeLock {
                override fun acquire(timeoutMillis: Long) { locks += "acquire" }
                override fun release() { locks += "release" }
            },
            1_000, renewer = Renewer { _, _ -> throw IllegalStateException("Timer already cancelled.") },
        )
        wake.acquire()
        wake.release()
        assertEquals(listOf("acquire", "release"), locks)
        var renewTask: Runnable? = null
        var calls = 0
        val failing = CountedWake(
            object : RawWakeLock {
                override fun acquire(timeoutMillis: Long) { if (++calls > 1) throw SecurityException("no") }
                override fun release() = Unit
            },
            1_000, renewer = Renewer { _, task -> renewTask = task; AutoCloseable { } },
        )
        failing.acquire()
        renewTask!!.run()
        failing.release()
    }

    @Test
    fun theTimerRenewerKeepsWorkingAfterATaskThrew() {
        val ran = java.util.concurrent.CountDownLatch(1)
        val first = Renewer.Timer.every(10) { throw IllegalStateException("task failed") }
        val second = Renewer.Timer.every(10) { ran.countDown() }
        assertTrue(ran.await(3, java.util.concurrent.TimeUnit.SECONDS))
        first.close()
        second.close()
    }

    @Test
    fun aServiceThatSeesNoNeedTurnsItsStatusOffThenLooksAgainAndStaysWhenARunCameIn() {
        val statuses = mutableListOf<Boolean>()
        var active = false
        val stop = app.dalkak.service.ServiceStopGate.shouldStop({ active }) { running ->
            statuses += running
            if (!running) active = true
        }
        assertFalse(stop)
        assertEquals(listOf(false, true), statuses)
        statuses.clear()
        assertTrue(app.dalkak.service.ServiceStopGate.shouldStop({ false }) { statuses += it })
        assertEquals(listOf(false), statuses)
        val fake = FakeService()
        ServiceSupervisor(fake, FakeNotices(), MutableStateFlow(false)).update(true)
        assertEquals(1, fake.starts.get())
    }

    @Test
    fun aStaleZeroFromAFinishedRunCannotTakeTheServiceDownUnderANewRun() {
        val gate = CompletableDeferred<Unit>()
        val process = Device().process(handler = ActionHandler { _, _ -> gate.await(); emptyMap() })
        process.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        process.start()
        process.triggers.submitManual(process.macros.load("pc")!!, false, TriggerEvent("manual")) { true }
        process.waitUntil("service asked for") { process.service.starts.get() >= 1 }
        val stops = process.service.stops.get()
        // The notice of an earlier run's end arrives late: the count is read again, not taken from it.
        process.pipeline.onActivity()
        assertEquals(stops, process.service.stops.get())
        gate.complete(Unit)
        process.idle()
        process.waitUntil("service let go") { process.service.stops.get() > stops }
    }

    // ---- intent.received ----

    @Test
    fun anIntentDoesNothingWhenTheSwitchIsOffOrTheSenderIsNotTheShell() {
        var enabled = true
        val process = Device().process(intentEnabled = { enabled })
        process.macros.save(intentYaml)
        process.start()
        assertEquals(0, runBlocking { process.triggers.onIntent("app.test.GO", emptyMap(), senderTrusted = false) })
        enabled = false
        assertEquals(0, runBlocking { process.triggers.onIntent("app.test.GO", emptyMap(), senderTrusted = true) })
        process.idle()
        assertTrue(process.records("pc").isEmpty())
        enabled = true
        assertEquals(1, runBlocking { process.triggers.onIntent("app.test.GO", emptyMap(), senderTrusted = true) })
    }

    @Test
    fun aMacroWithThreeTriggersIsStartedOncePerBroadcastAndSixTimesPerMinute() {
        val clock = FakeClock(morning)
        val ran = AtomicInteger()
        val process = Device(clock).process(maxPending = 50, handler = countingHandler(ran))
        val trigger = "{ intent.received: { action: app.test.GO } }"
        process.macros.save(yaml("pc", "[$trigger, $trigger, $trigger]"))
        process.start()
        assertEquals(3, process.triggers.plan.registrations.size)
        assertEquals(1, runBlocking { process.triggers.onIntent("app.test.GO", emptyMap(), true) })
        repeat(9) { runBlocking { process.triggers.onIntent("app.test.GO", emptyMap(), true) } }
        process.idle()
        assertEquals(6, ran.get())
        // One "dropped" record for the window, not one per refused broadcast.
        assertEquals(1, process.records("pc").count { it.kind == RunKind.DROPPED })
        clock.wallMillis -= 3_600_000L
        clock.elapsed += 30_000L
        assertEquals(0, runBlocking { process.triggers.onIntent("app.test.GO", emptyMap(), true) })
        clock.elapsed += 31_000L
        assertEquals(1, runBlocking { process.triggers.onIntent("app.test.GO", emptyMap(), true) })
    }

    // ---- wifi.connected / wifi.disconnected ----

    @Test
    fun aWifiChangeStartsOnlyTheMacrosOfThatKindWithTheDocumentedValues() {
        val seen = Collections.synchronizedList(mutableListOf<TriggerEvent>())
        val process = Device().process(handler = ActionHandler { _, parameters -> seen += TriggerEvent("x", parameters); emptyMap() })
        process.macros.save(yaml("up", "[{ wifi.connected: {} }]", title = "{{trigger.fired_at}}"))
        process.macros.save(yaml("down", "[{ wifi.disconnected: {} }]"))
        process.start()
        assertEquals(2, process.triggers.plan.registrations.size)
        val now = Instant.parse("2026-11-28T01:00:00Z")
        process.triggers.fireAll({ it == TriggerSpec.WifiConnected }) { TriggerEvents.wifi(TriggerSpec.WifiConnected, now) }
        process.idle()
        assertEquals("wifi.connected", process.records("up").single().triggerType)
        assertEquals(RunStatus.SUCCESS, process.records("up").single().status)
        assertTrue(process.records("down").isEmpty())
        assertEquals(now.toString(), seen.single().values["title"])
    }

    @Test
    fun aWifiMacroWithANameIsNotInThePlanAndSoNeverRuns() {
        val process = Device().process()
        process.macros.save(yaml("named", "[{ wifi.connected: { ssid: Home } }]"))
        process.start()
        assertTrue(process.triggers.plan.registrations.isEmpty())
        assertEquals(listOf(ProblemKind.SSID_NOT_SUPPORTED), process.triggers.plan.problems.map { it.kind })
        process.triggers.fireAll({ it == TriggerSpec.WifiConnected }) { TriggerEvents.wifi(TriggerSpec.WifiConnected, Instant.EPOCH) }
        process.idle()
        assertTrue(process.records("named").isEmpty())
    }

    // ---- notification.received ----

    private fun notification(
        key: String = "k1", app: String = "com.bank", title: String = "신한", text: String = "입금 10,000원",
        ongoing: Boolean = false, summary: Boolean = false,
    ) = NotificationInfo(key, app, title, text, morning, ongoing, summary)

    private val bankYaml = yaml(
        "bank", "[{ notification.received: { app: com.bank, text_contains: DEPOSIT } }]", title = "{{trigger.text}}|{{trigger.package}}|{{trigger.title}}",
    )

    /** The listener's call, and the wait for what it hands to the I/O thread. */
    private fun receive(process: Process, info: NotificationInfo) {
        runBlocking { process.triggers.receiveNotification(info)?.join() }
    }

    @Test
    fun aMatchingNotificationStartsTheMacroWithItsValuesAndOthersDoNot() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val process = Device().process(handler = ActionHandler { _, parameters -> seen += parameters.getValue("title") as String; emptyMap() })
        process.macros.save(bankYaml)
        process.start()
        runBlocking {
            assertEquals(1, process.triggers.onNotification(notification(text = "A deposit of 10,000")))
            // Another app, another text, and text only in another case: the app and the substring decide.
            assertEquals(0, process.triggers.onNotification(notification(app = "com.chat", text = "deposit")))
            assertEquals(0, process.triggers.onNotification(notification(text = "출금")))
            assertEquals(1, process.triggers.onNotification(notification(text = "deposit again", title = "T")))
        }
        process.idle()
        // The engine reads the values as written on the trigger.
        assertEquals(setOf("A deposit of 10,000|com.bank|신한", "deposit again|com.bank|T"), seen.toSet())
        assertEquals(2, process.records("bank").size)
        assertTrue(process.records("bank").all { it.triggerType == "notification.received" && it.status == RunStatus.SUCCESS })
    }

    @Test
    fun theAppsOwnOngoingAndSummaryNotificationsStartNothing() {
        val process = Device().process()
        process.macros.save(yaml("any", "[{ notification.received: {} }]"))
        process.start()
        receive(process, notification(app = OWN_PACKAGE))
        receive(process, notification(key = "o", ongoing = true))
        receive(process, notification(key = "s", summary = true))
        process.idle()
        assertTrue(process.records("any").isEmpty())
        receive(process, notification(key = "ok"))
        process.waitUntil("one run") { process.records("any").size == 1 }
    }

    @Test
    fun theSameNotificationAgainRunsOnceAndAChangeOrARemovalRunsAgain() {
        val ran = AtomicInteger()
        val process = Device().process(handler = countingHandler(ran))
        process.macros.save(yaml("any", "[{ notification.received: {} }]"))
        process.start()
        receive(process, notification(text = "one"))
        receive(process, notification(text = "one"))
        receive(process, notification(text = "one"))
        process.idle()
        assertEquals(1, ran.get())
        receive(process, notification(text = "two"))
        process.idle()
        assertEquals(2, ran.get())
        process.triggers.notificationRemoved("k1")
        receive(process, notification(text = "two"))
        process.idle()
        assertEquals(3, ran.get())
    }

    @Test
    fun aNotificationShowingWhenTheListenerBindsIsNotRunAgainWhenPostedAgainWithTheSameContent() {
        val device = Device()
        val first = device.process()
        first.macros.save(yaml("any", "[{ notification.received: {} }]"))
        first.start()
        // The process died; a new one is started by the listener binding and finds the notification still showing.
        val ran = AtomicInteger()
        val second = device.process(handler = countingHandler(ran))
        second.start()
        second.triggers.notificationsShowing(listOf(notification(text = "one")))
        receive(second, notification(text = "one"))
        second.idle()
        assertEquals(0, ran.get())
        receive(second, notification(text = "two"))
        second.waitUntil("the changed one ran") { ran.get() == 1 }
        second.idle()
    }

    @Test
    fun aMacroWithTheSameWifiTriggerTwiceRunsOncePerChange() {
        val ran = AtomicInteger()
        val process = Device().process(handler = countingHandler(ran))
        process.macros.save(yaml("twice", "[{ wifi.connected: {} }, { wifi.connected: {} }]"))
        process.start()
        assertEquals(2, process.triggers.plan.registrations.size)
        process.triggers.fireAll({ it == TriggerSpec.WifiConnected }) { TriggerEvents.wifi(TriggerSpec.WifiConnected, Instant.EPOCH) }
        process.idle()
        assertEquals(1, ran.get())
        assertEquals(1, process.records("twice").size)
    }

    @Test
    fun theNotificationQueueIsBoundedKeepsTheFirstAndRefusesTheRest() {
        val device = Device()
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val process = device.process(maxPending = 100, handler = ActionHandler { _, parameters -> seen += parameters.getValue("title") as String; emptyMap() })
        process.macros.save(yaml("any", "[{ notification.received: {} }]", title = "{{trigger.text}}"))
        // Not started: the notifications wait for the plan.
        val limit = TriggerRuntime.NOTIFICATION_QUEUE_LIMIT
        val jobs = (0 until limit + 10).map { n -> process.triggers.receiveNotification(notification(key = "k$n", text = "m$n")) }
        assertEquals(limit, jobs.count { it != null })
        assertTrue(jobs.take(limit).all { it != null } && jobs.drop(limit).all { it == null })
        process.start()
        runBlocking { withTimeout(10_000) { jobs.filterNotNull().forEach { it.join() } } }
        process.idle()
        // The macro's own limit lets the first twenty to come through (the queue hands them over in order; the runs
        // themselves may overlap, so only which ones ran is checked).
        assertEquals((0 until TriggerRuntime.NOTIFICATION_LIMIT).map { "m$it" }.toSet(), seen.toSet())
        // Room again once the queue has drained; a refused one was not counted as seen.
        assertNotNull(process.triggers.receiveNotification(notification(key = "k$limit", text = "m$limit")))
    }

    @Test
    fun oneNotificationStartsEveryMatchingMacroInOneLedgerWrite() {
        val device = Device()
        val process = device.process()
        listOf("a", "b", "c").forEach { process.macros.save(yaml(it, "[{ notification.received: {} }, { notification.received: { app: com.bank } }]")) }
        process.macros.save(yaml("other", "[{ notification.received: { app: com.chat } }]"))
        process.start()
        val written = Collections.synchronizedList(mutableListOf<String>())
        device.ledgerFile.afterWrite = { written += it }
        // Two triggers of one macro match: still one run each.
        assertEquals(3, runBlocking { process.triggers.onNotification(notification()) })
        assertEquals(3, LedgerJson.decode(written.first()).firings.values.count { it.typeId == "notification.received" })
        process.idle()
        assertEquals(1, process.records("a").size)
        assertTrue(process.records("other").isEmpty())
    }

    @Test
    fun aMacroRunsTwentyTimesAMinuteFromNotificationsWithOneNoteForTheRest() {
        val clock = FakeClock(morning)
        val ran = AtomicInteger()
        val process = Device(clock).process(maxPending = 100, handler = countingHandler(ran))
        process.macros.save(yaml("chat", "[{ notification.received: {} }]"))
        process.start()
        repeat(35) { n -> runBlocking { process.triggers.onNotification(notification(key = "k$n", text = "m$n")) } }
        process.idle()
        assertEquals(TriggerRuntime.NOTIFICATION_LIMIT, ran.get())
        val dropped = process.records("chat").filter { it.kind == RunKind.DROPPED }
        assertEquals(1, dropped.size)
        assertEquals("notification.received", dropped.single().triggerType)
        clock.elapsed += 61_000L
        assertEquals(1, runBlocking { process.triggers.onNotification(notification(key = "later", text = "later")) })
    }

    @Test
    fun aNotificationThatArrivesBeforeTheStartIsKeptAndRunsAfterIt() {
        val device = Device()
        val first = device.process()
        first.macros.save(yaml("any", "[{ notification.received: {} }]"))
        // A new process, woken by the listener binding: the notification comes before the plan exists.
        val second = device.process()
        val waiting = second.triggers.receiveNotification(notification(text = "early"))!!
        Thread.sleep(100)
        assertTrue(waiting.isActive)
        assertTrue(second.records("any").isEmpty())
        second.start()
        runBlocking { withTimeout(5_000) { waiting.join() } }
        second.waitUntil("the early notification ran") { second.records("any").size == 1 }
        second.idle()
        assertEquals(RunStatus.SUCCESS, second.records("any").single().status)
    }

    // ---- boot ----

    private fun afterBootBroadcast(process: Process) {
        val done = CompletableDeferred<Unit>()
        process.triggers.afterSystemStart(clockChanged = false) { done.complete(Unit) }
        runBlocking { withTimeout(5_000) { done.await() } }
    }

    @Test
    fun bootCompletedFiresOnlyForARealBootAndOncePerBoot() {
        val device = Device()
        device.bootCount = 7
        val first = device.process()
        first.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        first.macros.save(yaml("other", "[{ boot.completed: {} }]"))
        // The first start of the app only remembers the counter.
        first.start()
        assertEquals(7, first.state().bootCount)
        // Android 15 sends BOOT_COMPLETED again when a force-stopped app is opened: same counter.
        afterBootBroadcast(first)
        first.idle()
        assertTrue(first.records("pc").isEmpty())
        // A real boot: the counter is new. The process the boot started catches it at its start, before the broadcast.
        device.bootCount = 8
        val second = device.process()
        second.start()
        second.idle()
        afterBootBroadcast(second)
        second.idle()
        // One firing of the new boot, under an id made in the boot transaction (not from the counter: a counter can come back).
        assertEquals(1, second.records("pc").size)
        assertEquals(1, second.records("other").size)
        assertEquals("boot.completed", second.records("pc").single().triggerType)
        val third = device.process()
        third.start()
        afterBootBroadcast(third)
        third.idle()
        assertEquals(1, third.records("pc").size)
    }

    @Test
    fun aBootWhoseWriteFailedIsMadeAtTheNextChanceAndRunsOnce() {
        val ran = AtomicInteger()
        val device = Device()
        val process = device.process(handler = countingHandler(ran))
        process.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        process.start()
        device.bootCount = 2
        device.ledgerFile.failWrite = true
        val restarted = device.process(handler = countingHandler(ran))
        restarted.start()
        afterBootBroadcast(restarted)
        restarted.idle()
        assertEquals(0, ran.get())
        assertEquals(1, restarted.state().bootCount)
        // The disk works again: the next chance in this same process (a screen opening) makes the firing, once.
        device.ledgerFile.failWrite = false
        runBlocking { restarted.triggers.applyPlan() }
        restarted.idle()
        runBlocking { restarted.triggers.applyPlan() }
        afterBootBroadcast(restarted)
        restarted.idle()
        assertEquals(1, ran.get())
        assertEquals(listOf(RunKind.NORMAL), restarted.records("pc").map { it.kind })
        assertEquals(2, restarted.state().bootCount)
    }

    @Test
    fun aBootFiringKilledBeforeItRanIsNotStartedAndNotMadeAgain() {
        val ran = AtomicInteger()
        val device = Device()
        val first = device.process()
        first.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        first.start()
        device.bootCount = 2
        // The boot transition reached the disk, the process died before the run.
        val state = first.state()
        device.leave(state.copy(bootCount = 2, firings = mapOf("boot-2-pc-0" to Firing("boot-2-pc-0", "pc", 0, "1.0.0", "boot.completed", null, Stage.ARRIVED, morning, "dead"))))
        val second = device.process(handler = countingHandler(ran))
        second.start()
        afterBootBroadcast(second)
        second.idle()
        assertEquals(0, ran.get())
        assertEquals(listOf(RunKind.NOT_STARTED), second.records("pc").map { it.kind })
    }

    @Test
    fun anUnknownMacroInventoryTouchesNoSlotAndSettlesNoFiring() {
        val device = Device()
        val slot = diedAt(device, Stage.RUNNING)
        device.clock.wallMillis = Instant.parse("2026-11-27T20:00:00Z").toEpochMilli()
        val second = device.process(listingKnown = { false })
        runBlocking {
            second.triggers.recoverStale(null)
            second.triggers.releaseStart()
            second.triggers.applyPlan(rearm = true)
        }
        afterBootBroadcast(second)
        // Nothing is cancelled, moved or made new; the slot already on disk gets its alarm (same id, same time).
        assertTrue(second.alarms.cancels.isEmpty())
        assertEquals(listOf(second.state().slots.getValue("alarm#0")), second.alarms.sets.distinct())
        assertNotNull(second.state().slots["alarm#0"])
        assertEquals(Stage.RUNNING, second.firings().getValue(slot.firingId).stage)
        assertTrue(second.records("alarm").isEmpty())
    }

    // ---- one outcome per firing ----

    @Test
    fun anAlarmDeliveredAgainAfterItsFiringWasSettledIsIgnoredEvenOnceItsRecordWasPruned() {
        val device = Device()
        val ran = AtomicInteger()
        val process = device.process(handler = countingHandler(ran))
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.slot()
        device.clock.wallMillis = dueToday + 1_000
        deliver(process, slot)
        process.idle()
        assertEquals(1, ran.get())
        // 200 newer records push the firing's record out of the history.
        val base = Instant.parse("2026-11-28T00:00:00Z")
        (1..200).forEach { n ->
            process.runs.saveIfAbsent(RunRecord("later-$n", "alarm", "1.0.0", "manual", base.plusSeconds(n.toLong()), base.plusSeconds(n.toLong()), RunStatus.SUCCESS, emptyList(), false), null, RunKind.NORMAL)
        }
        assertFalse(process.runs.has("alarm", slot.firingId))
        // The old alarm comes again, in this process and in a new one: nothing knows it, so it is not run.
        assertNull(process.triggers.commitAlarm(firing(slot)))
        val restarted = device.process(handler = countingHandler(ran))
        restarted.start()
        assertNull(restarted.triggers.commitAlarm(firing(slot)))
        restarted.idle()
        assertEquals(1, ran.get())
        assertFalse(restarted.runs.has("alarm", slot.firingId))
    }

    @Test
    fun aRepeatedDeliveryWhileTheFiringRunsIsIgnored() {
        val gate = CompletableDeferred<Unit>()
        val ran = AtomicInteger()
        val process = Device().process(handler = ActionHandler { _, _ -> ran.incrementAndGet(); gate.await(); emptyMap() })
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.slot()
        process.clock.wallMillis = dueToday
        process.triggers.dispatchAlarm(process.triggers.commitAlarm(firing(slot))!!) {}
        process.waitUntil("running") { process.firings()[slot.firingId]?.stage == Stage.RUNNING }
        assertNull(process.triggers.commitAlarm(firing(slot)))
        gate.complete(Unit)
        process.idle()
        assertEquals(1, ran.get())
        assertEquals(1, process.records("alarm").size)
    }

    @Test
    fun aRecordOfAFiringStillInTheLedgerIsNotPruned() {
        val device = Device()
        val slot = diedAt(device, Stage.DONE, Outcome(RunKind.NORMAL, RunStatus.SUCCESS, dueToday, dueToday, null))
        val process = device.process()
        // Not started: only the store, with the ledger known.
        process.ledger.load()
        process.runs.saveIfAbsent(RunRecord(slot.firingId, "alarm", "1.0.0", "time.at", Instant.ofEpochMilli(dueToday), Instant.ofEpochMilli(dueToday), RunStatus.SUCCESS, emptyList(), false), null, RunKind.NORMAL)
        val base = Instant.parse("2026-11-28T00:00:00Z")
        (1..200).forEach { n ->
            process.runs.saveIfAbsent(RunRecord("later-$n", "alarm", "1.0.0", "manual", base.plusSeconds(n.toLong()), base.plusSeconds(n.toLong()), RunStatus.SUCCESS, emptyList(), false), null, RunKind.NORMAL)
        }
        assertTrue(process.runs.has("alarm", slot.firingId))
    }

    @Test
    fun aMacroTurnedOffBeforeItsAlarmWasOverdueLeavesNoMissedRecord() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        first.macros.save(alarmYaml().replace("name: alarm", "name: alarm\nenabled: false"), "alarm")
        device.clock.wallMillis = Instant.parse("2026-11-27T10:00:00Z").toEpochMilli()
        val second = device.process()
        second.start()
        assertTrue(second.records("alarm").isEmpty())
        assertTrue(second.state().slots.isEmpty())
        assertTrue(second.firings().isEmpty())
        assertTrue("alarm#0" in second.alarms.cancels)
    }

    @Test
    fun aDeletedMacroTakesItsSlotsAndTheirAlarmsWithIt() {
        val process = Device().process()
        process.macros.save(alarmYaml())
        process.start()
        runBlocking { process.triggers.deleteMacro("alarm") }
        assertTrue(process.state().slots.isEmpty())
        assertTrue("alarm#0" in process.alarms.cancels)
        assertEquals(1L, process.state().generation("alarm"))
        assertFalse(File(process.device.dir, "runs/alarm").exists())
    }

    // ---- storage ----

    @Test
    fun aFullDiskDuringThePlanDoesNotStopTheRestOfTheStartAndIsToldOnce() {
        val device = Device()
        val process = device.process()
        process.macros.save(alarmYaml())
        process.macros.save(yaml("pc", "[{ power.connected: {} }]"))
        device.ledgerFile.failWrite = true
        process.start()
        process.idle()
        assertTrue(process.service.starts.get() >= 1)
        assertTrue(process.triggers.scheduleSaveFailed)
        assertEquals(1, process.notices.scheduleFailed.get())
        runBlocking { process.triggers.applyPlan() }
        assertEquals(1, process.notices.scheduleFailed.get())
        device.ledgerFile.failWrite = false
        runBlocking { process.triggers.applyPlan() }
        assertFalse(process.triggers.scheduleSaveFailed)
        assertNotNull(process.state().slots["alarm#0"])
    }

    @Test
    fun aDamagedLedgerIsPutAsideCountedToldOnceAndTheSlotsAreMadeAgain() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        device.ledgerFile.text = "{ nope"
        val second = device.process()
        second.start()
        assertEquals("{ nope", device.ledgerFile.aside)
        assertEquals(1, second.triggers.ledgerDamageLast24h())
        assertEquals(1, second.notices.ledgerDamaged.get())
        assertEquals(dueToday, second.slot().dueMillis)
        val third = device.process()
        third.start()
        assertEquals(0, third.notices.ledgerDamaged.get())
        assertEquals(1, third.triggers.ledgerDamageLast24h())
    }

    @Test
    fun aDamagedLedgerThatCannotBePutAsideIsHeldNotOverwritten() {
        val device = Device()
        val process = device.process()
        process.macros.save(alarmYaml())
        device.ledgerFile.text = "{ nope"
        device.ledgerFile.failPutAside = true
        process.start()
        assertTrue(process.triggers.ledgerUnreadable)
        assertEquals("{ nope", device.ledgerFile.text)
        assertTrue(process.alarms.sets.isEmpty())
    }

    @Test
    fun anArrivalThatCannotBeWrittenKeepsTheSlotRunsNothingAndSetsARetryOfItsOwn() {
        val device = Device()
        val ran = AtomicInteger()
        val process = device.process(handler = countingHandler(ran))
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.slot()
        val setsBefore = process.alarms.sets.size
        device.clock.wallMillis = dueToday + 1_000
        device.ledgerFile.failWrite = true
        assertNull(process.triggers.commitAlarm(firing(slot)))
        // Nothing moved: the slot still waits for this firing, and the same firing is tried again by a retry alarm
        // that does not replace the slot's own alarm.
        assertEquals(slot, process.slot())
        assertEquals(setsBefore, process.alarms.sets.size)
        assertEquals(slot.firingId, process.alarms.retries.single().firingId)
        assertEquals(device.clock.wallMillis + 60_000L, process.alarms.retries.single().dueMillis)
        assertTrue(process.records("alarm").isEmpty())
        assertEquals(0, ran.get())
        device.ledgerFile.failWrite = false
        device.clock.wallMillis += 60_000L
        deliver(process, process.alarms.retries.single())
        process.idle()
        assertEquals(listOf(RunKind.NORMAL), process.records("alarm").map { it.kind })
        assertEquals(1, ran.get())
        assertEquals(dueTomorrow, process.slot().dueMillis)
    }

    @Test
    fun anAlarmIsSetOnlyAfterItsSlotIsOnDisk() {
        val device = Device()
        val process = device.process()
        process.macros.save(alarmYaml("08:30"))
        process.start()
        val setsBefore = process.alarms.sets.size
        process.macros.save(alarmYaml("09:00"), "alarm")
        device.ledgerFile.failWrite = true
        runBlocking { process.triggers.applyPlan() }
        assertEquals(setsBefore, process.alarms.sets.size)
        assertTrue(process.alarms.cancels.isEmpty())
        device.ledgerFile.failWrite = false
        runBlocking { process.triggers.applyPlan() }
        assertEquals(process.slot(), process.alarms.sets.last())
    }

    @Test
    fun aMacroFileThatCannotBeReadKeepsItsAlarmAndItsOverdueFiringIsMissedNotDropped() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        File(device.dir, "macros/alarm.yaml").writeText("{ not a macro")
        device.clock.wallMillis = Instant.parse("2026-11-27T10:00:00Z").toEpochMilli()
        val second = device.process()
        second.start()
        assertTrue("alarm#0" !in second.alarms.cancels)
        assertEquals(listOf(RunKind.MISSED), second.records("alarm").map { it.kind })
        assertEquals(dueTomorrow, second.slot().dueMillis)
        assertEquals(slot.key, second.slot().key)
    }

    @Test
    fun anUnreadableLedgerHoldsEverythingUntilItCanBeRead() {
        val device = Device()
        val slot = diedAt(device, Stage.RUNNING)
        val before = device.ledgerFile.text
        device.ledgerFile.failRead = true
        val ran = AtomicInteger()
        val second = device.process(handler = countingHandler(ran))
        second.macros.save(intentYaml)
        second.start()
        // Nothing ran, was written, set, cancelled or erased, and the user was told once.
        assertTrue(second.triggers.ledgerUnreadable)
        assertEquals(1, second.notices.ledgerUnreadable.get())
        assertNull(second.triggers.commitAlarm(firing(slot)))
        assertNull(second.triggers.commitAlarm(firing(slot.after(slot.dueMillis + 1, utc))))
        assertFalse(triggerRun(second))
        runBlocking { second.triggers.applyPlan(rearm = true) }
        assertTrue(second.alarms.sets.isEmpty() && second.alarms.cancels.isEmpty() && second.alarms.retries.isEmpty())
        assertEquals(before, device.ledgerFile.text)
        assertEquals(1, second.notices.ledgerUnreadable.get())
        assertEquals(0, ran.get())
        // It can be read again: the next chance (here a screen opening) finishes the start.
        device.ledgerFile.failRead = false
        runBlocking { second.triggers.applyPlan() }
        second.idle()
        assertFalse(second.triggers.ledgerUnreadable)
        assertEquals(listOf(RunKind.INTERRUPTED), second.records("alarm").map { it.kind })
        assertEquals(0, ran.get())
        assertTrue(second.firings().isEmpty())
    }

    // ---- M3a sixth review ----

    @Test
    fun aDeletionWhoseFileCannotGoStaysDeletedAnOutcomeThatEndsMeanwhileLeavesNoRecordAndTheDeletionEnds() {
        val device = Device()
        val ran = AtomicInteger()
        val process = device.process(handler = countingHandler(ran))
        process.macros.save(intentYaml)
        process.start()
        // A run ended and its record cannot be written yet: its outcome waits in the ledger.
        process.runs.failNextSaves.set(Int.MAX_VALUE)
        assertTrue(triggerRun(process))
        process.waitUntil("outcome") { process.firings().values.singleOrNull()?.stage == Stage.DONE }
        process.source.failDelete = true
        assertTrue(runCatching { runBlocking { process.triggers.deleteMacro("pc") } }.exceptionOrNull() is RunPipeline.DeletionPending)
        // Deleted for good although its file is still there: not in the plan, nothing of it is accepted, the status check says so.
        assertTrue(File(device.dir, "macros/pc.yaml").exists())
        assertTrue(process.triggers.deletionPending("pc"))
        assertEquals(1, process.triggers.pendingDeletions())
        assertTrue(process.triggers.plan.registrations.isEmpty())
        assertFalse(triggerRun(process))
        // Storage works for the record again: the outcome of the deleted macro leaves without one.
        process.runs.failNextSaves.set(0)
        process.waitUntil("outcome gone") { process.firings().isEmpty() }
        assertTrue(process.records("pc").isEmpty())
        assertTrue(process.triggers.deletionPending("pc"))
        // The file can go: the deletion ends by itself, the mark last.
        process.source.failDelete = false
        process.waitUntil("deletion ended") { !process.triggers.deletionPending("pc") }
        assertFalse(File(device.dir, "macros/pc.yaml").exists())
        assertFalse(File(device.dir, "runs/pc").exists())
        assertEquals(1L, process.state().generation("pc"))
        assertEquals(0, process.triggers.pendingDeletions())
        assertEquals(1, ran.get())
    }

    @Test
    fun aSecondDeletionSaveOrCopyWhileOneGoesOnIsRefusedAndTheMacroMadeAgainInheritsNoRecords() {
        val device = Device()
        val process = device.process()
        process.macros.save(intentYaml)
        process.start()
        assertTrue(triggerRun(process))
        process.idle()
        val old = process.records("pc").single()
        process.source.failDelete = true
        assertTrue(runCatching { runBlocking { process.triggers.deleteMacro("pc") } }.exceptionOrNull() is RunPipeline.DeletionPending)
        // A second deletion does nothing; the id is not free for a save or a copy (MacroRuntime asks idsFree under its write lock).
        runBlocking { process.triggers.deleteMacro("pc") }
        assertFalse(process.triggers.idsFree(listOf("pc")))
        assertFalse(process.triggers.idsFree(listOf("other", "pc")))
        assertTrue(process.triggers.idsFree(listOf("other")))
        // The file goes while the records cannot: the id is still not free (the earlier attempt must not clear the mark).
        process.runs.failDelete = true
        process.source.failDelete = false
        process.waitUntil("file gone") { !File(device.dir, "macros/pc.yaml").exists() }
        assertFalse(process.triggers.idsFree(listOf("pc")))
        assertTrue(File(device.dir, "runs/pc").exists())
        runBlocking { process.triggers.deleteMacro("pc") }
        assertFalse(process.triggers.idsFree(listOf("pc")))
        process.runs.failDelete = false
        process.waitUntil("deletion ended") { process.triggers.idsFree(listOf("pc")) }
        // Made again under the same id: none of the old records, and its own run is recorded.
        process.macros.save(intentYaml)
        runBlocking { process.triggers.applyPlan() }
        assertTrue(process.records("pc").isEmpty())
        assertTrue(process.triggers.fire(process.triggers.plan.registrations.single(), TriggerEvent("intent.received", mapOf("n" to "run-1"))))
        process.idle()
        val now = process.records("pc").single()
        assertTrue(now.id != old.id)
        assertEquals(RunKind.NORMAL, now.kind)
    }

    @Test
    fun aDeletionWhoseMarkCannotBeWrittenNeverBeginsAndTheMacroKeepsItsPlanAndItsRuns() {
        val device = Device()
        val ran = AtomicInteger()
        val process = device.process(handler = countingHandler(ran))
        process.macros.save(intentYaml)
        process.start()
        device.ledgerFile.failWriteWhen = { "\"deleting\":{\"pc\"" in it }
        val failure = runCatching { runBlocking { process.triggers.deleteMacro("pc") } }.exceptionOrNull()
        assertTrue(failure is IOException && failure !is RunPipeline.DeletionPending)
        assertTrue(File(device.dir, "macros/pc.yaml").exists())
        assertFalse(process.triggers.deletionPending("pc"))
        assertTrue(process.triggers.idsFree(listOf("pc")))
        assertEquals(1, process.triggers.plan.registrations.size)
        assertTrue(triggerRun(process))
        process.idle()
        assertEquals(listOf(RunKind.NORMAL), process.records("pc").map { it.kind })
        assertEquals(1, ran.get())
    }

    /** A process that died with a deletion begun and one run still in the ledger; [point]: 0 right after the mark, 1 after the file went, 2 after the records went. */
    private fun deletionKilledAt(point: Int): Device {
        val device = Device()
        val first = device.process()
        first.macros.save(yaml("pc", "[{ time.at: { at: \"08:30\" } }, { intent.received: { action: app.test.GO } }]"))
        first.start()
        assertTrue(triggerRun(first))
        first.idle()
        assertEquals(1, first.records("pc").size)
        val slot = first.slot()
        val state = first.state()
        device.leave(state.beginDeletion("pc").copy(firings = state.firings + ("dead-run" to deadFiring(slot, Stage.RUNNING).copy(id = "dead-run"))))
        if (point >= 1) assertTrue(File(device.dir, "macros/pc.yaml").delete())
        if (point >= 2) assertTrue(File(device.dir, "runs/pc").deleteRecursively())
        return device
    }

    private fun assertDeletionEnded(device: Device, next: Process) {
        assertFalse(File(device.dir, "macros/pc.yaml").exists())
        assertFalse(File(device.dir, "runs/pc").exists())
        val state = next.state()
        assertTrue(state.deleting.isEmpty() && state.slots.isEmpty() && state.firings.isEmpty())
        assertTrue("pc#0" in next.alarms.cancels)
        assertTrue(next.triggers.plan.registrations.isEmpty())
        assertEquals(0, next.triggers.pendingDeletions())
        assertTrue(next.triggers.idsFree(listOf("pc")))
    }

    @Test
    fun aDeletionKilledRightAfterTheMarkIsFinishedAtTheNextStart() {
        val device = deletionKilledAt(0)
        val next = device.process()
        next.start()
        assertDeletionEnded(device, next)
    }

    @Test
    fun aDeletionKilledAfterTheFileWentIsFinishedAtTheNextStart() {
        val device = deletionKilledAt(1)
        val next = device.process()
        next.start()
        assertDeletionEnded(device, next)
    }

    @Test
    fun aDeletionKilledAfterTheRecordsWentIsFinishedAtTheNextStart() {
        val device = deletionKilledAt(2)
        val next = device.process()
        next.start()
        assertDeletionEnded(device, next)
    }

    @Test
    fun aDeletionThatStillCannotEndAtTheNextStartKeepsTheMacroDeletedAndLeavesNothingBehindWhenItEnds() {
        val device = deletionKilledAt(0)
        val next = device.process()
        next.source.failDelete = true
        next.start()
        // Not ended, not called off: the macro is not in the plan, the dead process's run waits for the end (it never gets a record).
        assertTrue(next.triggers.deletionPending("pc"))
        assertEquals(1, next.triggers.pendingDeletions())
        assertTrue(File(device.dir, "macros/pc.yaml").exists())
        assertTrue(next.triggers.plan.registrations.isEmpty())
        assertTrue("dead-run" in next.firings())
        next.source.failDelete = false
        next.waitUntil("deletion ended") { !next.triggers.deletionPending("pc") }
        // The run it skipped is not left until the process after: the end took it, with no record.
        assertTrue(next.firings().isEmpty())
        assertTrue(next.records("pc").isEmpty())
        assertDeletionEnded(device, next)
    }

    @Test
    fun aDeletionFoundWhileTheFolderWasUnknownAtStartIsFinishedBeforeThePlanIsMadeSoItsAlarmDoesNotComeBack() {
        val device = Device()
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        device.leave(first.state().beginDeletion("alarm"))
        // The screen's list still has the macro (its file is there); recovery runs inside the plan application.
        val next = device.process()
        runBlocking { next.triggers.releaseStart() }
        assertFalse(File(device.dir, "macros/alarm.yaml").exists())
        assertTrue(next.state().slots.isEmpty())
        assertFalse(next.alarms.pending.containsKey("alarm#0"))
        assertTrue(next.triggers.plan.registrations.isEmpty())
    }

    @Test
    fun aRetryAlarmIsSetUnderTheLedgerLockSoADeletionCannotLeaveOneBehind() {
        var known = true
        val device = Device()
        val process = device.process(listingKnown = { known })
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.slot()
        device.clock.wallMillis = dueToday
        known = false
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        process.alarms.beforeSet = { _, retry ->
            if (retry) {
                entered.countDown()
                release.await()
            }
        }
        val commit = Thread { process.triggers.commitAlarm(firing(slot)) }.also(Thread::start)
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // The slot was checked and its retry alarm is being set; the macro is deleted at the same moment.
        val deleting = Thread { runBlocking { process.triggers.deleteMacro("alarm") } }.also(Thread::start)
        Thread.sleep(200)
        release.countDown()
        commit.join()
        deleting.join()
        assertTrue(process.state().slots.isEmpty())
        assertTrue("a retry alarm of a deleted macro is left: ${process.alarms.pendingRetries}", process.alarms.pendingRetries.isEmpty())
        assertTrue(process.alarms.pending.isEmpty())
    }

    @Test
    fun aRegistrationOfThePlanBeforeADeletionCannotStartTheMacroMadeAgain() {
        val ran = AtomicInteger()
        val process = Device().process(handler = countingHandler(ran))
        process.macros.save(yaml("pc", "[{ power.connected: {} }]"))
        process.start()
        val old = process.triggers.plan.registrations.single()
        runBlocking { process.triggers.deleteMacro("pc") }
        process.macros.save(yaml("pc", "[{ power.connected: {} }]"))
        runBlocking { process.triggers.applyPlan() }
        // A receiver that still holds the old registration: its generation is the deleted one.
        assertFalse(process.triggers.fire(old, TriggerEvent("power.connected")))
        assertTrue(process.triggers.fire(process.triggers.plan.registrations.single(), TriggerEvent("power.connected")))
        process.idle()
        assertEquals(1, ran.get())
    }

    @Test
    fun anAlarmWhileTheMacroFolderIsUnknownIsNotAcceptedAndAskedForAgain() {
        var known = true
        val device = Device()
        val process = device.process(listingKnown = { known })
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.slot()
        device.clock.wallMillis = dueToday
        known = false
        assertNull(process.triggers.commitAlarm(firing(slot)))
        assertEquals(slot, process.slot())
        assertTrue(process.firings().isEmpty())
        assertEquals(slot.firingId, process.alarms.retries.single().firingId)
    }

    @Test
    fun aBootCounterThatGoesDownAndComesBackIsABootEachTimeAndEachRunsOnce() {
        val ran = AtomicInteger()
        val device = Device()
        device.bootCount = 1
        val first = device.process(handler = countingHandler(ran))
        first.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        first.start()
        listOf(2, 1, 2).forEach { count ->
            device.bootCount = count
            val process = device.process(handler = countingHandler(ran))
            process.start()
            afterBootBroadcast(process)
            process.idle()
        }
        assertEquals(3, ran.get())
        val records = device.process().records("pc")
        assertEquals(3, records.size)
        assertEquals(3, records.map { it.id }.toSet().size)
    }

    @Test
    fun aBootMacroThatCannotBeReadAtTheBootWaitsAndIsNotStartedOnceItCanBeRead() {
        val ran = AtomicInteger()
        val device = Device()
        val first = device.process()
        first.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        first.macros.save(yaml("other", "[{ power.connected: {} }]"))
        first.start()
        val good = File(device.dir, "macros/pc.yaml").readText()
        val otherText = File(device.dir, "macros/other.yaml").readText()
        File(device.dir, "macros/pc.yaml").writeText("{ not a macro")
        File(device.dir, "macros/other.yaml").writeText("{ not a macro")
        device.bootCount = 2
        val booted = device.process(handler = countingHandler(ran))
        booted.start()
        booted.waitUntil("no runs") { booted.pipeline.activeRuns() == 0 }
        // Neither can be read: each waits with a provisional firing; nothing ran, nothing was recorded.
        assertEquals(setOf("pc", "other"), booted.firings().values.filter { it.provisional }.map { it.macroId }.toSet())
        assertTrue(booted.records("pc").isEmpty())
        File(device.dir, "macros/pc.yaml").writeText(good)
        File(device.dir, "macros/other.yaml").writeText(otherText)
        runBlocking { booted.triggers.applyPlan() }
        booted.idle()
        // The boot macro: "not started" (its boot passed unread); the other was never a boot macro: no record.
        assertEquals(listOf("boot unreadable"), booted.records("pc").map { it.failureReason })
        assertTrue(booted.records("other").isEmpty())
        assertTrue(booted.firings().isEmpty())
        assertEquals(0, ran.get())
    }

    @Test
    fun anAlarmAndroidRefusesIsCountedAndSetAgainAtTheNextChance() {
        val device = Device()
        val process = device.process()
        process.macros.save(alarmYaml())
        process.alarms.refuseSet = true
        process.start()
        assertEquals(1, process.triggers.unarmedAlarms)
        process.alarms.refuseSet = false
        // A screen opening with nothing changed in the plan still sets the alarm that is missing.
        runBlocking { process.triggers.applyPlan() }
        assertEquals(0, process.triggers.unarmedAlarms)
        assertEquals(process.slot(), process.alarms.pending["alarm#0"])
        // The process also tries again by itself after a while.
        process.alarms.refuseSet = true
        device.clock.wallMillis = dueToday
        deliver(process, process.slot())
        process.idle()
        assertEquals(1, process.triggers.unarmedAlarms)
    }

    @Test
    fun aSlotThatGoesTakesItsRetryAlarmWithIt() {
        val device = Device()
        val process = device.process()
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.slot()
        device.clock.wallMillis = dueToday
        device.ledgerFile.failWrite = true
        assertNull(process.triggers.commitAlarm(firing(slot)))
        assertEquals(slot.firingId, process.alarms.pendingRetries["alarm#0"]?.firingId)
        device.ledgerFile.failWrite = false
        process.macros.save(alarmYaml().replace("name: alarm", "name: alarm\nenabled: false"), "alarm")
        runBlocking { process.triggers.applyPlan() }
        assertTrue(process.alarms.pendingRetries.isEmpty() && process.alarms.pending.isEmpty())
    }

    @Test
    fun oneBatteryReadingThatStartsThreeMacrosIsOneLedgerWrite() {
        val device = Device()
        val process = device.process()
        listOf("a", "b", "c").forEach { process.macros.save(yaml(it, "[{ battery.level: { percent: 20 } }]")) }
        process.start()
        val fired = process.triggers.plan.registrations.map { it to TriggerEvents.battery(it.spec as TriggerSpec.BatteryLevel, 20, Instant.now()) }
        val written = Collections.synchronizedList(mutableListOf<String>())
        device.ledgerFile.afterWrite = { written += it }
        assertEquals(3, process.triggers.fireMany(fired))
        // The first write after the reading already holds all three arrivals.
        assertEquals(3, LedgerJson.decode(written.first()).firings.values.count { it.typeId == "battery.level" })
        process.idle()
        assertEquals(3, listOf("a", "b", "c").sumOf { process.records(it).size })
    }

    @Test
    fun anAlarmBroadcastIsEndedByTheTimeSinceItWasReceived() {
        val clock = FakeClock(morning, elapsed = 10_000L)
        val device = Device(clock)
        val first = device.process()
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.slot()
        clock.wallMillis = dueToday
        // A new process whose start never comes: the broadcast was received 8.9 s ago with 9 s to live.
        val waiting = device.process(waitMillis = 9_000L)
        val done = CompletableDeferred<Unit>()
        waiting.triggers.receiveAlarm(firing(slot), receivedAtElapsed = clock.elapsed - 8_900L) { done.complete(Unit) }
        runBlocking { withTimeout(2_000) { done.await() } }
        assertEquals(Stage.ARRIVED, waiting.firings().getValue(slot.firingId).stage)
    }
}
