package app.dalkak.runtime

import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.service.ServiceSupervisor
import app.dalkak.store.BrokenReason
import app.dalkak.store.JsonRunStore
import app.dalkak.store.MacroStore
import app.dalkak.store.RunKind
import app.dalkak.store.RunStore
import app.dalkak.store.SaveResult
import app.dalkak.triggers.AlarmSlot
import app.dalkak.triggers.FiringLedger
import java.io.File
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The assembly of start, ledger, alarms, journal, queue and service, with the device replaced by fakes.
 * "A restart" is a new [Process] on the same directory: nothing in memory survives, the files do.
 */
class TriggerRuntimeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val utc = ZoneId.of("UTC")
    private val dirs = mutableListOf<File>()

    @After
    fun restoreWritable() {
        dirs.forEach { dir -> dir.walkTopDown().onEnter { it.setReadable(true); it.setExecutable(true); true }.forEach { it.setWritable(true); it.setReadable(true) } }
    }

    private val messages = object : RunMessages {
        override fun interrupted(wasRunning: Boolean) = if (wasRunning) "interrupted while running" else "interrupted before start"
        override fun notStarted(reason: BrokenReason?, detail: String?) = "not started: $reason"
        override fun queueFull(limit: Int) = "queue full at $limit"
        override fun tooOften() = "too often"
        override fun missedWhileOff() = "missed"
        override fun notStartedJournal() = "no journal"
        override fun notStartedTriggerChanged() = "trigger changed"
        override fun notStartedArrived() = "arrived only"
        override fun unexpectedFailure() = "unexpected"
    }

    private class FakeClock(var wallMillis: Long, var elapsed: Long = 0L) : Clock {
        override fun now(): Instant = Instant.ofEpochMilli(wallMillis)
        override fun elapsedMillis(): Long = elapsed
    }

    private class FakeAlarms : AlarmPort {
        val sets = Collections.synchronizedList(mutableListOf<AlarmSlot>())
        val cancels = Collections.synchronizedList(mutableListOf<String>())
        var exact = true
        override fun set(slot: AlarmSlot) {
            sets += slot
        }

        override fun cancel(key: String) {
            cancels += key
        }

        override fun canScheduleExact() = exact
    }

    private class FakeService : ServicePort {
        val starts = AtomicInteger()
        val stops = AtomicInteger()
        var refuse = false
        override fun start() {
            starts.incrementAndGet()
            if (refuse) throw IllegalStateException("not allowed")
        }

        override fun stop() {
            stops.incrementAndGet()
        }

        override fun refresh() = Unit
    }

    private class FakeNotices : Notices {
        val lost = AtomicInteger()
        val serviceFailed = AtomicInteger()
        val scheduleFailed = AtomicInteger()
        val ledgerDamaged = AtomicInteger()
        val ledgerUnreadable = AtomicInteger()
        override fun runRecordLost() {
            lost.incrementAndGet()
        }

        override fun serviceStartFailed() {
            serviceFailed.incrementAndGet()
        }

        override fun scheduleSaveFailed() {
            scheduleFailed.incrementAndGet()
        }

        override fun ledgerUnreadable() {
            ledgerUnreadable.incrementAndGet()
        }

        override fun ledgerDamaged() {
            ledgerDamaged.incrementAndGet()
        }
    }

    private class FakeWake : WakePort {
        val acquired = AtomicInteger()
        val released = AtomicInteger()
        override fun acquire() {
            acquired.incrementAndGet()
        }

        override fun release() {
            released.incrementAndGet()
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

    private inner class Process(
        val dir: File,
        val clock: FakeClock,
        val handler: ActionHandler = ActionHandler { _, _ -> emptyMap() },
        maxPending: Int = 10,
        waitMillis: Long = 9_000L,
        intentEnabled: () -> Boolean = { true },
        runsWrap: (JsonRunStore) -> RunStore = { it },
        journalHook: (RunJournal.Entry) -> Unit = {},
    ) {
        val macros = MacroStore(File(dir, "macros"))
        val journal = RunJournal(File(dir, "journal"), journalHook)
        /** Runs right after an arrival mark is on disk, before the slot moves. */
        var markHook: () -> Unit = {}
        val ledger = FiringLedger(File(dir, "ledger")) { markHook() }
        val runs: RunStore = runsWrap(JsonRunStore(File(dir, "runs"), protect = RecoverySources(ledger, journal)::snapshot))
        val alarms = FakeAlarms()
        val service = FakeService()
        val notices = FakeNotices()
        val wake = FakeWake()
        val serviceRunning = MutableStateFlow(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        lateinit var triggers: TriggerRuntime
        val pipeline = RunPipeline(
            scope = scope, macros = macros, runs = runs, journal = journal,
            executorFor = { lookup -> Executor(handler, macroLookup = lookup) },
            messages = messages, hashOf = { "hash" }, clock = { clock.now() }, maxPending = maxPending,
            onUnrecordable = { notices.runRecordLost() }, onSettled = { triggers.settle(it) }, wake = wake,
        )

        init {
            dirs += dir
            triggers = TriggerRuntime(
                scope, macros, runs, pipeline, ledger, alarms, ServiceSupervisor(service, notices, serviceRunning), notices, messages, clock,
                docs = { macros.listAll().macros.map { it.document } },
                unreadableIds = { macros.listAll().broken.map { it.id }.toSet() }, intentEnabled = intentEnabled, zone = { utc }, waitMillis = waitMillis,
            )
        }

        /** The same steps as `MacroRuntime.start`. */
        fun start() = runBlocking {
            triggers.recoverStale(macros.idsOnDisk())
            triggers.releaseStart(touchAlarms = true)
        }

        fun records(id: String) = runs.history(id, 0, 100).records

        fun waitUntil(what: String, condition: () -> Boolean) = runBlocking {
            try {
                withTimeout(5_000) { while (!condition()) delay(10) }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("timed out waiting for $what")
            }
        }

        fun idle() = waitUntil("no runs in flight") { pipeline.activeRuns() == 0 }
    }

    private fun firing(slot: AlarmSlot) = AlarmFiring(slot.firingId, slot.macroId, slot.index, slot.revision, slot.typeId, slot.macroVersion)

    private val morning = Instant.parse("2026-11-27T07:00:00Z").toEpochMilli()
    private val dueToday = Instant.parse("2026-11-27T08:30:00Z").toEpochMilli()
    private val dueTomorrow = Instant.parse("2026-11-28T08:30:00Z").toEpochMilli()

    private fun newDir() = temporary.newFolder()

    private fun deliver(process: Process, slot: AlarmSlot) {
        val ticket = process.triggers.commitAlarm(firing(slot))!!
        val finished = CompletableDeferred<Unit>()
        process.triggers.dispatchAlarm(ticket) { finished.complete(Unit) }
        runBlocking { withTimeout(5_000) { finished.await() } }
    }

    // ---- start order ----

    @Test
    fun aFreshProcessWokenByTheAlarmRunsAfterThePlanExistsAndRecordsOnce() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        assertEquals(dueToday, slot.dueMillis)

        // The process dies. The alarm wakes a new one: the receiver commits before the plan exists.
        clock.wallMillis = dueToday + 2_000
        val second = Process(dir, clock)
        val ticket = second.triggers.commitAlarm(firing(slot))!!
        val finished = CompletableDeferred<Unit>()
        second.triggers.dispatchAlarm(ticket) { finished.complete(Unit) }
        // The broadcast waits for the plan; nothing ran yet and the arrival is on disk.
        assertTrue(second.ledger.hasMark(slot.firingId))
        assertTrue(second.records("alarm").isEmpty())
        // The next alarm was set from the slot on disk, without the plan.
        assertEquals(dueTomorrow, second.alarms.sets.last().dueMillis)

        second.start()
        runBlocking { withTimeout(5_000) { finished.await() } }
        second.idle()
        val only = second.records("alarm").single()
        assertEquals(slot.firingId, only.id)
        assertEquals(RunKind.NORMAL, only.kind)
        assertEquals(RunStatus.SUCCESS, only.status)
        assertEquals("time.at", only.triggerType)
        assertTrue(second.ledger.marks().isEmpty())
        assertTrue(second.journal.list().isEmpty())
    }

    @Test
    fun aPlanThatIsLateDoesNotLoseTheFiringEvenWhenTheBroadcastGivesUp() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        clock.wallMillis = dueToday

        // Process B: the broadcast ends after 50 ms because the plan never came; only "arrived" is left.
        val second = Process(dir, clock, waitMillis = 50)
        val finished = CompletableDeferred<Unit>()
        second.triggers.dispatchAlarm(second.triggers.commitAlarm(firing(slot))!!) { finished.complete(Unit) }
        runBlocking { withTimeout(5_000) { finished.await() } }
        assertTrue(second.ledger.hasMark(slot.firingId))
        assertTrue(second.records("alarm").isEmpty())

        // The process is killed. The next start settles it: one record, "not started".
        val third = Process(dir, clock)
        third.start()
        val record = third.records("alarm").single()
        assertEquals(slot.firingId, record.id)
        assertEquals(RunKind.NOT_STARTED, record.kind)
        assertEquals("arrived only", record.failureReason)
        assertTrue(third.ledger.marks().isEmpty())
    }

    @Test
    fun aPlanThatIsLateButComesRunsTheFiringAfterwards() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        clock.wallMillis = dueToday
        val second = Process(dir, clock, waitMillis = 50)
        val finished = CompletableDeferred<Unit>()
        second.triggers.dispatchAlarm(second.triggers.commitAlarm(firing(slot))!!) { finished.complete(Unit) }
        runBlocking { withTimeout(5_000) { finished.await() } }
        // The broadcast has ended, the plan arrives later: the run still happens, once.
        second.start()
        second.waitUntil("record") { second.records("alarm").isNotEmpty() }
        assertEquals(RunKind.NORMAL, second.records("alarm").single().kind)
        assertEquals(slot.firingId, second.records("alarm").single().id)
    }

    // ---- crash points ----

    private fun crashScenario(kind: RunKind, reason: String?, prepare: (Process, AlarmSlot, Instant) -> Unit) {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        clock.wallMillis = dueToday + 1_000
        val dying = Process(dir, clock, handler = ActionHandler { _, _ -> CompletableDeferred<Unit>().await(); emptyMap() })
        prepare(dying, slot, clock.now())

        val restarted = Process(dir, clock)
        restarted.start()
        val records = restarted.records("alarm")
        assertEquals(records.toString(), 1, records.count { it.id == slot.firingId })
        assertEquals(1, records.size)
        // What the record says must be what happened.
        assertEquals(kind, records.single().kind)
        assertEquals(reason, records.single().failureReason)
        assertTrue(restarted.ledger.marks().isEmpty())
        assertTrue(restarted.journal.list().isEmpty())
        // A second restart changes nothing.
        val again = Process(dir, clock)
        again.start()
        assertEquals(1, again.records("alarm").size)
    }

    @Test
    fun aProcessKilledRightAfterTheArrivalLeavesExactlyOneRecord() = crashScenario(RunKind.NOT_STARTED, "arrived only") { process, slot, _ ->
        process.triggers.commitAlarm(firing(slot))
    }

    @Test
    fun aProcessKilledAfterTheJournalEntryLeavesExactlyOneRecord() = crashScenario(RunKind.INTERRUPTED, "interrupted before start") { process, slot, now ->
        process.triggers.commitAlarm(firing(slot))
        process.journal.write(RunJournal.Entry(slot.firingId, "alarm", "1.0.0", "time.at", now, RunJournal.Stage.QUEUED, null))
    }

    @Test
    fun aProcessKilledWhileTheRunIsGoingOnLeavesExactlyOneInterruptedRecord() = crashScenario(RunKind.INTERRUPTED, "interrupted while running") { process, slot, _ ->
        // The action never returns, as if the process died in the middle of it.
        deliverWithoutWaiting(process, slot)
        process.waitUntil("journal RUNNING") { process.journal.list().singleOrNull()?.stage == RunJournal.Stage.RUNNING }
    }

    @Test
    fun aProcessKilledAfterTheRecordWasSavedLeavesExactlyOneRecord() = crashScenario(RunKind.NORMAL, null) { process, slot, now ->
        val ok = Process(process.dir, process.clock)
        ok.start()
        val ticket = ok.triggers.commitAlarm(firing(slot))!!
        ok.triggers.dispatchAlarm(ticket) { }
        ok.waitUntil("record") { ok.records("alarm").isNotEmpty() }
        ok.idle()
        // The mark and the journal entry that were not cleaned before the kill.
        ok.ledger.arrive(app.dalkak.triggers.Arrival(slot.firingId, "alarm", "1.0.0", "time.at", slot.revision, now.toEpochMilli()))
        ok.journal.write(RunJournal.Entry(slot.firingId, "alarm", "1.0.0", "time.at", now, RunJournal.Stage.RUNNING, null))
    }

    private fun deliverWithoutWaiting(process: Process, slot: AlarmSlot) {
        process.start()
        val ticket = process.triggers.commitAlarm(firing(slot))!!
        process.triggers.dispatchAlarm(ticket) { }
    }

    @Test
    fun reconcilingTwiceAddsNoRecords() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        clock.wallMillis = dueToday + 3 * 60 * 60_000L // far past the grace: lost
        val second = Process(dir, clock)
        second.journal.write(RunJournal.Entry("run-x", "alarm", "1.0.0", "time.at", Instant.now(), RunJournal.Stage.QUEUED, null))
        second.start()
        val after = second.records("alarm").size
        assertEquals(2, after) // the interrupted one and the missed one
        runBlocking {
            second.triggers.recoverStale(second.macros.idsOnDisk())
            second.triggers.applyPlan(rearm = true)
            second.triggers.recoverStale(second.macros.idsOnDisk())
            second.triggers.applyPlan(rearm = true)
        }
        assertEquals(after, second.records("alarm").size)
        assertEquals(1, second.records("alarm").count { it.id == slot.firingId })
    }

    // ---- plan updates ----

    @Test
    fun applyingThePlanWhileTodaysAlarmIsLateNeitherCancelsNorMovesIt() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val process = Process(dir, clock)
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.ledger.slots().values.single()
        val setsBefore = process.alarms.sets.size
        // Screen opened five minutes after the time: the delayed alarm is still inside its grace.
        clock.wallMillis = dueToday + 5 * 60_000L
        runBlocking { repeat(3) { process.triggers.applyPlan() } }
        assertEquals(slot, process.ledger.slots().values.single())
        assertEquals(setsBefore, process.alarms.sets.size)
        assertTrue(process.alarms.cancels.isEmpty())
        assertTrue(process.records("alarm").isEmpty())
    }

    @Test
    fun aMacroSavedWithoutChangingItsTriggerKeepsItsAlarm() {
        val process = Process(newDir(), FakeClock(morning))
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.ledger.slots().values.single()
        val setsBefore = process.alarms.sets.size
        process.macros.save(alarmYaml().replace("name: alarm", "name: renamed").replace("version: 1.0.0", "version: 1.1.0"), "alarm")
        runBlocking { process.triggers.applyPlan() }
        assertEquals(slot.firingId, process.ledger.slots().values.single().firingId)
        assertEquals(slot.dueMillis, process.ledger.slots().values.single().dueMillis)
        assertEquals(setsBefore, process.alarms.sets.size)
    }

    @Test
    fun anAlarmThatLostItsPlaceByAForceStopIsMissedOnceAndTheNextOneIsSet() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        // Force stopped (or the app was replaced): alarms are gone and nothing arrives. Back at 10:00.
        clock.wallMillis = Instant.parse("2026-11-27T10:00:00Z").toEpochMilli()
        val second = Process(dir, clock)
        second.start()
        val missed = second.records("alarm").single()
        assertEquals(slot.firingId, missed.id)
        assertEquals(RunKind.MISSED, missed.kind)
        assertEquals(dueTomorrow, second.ledger.slots().values.single().dueMillis)
        assertTrue(second.alarms.sets.any { it.dueMillis == dueTomorrow })
        assertTrue(second.ledger.marks().isEmpty())
        // Starting again records nothing more.
        val third = Process(dir, clock)
        third.start()
        assertEquals(1, third.records("alarm").size)
    }

    @Test
    fun anAlarmThatIsOnlyLateWithinItsGraceIsSetAgainNotMissed() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        clock.wallMillis = dueToday + 4 * 60_000L
        val second = Process(dir, clock)
        second.start()
        assertTrue(second.records("alarm").isEmpty())
        assertEquals(slot, second.ledger.slots().values.single())
        // Set again with its own time, which is in the past: Android delivers it at once.
        assertEquals(slot, second.alarms.sets.last())
    }

    @Test
    fun anAlarmForATriggerThatChangedDoesNotRunAndIsNotSetAgain() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val process = Process(dir, clock)
        process.macros.save(alarmYaml("08:30"))
        process.start()
        val old = process.ledger.slots().values.single()
        // The user moves the time to 09:00 before the old alarm rings.
        process.macros.save(alarmYaml("09:00"), "alarm")
        runBlocking { process.triggers.applyPlan() }
        val replacement = process.ledger.slots().values.single()
        assertTrue(replacement.revision != old.revision)
        assertTrue(replacement.firingId != old.firingId)
        val setsBefore = process.alarms.sets.size

        clock.wallMillis = dueToday
        deliver(process, old)
        process.idle()
        val record = process.records("alarm").single()
        assertEquals(RunKind.NOT_STARTED, record.kind)
        assertEquals(old.firingId, record.id)
        assertEquals("trigger changed", record.failureReason)
        // No alarm from the old definition, and the new slot is untouched.
        assertEquals(setsBefore, process.alarms.sets.size)
        assertEquals(replacement, process.ledger.slots().values.single())
    }

    @Test
    fun anAlarmForATriggerEditedWhileTheAppWasDeadIsNotStartedAndTheNewDefinitionIsSet() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml("08:30"))
        first.start()
        val old = first.ledger.slots().values.single()
        first.macros.save(alarmYaml("09:00"), "alarm") // edited on disk, the process then died
        clock.wallMillis = dueToday
        val second = Process(dir, clock)
        val finished = CompletableDeferred<Unit>()
        second.triggers.dispatchAlarm(second.triggers.commitAlarm(firing(old))!!) { finished.complete(Unit) }
        second.start()
        runBlocking { withTimeout(5_000) { finished.await() } }
        second.waitUntil("record") { second.records("alarm").isNotEmpty() }
        assertEquals(RunKind.NOT_STARTED, second.records("alarm").single().kind)
        val slot = second.ledger.slots().values.single()
        assertEquals(Instant.parse("2026-11-27T09:00:00Z").toEpochMilli(), slot.dueMillis)
        assertEquals(9, slot.hour)
    }

    // ---- journal and records ----

    private fun triggerRun(process: Process, id: String = "pc", n: Int = 0) =
        process.pipeline.submit(
            RunRequest(id, RunContext(TriggerEvent("intent.received", mapOf("n" to "run-$n"))), null, "1.0.0"),
        )

    private val intentYaml = yaml("pc", "[{ intent.received: { action: app.test.GO } }]", title = "{{trigger.n}}")

    @Test
    fun aRunWhoseJournalEntryCannotBeWrittenDoesNotRunAndIsNotStarted() {
        val ran = AtomicInteger()
        val process = Process(newDir(), FakeClock(morning), handler = ActionHandler { _, _ -> ran.incrementAndGet(); emptyMap() })
        process.macros.save(intentYaml)
        process.dir.resolve("journal").setWritable(false)
        triggerRun(process)
        process.idle()
        assertEquals(0, ran.get())
        val record = process.records("pc").single()
        assertEquals(RunKind.NOT_STARTED, record.kind)
        assertEquals("no journal", record.failureReason)
        assertEquals(0, process.notices.lost.get())
    }

    @Test
    fun whenNeitherRecordNorJournalCanBeWrittenTheUserIsToldWithANotification() {
        val ran = AtomicInteger()
        val process = Process(newDir(), FakeClock(morning), handler = ActionHandler { _, _ -> ran.incrementAndGet(); emptyMap() })
        process.macros.save(intentYaml)
        process.dir.resolve("journal").setWritable(false)
        process.dir.resolve("runs").setWritable(false)
        triggerRun(process)
        process.idle()
        assertEquals(0, ran.get())
        process.waitUntil("notice") { process.notices.lost.get() == 1 }
        assertEquals(1, process.notices.lost.get())
    }

    @Test
    fun aFailedRecordWriteKeepsTheJournalAndTheNextReconcileWritesTheRecord() {
        val dir = newDir()
        val clock = FakeClock(morning)
        lateinit var process: Process
        process = Process(dir, clock, handler = ActionHandler { _, _ ->
            // The disk fills up while the action runs: the final record cannot be written.
            process.dir.resolve("runs").setWritable(false)
            emptyMap()
        })
        process.macros.save(intentYaml)
        triggerRun(process)
        process.idle()
        assertTrue(process.records("pc").isEmpty())
        assertEquals(RunJournal.Stage.RUNNING, process.journal.list().single().stage)

        dir.resolve("runs").setWritable(true)
        val restarted = Process(dir, clock)
        restarted.start()
        val record = restarted.records("pc").single()
        assertEquals(RunKind.INTERRUPTED, record.kind)
        assertTrue(restarted.journal.list().isEmpty())
    }

    @Test
    fun aNotStartedRecordThatCannotBeSavedLeavesTheJournalEntry() {
        val process = Process(newDir(), FakeClock(morning))
        process.macros.save(intentYaml)
        File(process.dir, "macros/pc.yaml").writeText("dalkak: 1\nid: pc\nname: [broken\n")
        process.dir.resolve("runs").setWritable(false)
        triggerRun(process)
        process.idle()
        // Not removed: its record is not on disk.
        assertEquals(1, process.journal.list().size)
        assertTrue(process.records("pc").isEmpty())
        process.dir.resolve("runs").setWritable(true)
        val restarted = Process(process.dir, process.clock)
        restarted.start()
        assertEquals(1, restarted.records("pc").size)
        assertTrue(restarted.journal.list().isEmpty())
    }

    @Test
    fun anExceptionThatIsNotAnIoErrorBecomesTheFailureRecordOfThatRunOnly() {
        val calls = AtomicInteger()
        val process = Process(newDir(), FakeClock(morning), handler = ActionHandler { _, _ ->
            if (calls.incrementAndGet() == 1) throw IllegalStateException("boom") else emptyMap()
        })
        process.macros.save(intentYaml)
        triggerRun(process, n = 1)
        triggerRun(process, n = 2)
        process.idle()
        val records = process.records("pc")
        assertEquals(2, records.size)
        assertEquals(1, records.count { it.status == RunStatus.SUCCESS })
        assertEquals(1, records.count { it.status == RunStatus.FAILED })
        assertTrue(process.journal.list().isEmpty())
    }

    // ---- queue ----

    @Test
    fun threeHundredSubmissionsRunInTheOrderTheyWereSubmitted() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val process = Process(newDir(), FakeClock(morning), maxPending = 300, handler = ActionHandler { _, params ->
            seen += params.getValue("title") as String
            emptyMap()
        })
        process.macros.save(intentYaml)
        repeat(300) { triggerRun(process, n = it) }
        process.idle()
        assertEquals((0 until 300).map { "run-$it" }, seen.toList())
        // The store keeps the newest 200 records; every run left one and the journal is empty.
        assertEquals(200, process.runs.history("pc", 0, 300).records.size)
        assertTrue(process.journal.list().isEmpty())
        assertEquals(process.wake.acquired.get(), process.wake.released.get())
    }

    @Test
    fun aMacroDeletedAndMadeAgainDoesNotOverlapItsOldRunsAndKeepsItsOwnCount() {
        val gate = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val overlapped = AtomicInteger()
        val process = Process(newDir(), FakeClock(morning), maxPending = 3, handler = ActionHandler { _, _ ->
            if (running.incrementAndGet() > 1) overlapped.incrementAndGet()
            gate.await()
            running.decrementAndGet()
            emptyMap()
        })
        process.macros.save(intentYaml)
        (1..3).forEach { triggerRun(process, n = it) }
        process.waitUntil("first run started") { running.get() == 1 }
        // Delete, make again under the same id.
        process.macros.delete("pc")
        process.pipeline.forget("pc")
        process.macros.save(intentYaml)
        val accepted = (1..4).map { triggerRun(process, n = 10 + it).accepted }
        // The old run still goes on: the new queue holds its own three and refuses the fourth.
        assertEquals(listOf(true, true, true, false), accepted)
        gate.complete(Unit)
        process.idle()
        assertEquals(0, overlapped.get())
        // The old runs left no trace in the new count: three more are accepted again.
        assertEquals(listOf(true, true, true), (1..3).map { triggerRun(process, n = 20 + it).accepted })
        process.idle()
        assertEquals(process.wake.acquired.get(), process.wake.released.get())
    }

    // ---- service and wake lock ----

    @Test
    fun aRunKeepsTheServiceUpEvenForAMacroThatWaitsForNothing() {
        val gate = CompletableDeferred<Unit>()
        val process = Process(newDir(), FakeClock(morning), handler = ActionHandler { _, _ -> gate.await(); emptyMap() })
        process.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        process.start()
        // Only `boot.completed`: nothing to wait for, so no service.
        assertEquals(0, process.service.starts.get())
        val stopsBefore = process.service.stops.get()
        triggerRun(process)
        process.waitUntil("service asked for") { process.service.starts.get() >= 1 }
        assertEquals(1, process.pipeline.activeRuns())
        gate.complete(Unit)
        process.idle()
        process.waitUntil("service let go") { process.service.stops.get() > stopsBefore }
    }

    @Test
    fun aServiceStartThatAndroidRefusesIsReportedOnceAndTheStateStaysStopped() {
        val process = Process(newDir(), FakeClock(morning))
        process.service.refuse = true
        process.macros.save(yaml("pc", "[{ power.connected: {} }]"))
        process.start()
        runBlocking { process.triggers.applyPlan() }
        assertTrue(process.service.starts.get() >= 2)
        assertFalse(process.serviceRunning.value)
        assertEquals(1, process.notices.serviceFailed.get())
        // The service comes up later by itself: the state follows it and the next refusal is told again.
        process.serviceRunning.value = true
        assertTrue(process.serviceRunning.value)
    }

    @Test
    fun theWakeLockIsHeldPerRunAndAlwaysLetGo() {
        val process = Process(newDir(), FakeClock(morning), maxPending = 2, handler = ActionHandler { _, _ -> throw IllegalStateException("x") })
        process.macros.save(intentYaml)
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

    // ---- intent.received ----

    @Test
    fun anIntentDoesNothingWhenTheSwitchIsOffOrTheSenderIsNotTheShell() {
        var enabled = true
        val process = Process(newDir(), FakeClock(morning), intentEnabled = { enabled })
        process.macros.save(intentYaml)
        process.start()
        assertEquals(0, runBlocking { process.triggers.onIntent("app.test.GO", emptyMap(), senderTrusted = false) })
        // The receiver was still registered a moment ago, then the switch went off.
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
        val process = Process(newDir(), clock, maxPending = 50, handler = ActionHandler { _, _ -> ran.incrementAndGet(); emptyMap() })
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
        // The wall clock jumping around changes nothing; elapsed time does.
        clock.wallMillis -= 3_600_000L
        clock.elapsed += 30_000L
        assertEquals(0, runBlocking { process.triggers.onIntent("app.test.GO", emptyMap(), true) })
        clock.elapsed += 31_000L
        assertEquals(1, runBlocking { process.triggers.onIntent("app.test.GO", emptyMap(), true) })
    }

    // ---- boot ----

    @Test
    fun bootCompletedFiresOnlyForARealBootAndOncePerBoot() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        first.macros.save(yaml("other", "[{ boot.completed: {} }]"))
        first.ledger.rememberBootIfUnknown(7)
        first.start()
        // Android 15 sends BOOT_COMPLETED again when a force-stopped app is opened: same counter.
        assertFalse(first.triggers.noteBootBroadcast(7))
        runBlocking { first.triggers.fireBootIfPending() }
        first.idle()
        assertTrue(first.records("pc").isEmpty())
        // A real boot: the counter is new. The note is on disk before the plan is asked.
        assertTrue(first.triggers.noteBootBroadcast(8))
        val second = Process(dir, clock)
        second.start() // the process the boot receiver started
        second.idle()
        assertEquals(1, second.records("pc").size)
        assertEquals(1, second.records("other").size)
        assertEquals("boot.completed", second.records("pc").single().triggerType)
        // Another start, and the broadcast again with the same counter: no more.
        val third = Process(dir, clock)
        third.start()
        assertFalse(third.triggers.noteBootBroadcast(8))
        third.idle()
        assertEquals(1, third.records("pc").size)
    }

    @Test
    fun aBootRepeatedAfterACrashInTheMiddleAddsNoSecondRun() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        first.ledger.rememberBootIfUnknown(1)
        first.triggers.noteBootBroadcast(2)
        first.start()
        first.idle()
        assertEquals(1, first.records("pc").size)
        // The crash came before "boot done" was written: the boot is pending again.
        first.ledger.beginBoot(null)
        val state = File(dir, "ledger/state.json")
        state.writeText(state.readText().replace("}", ",\"bootPending\":2}"))
        val second = Process(dir, clock)
        second.start()
        second.idle()
        assertEquals(1, second.records("pc").size)
    }

    @Test
    fun theUnreadableMacroFolderDoesNotCancelAlarms() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val second = Process(dir, clock)
        runBlocking {
            second.triggers.recoverStale(null)
            second.triggers.releaseStart(touchAlarms = false)
        }
        assertTrue(second.alarms.cancels.isEmpty())
        assertNotNull(second.ledger.slots()["alarm#0"])
        assertNull(second.alarms.sets.firstOrNull())
    }

    // ---- M3a second review: one record per firing ----

    private fun countingHandler(ran: AtomicInteger) = ActionHandler { _, _ -> ran.incrementAndGet(); emptyMap() }

    @Test
    fun aProcessKilledBetweenTheArrivalMarkAndTheSlotLeavesOneNotStartedRecordAndNoRun() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        // The mark reached the disk; the slot still names the same firing.
        clock.wallMillis = dueToday + 1_000
        first.ledger.arrive(app.dalkak.triggers.Arrival(slot.firingId, "alarm", "1.0.0", "time.at", slot.revision, clock.wallMillis))

        val ran = AtomicInteger()
        val second = Process(dir, clock, handler = countingHandler(ran))
        second.start()
        // The firing is settled as "not started" and its slot moved on, so no alarm is set again for it.
        assertEquals(dueTomorrow, second.ledger.slots().values.single().dueMillis)
        assertTrue(second.alarms.sets.none { it.firingId == slot.firingId })
        // The old alarm is delivered anyway (it survived the process).
        deliver(second, slot)
        second.idle()
        val only = second.records("alarm").single()
        assertEquals(slot.firingId, only.id)
        assertEquals(RunKind.NOT_STARTED, only.kind)
        assertEquals(0, ran.get())
        assertTrue(second.ledger.marks().isEmpty())
        // And a record that says "not started" is never followed by a run, however the alarm comes again.
        deliver(second, slot)
        second.idle()
        assertEquals(1, second.records("alarm").size)
        assertEquals(0, ran.get())
    }

    @Test
    fun aStartThatReadsTheMarkBetweenTheMarkAndTheInFlightNoteOfAnAlarmLeavesTheAlarmAlone() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        clock.wallMillis = dueToday + 1_000
        val ran = AtomicInteger()
        val second = Process(dir, clock, handler = countingHandler(ran))
        second.macros.listAll()
        // The start's reconcile runs exactly while the alarm's mark is on disk and the commit is not finished.
        var seenInHook = false
        second.markHook = {
            runBlocking { second.triggers.recoverStale(second.macros.idsOnDisk()) }
            // The start left the mark alone: it is still there and nothing was written for the firing.
            seenInHook = second.ledger.hasMark(slot.firingId) && second.records("alarm").isEmpty()
        }
        val ticket = second.triggers.commitAlarm(firing(slot))!!
        second.markHook = {}
        assertTrue("the start settled a mark that the alarm was handling", seenInHook)
        assertTrue(second.records("alarm").isEmpty())
        second.start()
        second.triggers.dispatchAlarm(ticket) { }
        second.waitUntil("record") { second.records("alarm").isNotEmpty() }
        second.idle()
        assertEquals(listOf(RunKind.NORMAL), second.records("alarm").map { it.kind })
        assertEquals(1, ran.get())
    }

    @Test
    fun aStartThatReadsTheMarkOfAnOverdueClaimLeavesItToTheClaim() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        clock.wallMillis = Instant.parse("2026-11-27T10:00:00Z").toEpochMilli()
        val second = Process(dir, clock)
        var seenInHook = false
        second.markHook = {
            runBlocking { second.triggers.recoverStale(second.macros.idsOnDisk()) }
            // The start left the "missed" mark to the claim: it is still there and nothing was written yet.
            seenInHook = second.ledger.marks().any { it.missed } && second.records("alarm").isEmpty()
        }
        second.start()
        second.markHook = {}
        assertTrue("the start settled a mark that the claim was writing", seenInHook)
        assertEquals(listOf(RunKind.MISSED), second.records("alarm").map { it.kind })
        assertTrue(second.ledger.marks().isEmpty())
    }

    @Test
    fun aMacroTurnedOffBeforeItsAlarmWasOverdueLeavesNoMissedRecord() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        // The user turns it off; the app is not running, so nothing sees the switch.
        first.macros.save(alarmYaml().replace("name: alarm", "name: alarm\nenabled: false"), "alarm")
        clock.wallMillis = Instant.parse("2026-11-27T10:00:00Z").toEpochMilli()
        val second = Process(dir, clock)
        second.start()
        assertTrue(second.records("alarm").isEmpty())
        assertTrue(second.ledger.slots().isEmpty())
        assertTrue(second.ledger.marks().isEmpty())
        assertTrue("alarm#0" in second.alarms.cancels)
    }

    // ---- disk and ledger files ----

    @Test
    fun aFullDiskDuringTheScheduleWriteDoesNotStopTheRestOfTheStartAndIsToldOnce() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val process = Process(dir, clock)
        process.macros.save(alarmYaml())
        process.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        process.ledger.rememberBootIfUnknown(7)
        assertTrue(process.triggers.noteBootBroadcast(8))
        File(dir, "ledger").setWritable(false)
        process.start()
        process.idle()
        // The pending boot still ran and the service was asked for.
        assertEquals(1, process.records("pc").size)
        assertTrue(process.service.starts.get() >= 1)
        assertTrue(process.triggers.scheduleSaveFailed)
        assertEquals(1, process.notices.scheduleFailed.get())
        runBlocking { process.triggers.applyPlan() }
        assertEquals(1, process.notices.scheduleFailed.get())
        // Space is back: the next application writes the schedule and clears the state.
        File(dir, "ledger").setWritable(true)
        runBlocking { process.triggers.applyPlan() }
        assertFalse(process.triggers.scheduleSaveFailed)
        assertNotNull(process.ledger.slots()["alarm#0"])
    }

    @Test
    fun anUnreadableMarkIsRemovedAndCountedAndTheUserIsToldOnce() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val process = Process(dir, clock)
        process.macros.save(alarmYaml())
        File(dir, "ledger/arrived/broken.json").writeText("{ not json")
        process.start()
        assertFalse(File(dir, "ledger/arrived/broken.json").exists())
        assertEquals(1, process.triggers.ledgerDamageLast24h())
        assertEquals(1, process.notices.ledgerDamaged.get())
        // A later start finds nothing more and does not tell again.
        val again = Process(dir, clock)
        again.start()
        assertEquals(0, again.notices.ledgerDamaged.get())
    }

    @Test
    fun aBrokenScheduleFileIsPutAsideCountedAndTheSlotsAreMadeAgain() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        File(dir, "ledger/schedule.json").writeText("[ nope")
        val second = Process(dir, clock)
        second.start()
        assertTrue(File(dir, "ledger/schedule.broken.json").isFile)
        assertEquals(1, second.triggers.ledgerDamageLast24h())
        assertEquals(1, second.notices.ledgerDamaged.get())
        assertEquals(dueToday, second.ledger.slots().values.single().dueMillis)
    }

    // ---- wake lock and service ----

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
        // Past the ceiling the lock is no longer renewed (it runs out by itself).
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
    fun aServiceThatSeesNoNeedTurnsItsStatusOffThenLooksAgainAndStaysWhenARunCameIn() {
        val statuses = mutableListOf<Boolean>()
        var active = false
        // A run is submitted right when the status goes off.
        val stop = app.dalkak.service.ServiceStopGate.shouldStop({ active }) { running ->
            statuses += running
            if (!running) active = true
        }
        assertFalse(stop)
        assertEquals(listOf(false, true), statuses)
        // With no run it stops and the status stays off, so a later submission asks for a start.
        statuses.clear()
        assertTrue(app.dalkak.service.ServiceStopGate.shouldStop({ false }) { statuses += it })
        assertEquals(listOf(false), statuses)
        val running = MutableStateFlow(false)
        val fake = FakeService()
        ServiceSupervisor(fake, FakeNotices(), running).update(true)
        assertEquals(1, fake.starts.get())
    }

    // ---- M3a third review: failing writes ----

    @Test
    fun aJournalEntryWhoseInterruptedRecordCouldNotBeSavedKeepsItsArrivalMarkFromBeingSettledAsNotStarted() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        clock.wallMillis = dueToday + 1_000
        // The run had started: mark and journal entry (running) are on disk, then the process died.
        val dying = Process(dir, clock)
        dying.triggers.commitAlarm(firing(slot))
        dying.journal.write(RunJournal.Entry(slot.firingId, "alarm", "1.0.0", "time.at", clock.now(), RunJournal.Stage.RUNNING, null))

        // The restart cannot write the "interrupted" record this time.
        val flaky = Process(dir, clock, runsWrap = { FlakyRunStore(it).also { store -> store.failSaveKinds = setOf(RunKind.INTERRUPTED) } })
        flaky.start()
        assertTrue(flaky.records("alarm").isEmpty())
        assertEquals(1, flaky.journal.list().size)
        assertTrue(flaky.ledger.hasMark(slot.firingId))
        // The slot moved on, so the alarm is not made for the firing again.
        assertTrue(flaky.alarms.sets.none { it.firingId == slot.firingId })

        // The next start settles the journal entry first: one record, and it says the run was interrupted.
        val third = Process(dir, clock)
        third.start()
        val only = third.records("alarm").single()
        assertEquals(RunKind.INTERRUPTED, only.kind)
        assertEquals("interrupted while running", only.failureReason)
        assertTrue(third.ledger.marks().isEmpty())
        assertTrue(third.journal.list().isEmpty())
    }

    @Test
    fun anArrivalMarkThatCannotBeWrittenKeepsTheSlotRunsNothingAndSetsARetry() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val ran = AtomicInteger()
        val process = Process(dir, clock, handler = countingHandler(ran))
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.ledger.slots().values.single()
        clock.wallMillis = dueToday + 1_000
        File(dir, "ledger/arrived").setWritable(false)
        assertNull(process.triggers.commitAlarm(firing(slot)))
        // Nothing moved: the slot still waits for this firing, and the same firing is tried again soon.
        assertEquals(slot, process.ledger.slots().values.single())
        assertEquals(slot.firingId, process.alarms.sets.last().firingId)
        assertEquals(clock.wallMillis + 60_000L, process.alarms.sets.last().dueMillis)
        assertTrue(process.alarms.sets.none { it.dueMillis == dueTomorrow })
        assertTrue(process.records("alarm").isEmpty())
        assertEquals(0, ran.get())
        // When the disk works again the retry arrives and the firing runs once.
        File(dir, "ledger/arrived").setWritable(true)
        clock.wallMillis += 60_000L
        deliver(process, slot)
        process.idle()
        assertEquals(listOf(RunKind.NORMAL), process.records("alarm").map { it.kind })
        assertEquals(1, ran.get())
        assertEquals(dueTomorrow, process.ledger.slots().values.single().dueMillis)
    }

    @Test
    fun aSlotThatCannotBeWrittenAfterTheMarkSetsNoAlarmForAnIdTheDiskDoesNotKnow() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val ran = AtomicInteger()
        val process = Process(dir, clock, handler = countingHandler(ran))
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.ledger.slots().values.single()
        clock.wallMillis = dueToday + 1_000
        val setsBefore = process.alarms.sets.size
        // The mark folder works, the schedule file's folder does not.
        File(dir, "ledger").setWritable(false)
        val ticket = process.triggers.commitAlarm(firing(slot))!!
        assertTrue(ticket.current)
        assertTrue(process.ledger.hasMark(slot.firingId))
        assertEquals(slot, process.ledger.slots().values.single())
        assertEquals(setsBefore, process.alarms.sets.size)
        assertEquals(1, process.notices.scheduleFailed.get())
    }

    @Test
    fun anAlarmIsSetOnlyAfterItsSlotIsOnDisk() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val process = Process(dir, clock)
        process.macros.save(alarmYaml("08:30"))
        process.start()
        val setsBefore = process.alarms.sets.size
        // The user edits the time, and the schedule cannot be written: no alarm for the new id, none cancelled.
        process.macros.save(alarmYaml("09:00"), "alarm")
        File(dir, "ledger").setWritable(false)
        runBlocking { process.triggers.applyPlan() }
        assertEquals(setsBefore, process.alarms.sets.size)
        assertTrue(process.alarms.cancels.isEmpty())
        File(dir, "ledger").setWritable(true)
        runBlocking { process.triggers.applyPlan() }
        val saved = process.ledger.slots().values.single()
        assertEquals(saved, process.alarms.sets.last())
    }

    @Test
    fun aStaleZeroFromAFinishedRunCannotTakeTheServiceDownUnderANewRun() {
        val gate = CompletableDeferred<Unit>()
        val process = Process(newDir(), FakeClock(morning), handler = ActionHandler { _, _ -> gate.await(); emptyMap() })
        process.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        process.start()
        triggerRun(process)
        process.waitUntil("service asked for") { process.service.starts.get() >= 1 }
        val stops = process.service.stops.get()
        // The notice of an earlier run's end arrives late, carrying a 0.
        process.pipeline.onActivity(0)
        assertEquals(stops, process.service.stops.get())
        gate.complete(Unit)
        process.idle()
        process.waitUntil("service let go") { process.service.stops.get() > stops }
    }

    @Test
    fun aBootStaysPendingUntilTheJournalHasItsRunsAndTheStartIsHeldOpenForIt() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val release = java.util.concurrent.CountDownLatch(1)
        val process = Process(dir, clock, journalHook = { release.await() })
        process.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        process.ledger.rememberBootIfUnknown(7)
        assertTrue(process.triggers.noteBootBroadcast(8))
        // The mark cannot be written either: the journal is the only trace the firing can have.
        File(dir, "ledger/arrived").setWritable(false)
        runBlocking { process.triggers.recoverStale(process.macros.idsOnDisk()) }
        process.triggers.publish()
        val done = CompletableDeferred<Unit>()
        process.triggers.afterSystemStart(clockChanged = false) { done.complete(Unit) }
        Thread.sleep(300)
        // The journal write is still blocked: the broadcast is not finished and the boot is still pending.
        assertFalse(done.isCompleted)
        assertEquals(8, process.ledger.pendingBoot())
        release.countDown()
        runBlocking { withTimeout(5_000) { done.await() } }
        process.idle()
        assertNull(process.ledger.pendingBoot())
        assertEquals(1, process.records("pc").size)
    }

    @Test
    fun aBootWhoseFiringLeftNoTraceStaysPendingAndIsMadeAgainWithoutDoubling() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val ran = AtomicInteger()
        val process = Process(dir, clock, handler = countingHandler(ran))
        process.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        process.ledger.rememberBootIfUnknown(7)
        process.triggers.noteBootBroadcast(8)
        // Neither the mark nor the journal can be written: no trace and no run.
        File(dir, "ledger/arrived").setWritable(false)
        File(dir, "journal").setWritable(false)
        File(dir, "runs").setWritable(false)
        process.start()
        process.idle()
        assertEquals(8, process.ledger.pendingBoot())
        File(dir, "ledger/arrived").setWritable(true)
        File(dir, "journal").setWritable(true)
        File(dir, "runs").setWritable(true)
        val again = Process(dir, clock, handler = countingHandler(ran))
        again.start()
        again.idle()
        assertNull(again.ledger.pendingBoot())
        assertEquals(1, again.records("pc").filter { it.kind == RunKind.NORMAL }.size)
    }

    @Test
    fun aMacroFileThatCannotBeReadKeepsItsAlarmAndItsOverdueFiringIsMissedNotDropped() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        // The file cannot be read now (it may only be for a moment).
        File(dir, "macros").walkTopDown().first { it.isFile && it.name.startsWith("alarm") }.writeText("{ not a macro")
        clock.wallMillis = Instant.parse("2026-11-27T10:00:00Z").toEpochMilli()
        val second = Process(dir, clock)
        second.start()
        assertTrue("alarm#0" !in second.alarms.cancels)
        assertEquals(listOf(RunKind.MISSED), second.records("alarm").map { it.kind })
        assertEquals(dueTomorrow, second.ledger.slots().values.single().dueMillis)
        assertEquals(slot.key, second.ledger.slots().values.single().key)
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
        renewTask!!.run() // does not throw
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

    // ---- M3a fourth review: what cannot be read is unknown, never "nothing" ----

    private fun assumeUnreadable(file: File) {
        file.setReadable(false)
        val unreadable = if (file.isDirectory) file.listFiles() == null else runCatching { file.readText() }.isFailure
        org.junit.Assume.assumeTrue("cannot make ${file.name} unreadable here", unreadable)
    }

    /** A process died after the arrival of the alarm's firing: its mark is on disk and the slot has moved on. */
    private fun diedAfterArrival(dir: File, clock: FakeClock, journalEntry: Boolean): AlarmSlot {
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        clock.wallMillis = dueToday + 1_000
        val dying = Process(dir, clock)
        dying.triggers.commitAlarm(firing(slot))
        if (journalEntry) {
            dying.journal.write(RunJournal.Entry(slot.firingId, "alarm", "1.0.0", "time.at", clock.now(), RunJournal.Stage.RUNNING, null))
        }
        return slot
    }

    @Test
    fun aJournalEntryThatCannotBeReadHoldsItsFiringUntilItCanBeRead() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val slot = diedAfterArrival(dir, clock, journalEntry = true)
        val entry = File(dir, "journal/${slot.firingId}.json")
        assumeUnreadable(entry)

        val ran = AtomicInteger()
        val second = Process(dir, clock, handler = countingHandler(ran))
        second.start()
        // Nothing was run, written or erased for the firing, and the user was told once.
        assertTrue(second.records("alarm").isEmpty())
        assertEquals(0, ran.get())
        assertTrue(second.ledger.hasMark(slot.firingId))
        assertTrue(entry.exists())
        assertEquals(1, second.notices.ledgerUnreadable.get())
        assertTrue(second.triggers.ledgerUnreadable)
        assertNull(second.triggers.commitAlarm(firing(slot)))
        assertTrue(second.records("alarm").isEmpty())

        entry.setReadable(true)
        val third = Process(dir, clock)
        third.start()
        val only = third.records("alarm").single()
        assertEquals(RunKind.INTERRUPTED, only.kind)
        assertEquals("interrupted while running", only.failureReason)
        assertTrue(third.ledger.marks().isEmpty())
        assertTrue(third.journal.list().isEmpty())
    }

    @Test
    fun aJournalFolderThatCannotBeListedDefersEveryArrivalMark() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val slot = diedAfterArrival(dir, clock, journalEntry = true)
        assumeUnreadable(File(dir, "journal"))
        val second = Process(dir, clock)
        second.start()
        assertTrue(second.records("alarm").isEmpty())
        assertTrue(second.ledger.hasMark(slot.firingId))
        assertEquals(1, second.notices.ledgerUnreadable.get())
        File(dir, "journal").setReadable(true)
        val third = Process(dir, clock)
        third.start()
        assertEquals(listOf(RunKind.INTERRUPTED), third.records("alarm").map { it.kind })
    }

    @Test
    fun anArrivalMarkThatCannotBeReadIsNotRemovedAndItsFiringDoesNotRun() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val slot = diedAfterArrival(dir, clock, journalEntry = false)
        val mark = File(dir, "ledger/arrived/${slot.firingId}.json")
        assumeUnreadable(mark)
        val ran = AtomicInteger()
        val second = Process(dir, clock, handler = countingHandler(ran))
        second.start()
        assertTrue(mark.exists())
        assertTrue(second.records("alarm").isEmpty())
        assertEquals(0, second.ledger.damageSince(0))
        assertEquals(1, second.notices.ledgerUnreadable.get())
        assertNull(second.triggers.commitAlarm(firing(slot)))
        assertEquals(0, ran.get())
        mark.setReadable(true)
        val third = Process(dir, clock)
        third.start()
        val only = third.records("alarm").single()
        assertEquals(RunKind.NOT_STARTED, only.kind)
        assertEquals("arrived only", only.failureReason)
    }

    @Test
    fun aMarkFolderThatCannotBeListedSettlesNothing() {
        val dir = newDir()
        val clock = FakeClock(morning)
        diedAfterArrival(dir, clock, journalEntry = false)
        assumeUnreadable(File(dir, "ledger/arrived"))
        val second = Process(dir, clock)
        second.start()
        assertTrue(second.records("alarm").isEmpty())
        assertEquals(1, second.notices.ledgerUnreadable.get())
        File(dir, "ledger/arrived").setReadable(true)
        val third = Process(dir, clock)
        third.start()
        assertEquals(listOf(RunKind.NOT_STARTED), third.records("alarm").map { it.kind })
    }

    @Test
    fun aScheduleThatCannotBeReadIsNeitherReplacedNorMovedAndItsAlarmsDoNotRun() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        clock.wallMillis = dueToday + 1_000
        val schedule = File(dir, "ledger/schedule.json")
        val before = schedule.readText()
        assumeUnreadable(schedule)
        val ran = AtomicInteger()
        val second = Process(dir, clock, handler = countingHandler(ran))
        second.start()
        assertTrue(second.alarms.sets.isEmpty())
        assertTrue(second.alarms.cancels.isEmpty())
        assertFalse(File(dir, "ledger/schedule.broken.json").exists())
        assertEquals(1, second.notices.ledgerUnreadable.get())
        assertNull(second.triggers.commitAlarm(firing(slot)))
        // The same firing is asked for again soon; nothing ran and nothing was written.
        assertEquals(slot.firingId, second.alarms.sets.last().firingId)
        assertTrue(second.records("alarm").isEmpty())
        assertEquals(0, ran.get())
        schedule.setReadable(true)
        assertEquals(before, schedule.readText())
        deliver(second, slot)
        second.idle()
        assertEquals(listOf(RunKind.NORMAL), second.records("alarm").map { it.kind })
        assertEquals(1, ran.get())
    }

    @Test
    fun aStateFileThatCannotBeReadKeepsThePendingBootAndRunsNothing() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        first.ledger.rememberBootIfUnknown(7)
        assertTrue(first.triggers.noteBootBroadcast(8))
        val state = File(dir, "ledger/state.json")
        val before = state.readText()
        assumeUnreadable(state)
        val ran = AtomicInteger()
        val second = Process(dir, clock, handler = countingHandler(ran))
        second.start()
        second.idle()
        assertEquals(0, ran.get())
        assertTrue(second.records("pc").isEmpty())
        assertEquals(1, second.notices.ledgerUnreadable.get())
        // A boot broadcast whose state is unknown is not acted on either.
        assertFalse(second.triggers.noteBootBroadcast(9))
        state.setReadable(true)
        assertEquals(before, state.readText())
        val third = Process(dir, clock, handler = countingHandler(ran))
        third.start()
        third.idle()
        assertEquals(1, ran.get())
        assertEquals(listOf(RunKind.NORMAL), third.records("pc").map { it.kind })
        assertNull(third.ledger.pendingBoot())
    }

    @Test
    fun aBootRetriedInTheSameProcessAfterEveryWriteFailedRunsOnceNotZeroTimes() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val ran = AtomicInteger()
        val process = Process(dir, clock, handler = countingHandler(ran))
        process.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        process.ledger.rememberBootIfUnknown(7)
        process.triggers.noteBootBroadcast(8)
        listOf("ledger/arrived", "journal", "runs").forEach { File(dir, it).setWritable(false) }
        process.start()
        process.idle()
        assertEquals(0, ran.get())
        assertEquals(8, process.ledger.pendingBoot())
        // The disk works again. The retry in this same process must not trust what memory says about the first try.
        listOf("ledger/arrived", "journal", "runs").forEach { File(dir, it).setWritable(true) }
        runBlocking { process.triggers.fireBootIfPending() }
        process.idle()
        assertEquals(1, ran.get())
        assertEquals(listOf(RunKind.NORMAL), process.records("pc").map { it.kind })
        assertNull(process.ledger.pendingBoot())
    }

    @Test
    fun aFiringWhoseBootPendingSurvivedKeepsItsRecordThroughTwoHundredNewerOnes() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val firstRan = AtomicInteger()
        val first = Process(dir, clock, handler = countingHandler(firstRan))
        first.macros.save(yaml("pc", "[{ boot.completed: {} }]"))
        first.ledger.rememberBootIfUnknown(7)
        first.triggers.noteBootBroadcast(8)
        first.start()
        first.idle()
        assertEquals(1, firstRan.get())
        // "Boot done" could not be written: the boot is pending again.
        val state = File(dir, "ledger/state.json")
        state.writeText(state.readText().replace("}", ",\"bootPending\":8}"))
        val base = Instant.parse("2026-11-28T00:00:00Z")
        (1..200).forEach { n ->
            first.runs.saveIfAbsent(
                app.dalkak.engine.run.RunRecord(
                    "later-$n", "pc", "1.0.0", "manual", base.plusSeconds(n.toLong()), base.plusSeconds(n.toLong()),
                    RunStatus.SUCCESS, emptyList(), false,
                ),
                null, RunKind.NORMAL,
            )
        }
        val ran = AtomicInteger()
        val second = Process(dir, clock, handler = countingHandler(ran))
        second.start()
        second.idle()
        // The boot record was kept because a pending boot could still call it back: the action is not run again.
        assertEquals(0, ran.get())
        assertTrue(second.runs.has("pc", "boot-8-pc-0"))
        assertNull(second.ledger.pendingBoot())
    }

    @Test
    fun anAlarmOfAnOlderIdIsNotSetOnceTheDiskNamesANewerOne() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val process = Process(dir, clock)
        process.macros.save(alarmYaml())
        process.start()
        val slot = process.ledger.slots().values.single()
        val setsBefore = process.alarms.sets.size
        // Right before the alarm of the old id is set, another path moves the slot to a newer id.
        process.triggers.beforeAlarmSet = { s ->
            process.ledger.updateSlots { it[s.key] = it.getValue(s.key).copy(firingId = "newer-id") }
        }
        runBlocking { process.triggers.applyPlan(rearm = true) }
        process.triggers.beforeAlarmSet = {}
        assertTrue(process.alarms.sets.drop(setsBefore).none { it.firingId == slot.firingId })
        assertEquals("newer-id", process.ledger.slots().values.single().firingId)
    }

    @Test
    fun aMarkWhoseSlotCannotBeMovedIsNotSettledAsNotStarted() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val first = Process(dir, clock)
        first.macros.save(alarmYaml())
        first.start()
        val slot = first.ledger.slots().values.single()
        clock.wallMillis = dueToday + 1_000
        // The mark reached the disk, the slot still waits for the same firing.
        first.ledger.arrive(app.dalkak.triggers.Arrival(slot.firingId, "alarm", "1.0.0", "time.at", slot.revision, clock.wallMillis))
        val schedule = File(dir, "ledger/schedule.json")
        assumeUnreadable(schedule)
        val second = Process(dir, clock)
        second.start()
        // A "not started" record now would be followed by a run when the slot's alarm is set again.
        assertTrue(second.records("alarm").isEmpty())
        assertTrue(second.ledger.hasMark(slot.firingId))
        schedule.setReadable(true)
        val third = Process(dir, clock)
        third.start()
        assertEquals(listOf(RunKind.NOT_STARTED), third.records("alarm").map { it.kind })
        assertTrue(third.alarms.sets.none { it.firingId == slot.firingId })
    }

    @Test
    fun aJournalFileThatIsReadToTheEndAndIsNotAnEntryIsDamageAndSettlesTheFiringAsMaybeRun() {
        val dir = newDir()
        val clock = FakeClock(morning)
        val slot = diedAfterArrival(dir, clock, journalEntry = false)
        File(dir, "journal/${slot.firingId}.json").writeText("{ not an entry")
        File(dir, "journal/orphan-id.json").writeText("[]")
        val ran = AtomicInteger()
        val second = Process(dir, clock, handler = countingHandler(ran))
        second.start()
        val only = second.records("alarm").single()
        assertEquals(slot.firingId, only.id)
        assertEquals(RunKind.INTERRUPTED, only.kind)
        assertEquals("interrupted while running", only.failureReason)
        assertEquals(0, ran.get())
        assertTrue(second.journal.scan().corrupt.isEmpty())
        assertTrue(second.ledger.marks().isEmpty())
        assertEquals(2, second.ledger.damageSince(0))
    }
}
