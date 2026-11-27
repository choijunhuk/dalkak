package app.dalkak.runtime

import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.store.BrokenReason
import app.dalkak.store.JsonRunStore
import app.dalkak.store.MacroStore
import app.dalkak.store.RunKind
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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

class RunPipelineTest {
    @get:Rule val temporary = TemporaryFolder()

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

    private val macroYaml = """
        dalkak: 1
        id: deposit
        name: Deposit
        version: 2.0.0
        when: [{ power.connected: {} }]
        do:
          - notify: { title: t, text: x }
    """.trimIndent()

    private inner class Rig(
        maxPending: Int = 10,
        val handler: ActionHandler = ActionHandler { _, _ -> emptyMap() },
        dir: File = temporary.root,
        val beforeExecute: () -> Unit = {},
        journalHook: (RunJournal.Entry) -> Unit = {},
        runsWrap: (JsonRunStore) -> app.dalkak.store.RunStore = { it },
    ) {
        val macros = MacroStore(File(dir, "macros"))
        val store = JsonRunStore(File(dir, "runs"))
        val runs: app.dalkak.store.RunStore = runsWrap(store)
        val journal = RunJournal(File(dir, "journal"), journalHook)
        val recorded = AtomicInteger()
        val acquired = AtomicInteger()
        val released = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pipeline = RunPipeline(
            scope = scope, macros = macros, runs = runs, journal = journal,
            executorFor = { lookup -> beforeExecute(); Executor(handler, macroLookup = lookup) },
            messages = messages, hashOf = { "hash-of-${it.length}" }, maxPending = maxPending,
            onRecorded = { _, _ -> recorded.incrementAndGet() },
            wake = object : WakePort {
                override fun acquire() { acquired.incrementAndGet() }
                override fun release() { released.incrementAndGet() }
            },
        )

        fun request(trigger: String = "power.connected", dryRun: Boolean = false, id: String = "deposit") =
            RunRequest(id, RunContext(TriggerEvent(trigger), dryRun = dryRun), null, "2.0.0")

        fun awaitRecords(count: Int) = runBlocking {
            withTimeout(5_000) { while (recorded.get() < count) delay(10) }
        }

        fun waitIdle() = runBlocking {
            withTimeout(5_000) { while (pipeline.activeRuns() != 0) delay(10) }
        }

        fun summaries(id: String = "deposit") = runs.history(id, 0, 50).records
    }

    @Test
    fun aTriggerRunIsRecordedWithItsTriggerAndLeavesNoJournalEntry() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        val submission = rig.pipeline.submit(rig.request())
        assertTrue(submission.accepted)
        rig.awaitRecords(1)
        val only = rig.summaries().single()
        assertEquals(RunStatus.SUCCESS, only.status)
        assertEquals("power.connected", only.triggerType)
        assertEquals(RunKind.NORMAL, only.kind)
        assertEquals("2.0.0", only.macroVersion)
        assertTrue(rig.journal.list().isEmpty())
    }

    @Test
    fun theJournalHasTheRunBeforeItStartsAndItsEntryNamesTheTrigger() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val rig = Rig(handler = { _, _ -> started.complete(Unit); gate.await(); emptyMap() })
        rig.macros.save(macroYaml)
        rig.pipeline.submit(rig.request())
        runBlocking { withTimeout(5_000) { started.await() } }
        val entry = rig.journal.list().single()
        assertEquals("deposit", entry.macroId)
        assertEquals("power.connected", entry.triggerType)
        assertEquals(RunJournal.Stage.RUNNING, entry.stage)
        assertTrue(rig.summaries().isEmpty())
        gate.complete(Unit)
        rig.awaitRecords(1)
        assertTrue(rig.journal.list().isEmpty())
    }

    @Test
    fun aRunThatDiesInTheMiddleIsFinishedAsInterruptedAtTheNextStart() {
        val dir = temporary.newFolder()
        val started = CompletableDeferred<Unit>()
        // The first process: the action never returns, as if the process were killed during the request.
        val before = Rig(handler = { _, _ -> started.complete(Unit); CompletableDeferred<Unit>().await(); emptyMap() }, dir = dir)
        before.macros.save(macroYaml)
        before.pipeline.submit(before.request(trigger = "time.at"))
        runBlocking { withTimeout(5_000) { started.await() } }
        assertTrue(before.summaries().isEmpty())

        // The second process starts and finds the entry.
        val after = Rig(dir = dir)
        val recovered = after.pipeline.recoverInterrupted(setOf("deposit"))
        assertEquals(setOf("deposit"), recovered)
        val record = after.summaries().single()
        assertEquals(RunKind.INTERRUPTED, record.kind)
        assertEquals(RunStatus.FAILED, record.status)
        assertEquals("time.at", record.triggerType)
        assertEquals("2.0.0", record.macroVersion)
        assertEquals("interrupted while running", record.failureReason)
        assertTrue(after.journal.list().isEmpty())
        // It reaches the "needs a look" list on the home screen.
        assertEquals(listOf(record.id), after.store.listUnreviewedFailures(setOf("deposit"), emptySet()).map { it.id })
        // The next start has nothing left to do.
        assertTrue(after.pipeline.recoverInterrupted(setOf("deposit")).isEmpty())
        assertEquals(1, after.summaries().size)
    }

    @Test
    fun aRunThatWasOnlyWaitingIsInterruptedWithADifferentSentence() {
        val rig = Rig()
        rig.journal.write(RunJournal.Entry("run-1", "deposit", "2.0.0", "intent.received", Instant.parse("2026-11-27T01:00:00Z"), RunJournal.Stage.QUEUED, null))
        rig.pipeline.recoverInterrupted(setOf("deposit"))
        val record = rig.summaries().single()
        assertEquals("interrupted before start", record.failureReason)
        assertEquals(Instant.parse("2026-11-27T01:00:00Z"), record.startedAt)
        assertEquals(RunKind.INTERRUPTED, record.kind)
    }

    @Test
    fun aRunThatFinishedIsLeftAloneEvenIfItsEntryWasNotCleaned() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        rig.pipeline.submit(rig.request())
        rig.awaitRecords(1)
        val done = rig.summaries().single()
        // Crash between saving the record and removing the entry.
        rig.journal.write(RunJournal.Entry(done.id, "deposit", "2.0.0", "power.connected", done.startedAt, RunJournal.Stage.RUNNING, null))
        assertTrue(rig.pipeline.recoverInterrupted(setOf("deposit")).isEmpty())
        val after = rig.summaries()
        assertEquals(1, after.size)
        assertEquals(RunKind.NORMAL, after.single().kind)
        assertEquals(RunStatus.SUCCESS, after.single().status)
        assertTrue(rig.journal.list().isEmpty())
    }

    @Test
    fun aDeletedMacrosJournalEntryIsDroppedWithoutARecord() {
        val rig = Rig()
        rig.journal.write(RunJournal.Entry("run-9", "gone", "1.0.0", "manual", Instant.now(), RunJournal.Stage.RUNNING, null))
        assertTrue(rig.pipeline.recoverInterrupted(setOf("deposit")).isEmpty())
        assertTrue(rig.journal.list().isEmpty())
        assertTrue(rig.summaries("gone").isEmpty())
    }

    @Test
    fun dryRunsAreNotJournaled() {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        // A dry run does not call the action handlers, so the run is held where the engine is about to start.
        val rig = Rig(beforeExecute = { started.complete(Unit); runBlocking { gate.await() } })
        rig.macros.save(macroYaml)
        val stored = rig.macros.load("deposit")!!
        rig.pipeline.submit(RunRequest("deposit", RunContext(TriggerEvent("manual"), dryRun = true), stored, "2.0.0"))
        // Looked at while the run is blocked: a journal entry written for a dry run would be on disk now.
        runBlocking { withTimeout(5_000) { started.await() } }
        assertTrue(rig.journal.list().isEmpty())
        gate.complete(Unit)
        rig.awaitRecords(1)
        assertTrue(rig.journal.list().isEmpty())
    }

    @Test
    fun aTriggerThatFiresForAnUnreadableFileLeavesANotStartedRecord() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        File(temporary.root, "macros/deposit.yaml").writeText("dalkak: 1\nid: deposit\nname: [broken\n")
        rig.pipeline.submit(rig.request())
        rig.awaitRecords(1)
        val record = rig.summaries().single()
        assertEquals(RunKind.NOT_STARTED, record.kind)
        assertEquals(RunStatus.FAILED, record.status)
        assertEquals("not started: NOT_PARSEABLE", record.failureReason)
        assertEquals("power.connected", record.triggerType)
        // The version the trigger was registered with is kept.
        assertEquals("2.0.0", record.macroVersion)
        assertTrue(rig.journal.list().isEmpty())
        assertEquals(1, rig.store.listUnreviewedFailures(setOf("deposit"), emptySet()).size)
    }

    @Test
    fun aTriggerForAFileThatFailsValidationAndAMissingFileAreRecordedToo() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        val file = File(temporary.root, "macros/deposit.yaml")
        file.writeText(macroYaml.replace("notify: { title: t, text: x }", "no.such.action: {}"))
        rig.pipeline.submit(rig.request())
        rig.awaitRecords(1)
        assertEquals("not started: INVALID", rig.summaries().single().failureReason)

        file.delete()
        rig.pipeline.submit(rig.request())
        rig.awaitRecords(2)
        val kinds = rig.summaries().map { it.failureReason }
        assertTrue(kinds.toString(), "not started: null" in kinds)
        assertTrue(rig.summaries().all { it.kind == RunKind.NOT_STARTED })
    }

    @Test
    fun theQueueRunsOneAtATimeInOrderAndDropsBeyondTheLimitWithARecord() {
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val running = AtomicInteger()
        val maxRunning = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val rig = Rig(maxPending = 3, handler = { _, params ->
            val now = running.incrementAndGet()
            maxRunning.updateAndGet { maxOf(it, now) }
            order += params.getValue("title") as String
            gate.await()
            running.decrementAndGet()
            emptyMap()
        })
        rig.macros.save(macroYaml.replace("title: t", "title: '{{trigger.n}}'"))
        fun fire(n: Int) = rig.pipeline.submit(
            RunRequest("deposit", RunContext(TriggerEvent("intent.received", mapOf("n" to "run-$n"))), null, "2.0.0"),
        )
        val results = (1..5).map { fire(it) }
        assertEquals(listOf(true, true, true, false, false), results.map { it.accepted })
        // The two that did not fit were recorded at once, as dropped.
        runBlocking { results.forEach { it.recorded.join() } }
        rig.awaitRecords(2)
        val dropped = rig.summaries().filter { it.kind == RunKind.DROPPED }
        assertEquals(2, dropped.size)
        assertTrue(dropped.all { it.failureReason == "queue full at 3" && it.status == RunStatus.FAILED && it.triggerType == "intent.received" })
        gate.complete(Unit)
        rig.awaitRecords(5)
        assertEquals(1, maxRunning.get())
        assertEquals(3, order.size)
        assertEquals(3, rig.summaries().count { it.kind == RunKind.NORMAL })
        // Room is free again once the queue has drained.
        assertTrue(fire(6).accepted)
    }

    @Test
    fun differentMacrosHaveSeparateQueues() {
        val gate = CompletableDeferred<Unit>()
        val rig = Rig(maxPending = 1, handler = { _, _ -> gate.await(); emptyMap() })
        rig.macros.save(macroYaml)
        rig.macros.save(macroYaml.replace("id: deposit", "id: other"))
        assertTrue(rig.pipeline.submit(rig.request(id = "deposit")).accepted)
        assertTrue(rig.pipeline.submit(rig.request(id = "other")).accepted)
        assertFalse(rig.pipeline.submit(rig.request(id = "deposit")).accepted)
        gate.complete(Unit)
    }

    @Test
    fun manualAndTriggerRunsOfOneMacroShareTheQueueAndTheRecords() {
        val gate = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val maxRunning = AtomicInteger()
        val rig = Rig(handler = { _, _ ->
            maxRunning.updateAndGet { maxOf(it, running.incrementAndGet()) }
            gate.await()
            running.decrementAndGet()
            emptyMap()
        })
        rig.macros.save(macroYaml)
        val stored = rig.macros.load("deposit")!!
        rig.pipeline.submit(RunRequest("deposit", RunContext(TriggerEvent("manual")), stored, "2.0.0"))
        rig.pipeline.submit(rig.request(trigger = "time.every"))
        gate.complete(Unit)
        rig.awaitRecords(2)
        assertEquals(1, maxRunning.get())
        assertEquals(setOf("manual", "time.every"), rig.summaries().map { it.triggerType }.toSet())
    }

    @Test
    fun systemRecordsCanBeWrittenForMissedRunsAndAreFoundByTheDailyCheck() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        runBlocking { rig.pipeline.recordSystem("deposit", "2.0.0", "time.at", RunKind.MISSED, "missed") }
        val missed = rig.summaries().single()
        assertEquals(RunKind.MISSED, missed.kind)
        assertEquals("time.at", missed.triggerType)
        val since = Instant.now().minusSeconds(24 * 3600)
        assertEquals(listOf(missed.id), rig.runs.listSystemIssuesSince("deposit", since).map { it.id })
        assertTrue(rig.runs.listSystemIssuesSince("deposit", Instant.now().plusSeconds(60)).isEmpty())
    }

    @Test
    fun forgettingAMacroClearsItsJournalAndItsQueue() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val executed = AtomicInteger()
        val rig = Rig(handler = { _, _ -> executed.incrementAndGet(); started.complete(Unit); gate.await(); emptyMap() })
        rig.macros.save(macroYaml)
        // One run in progress and two waiting behind it.
        val submissions = (1..3).map { rig.pipeline.submit(rig.request()) }
        runBlocking { submissions.forEach { it.recorded.join() }; withTimeout(5_000) { started.await() } }
        assertEquals(3, rig.journal.list().size)
        rig.pipeline.forget("deposit")
        // The waiting ones lose their entries; the run whose action has started keeps its entry until its result is settled.
        assertEquals(listOf(RunJournal.Stage.RUNNING), rig.journal.list().map { it.stage })
        gate.complete(Unit)
        // The one in progress ends without a record; the waiting ones never run.
        runBlocking { withTimeout(5_000) { while (rig.pipeline.activeRuns() > 0) delay(10) } }
        assertEquals(1, executed.get())
        assertTrue(rig.summaries().isEmpty())
        assertTrue(rig.journal.list().isEmpty())
    }

    // ---- M3a second review ----

    private fun recordCount(rig: Rig, id: String) =
        File(rig.runs.let { temporary.root }, "runs/deposit").listFiles()
            .orEmpty().count { it.name.endsWith("-$id.json") }

    @Test
    fun aFiringThatAlreadyHasARecordIsNotRunAndItsJournalEntryGoes() {
        val ran = AtomicInteger()
        val rig = Rig(handler = { _, _ -> ran.incrementAndGet(); emptyMap() })
        rig.macros.save(macroYaml)
        assertTrue(runBlocking { rig.pipeline.recordSystem("deposit", "2.0.0", "time.at", RunKind.NOT_STARTED, "not started", "firing-1") })
        val submission = rig.pipeline.submit(
            RunRequest("deposit", RunContext(TriggerEvent("time.at"), runId = "firing-1"), null, "2.0.0"),
        )
        runBlocking { submission.recorded.join() }
        rig.waitIdle()
        assertEquals(0, ran.get())
        assertEquals(1, recordCount(rig, "firing-1"))
        assertEquals(RunKind.NOT_STARTED, rig.summaries().single().kind)
        assertTrue(rig.journal.list().isEmpty())
        assertEquals(rig.acquired.get(), rig.released.get())
    }

    @Test
    fun aResultForAFiringThatGotARecordMeanwhileIsDroppedAndNeverMakesASecondFile() {
        lateinit var rig: Rig
        rig = Rig(handler = { _, _ ->
            // While the action runs, something else records the same firing.
            rig.runs.saveIfAbsent(
                app.dalkak.engine.run.RunRecord("firing-2", "deposit", "2.0.0", "time.at", Instant.now(), Instant.now(), RunStatus.FAILED, emptyList(), false, "x"),
                null, RunKind.NOT_STARTED,
            )
            emptyMap()
        })
        rig.macros.save(macroYaml)
        runBlocking {
            rig.pipeline.submit(RunRequest("deposit", RunContext(TriggerEvent("time.at"), runId = "firing-2"), null, "2.0.0")).recorded.join()
        }
        rig.waitIdle()
        assertEquals(1, recordCount(rig, "firing-2"))
        assertEquals(RunKind.NOT_STARTED, rig.summaries().single().kind)
        assertTrue(rig.journal.list().isEmpty())
    }

    @Test
    fun twoThreadsRecordingTheSameFiringMakeOneFile() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        repeat(100) { n ->
            val id = "race-$n"
            val results = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
            val start = java.util.concurrent.CountDownLatch(1)
            val threads = (1..2).map {
                Thread {
                    start.await()
                    results += runBlocking { rig.pipeline.recordSystem("deposit", "2.0.0", "time.at", RunKind.NOT_STARTED, "m", id) }
                }.also(Thread::start)
            }
            start.countDown()
            threads.forEach(Thread::join)
            assertEquals(listOf(true, true), results)
            assertEquals(id, 1, recordCount(rig, id))
        }
    }

    @Test
    fun aRetiredConsumerLeavesTheMapWhenItEnds() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val rig = Rig(handler = { _, _ -> started.complete(Unit); gate.await(); emptyMap() })
        rig.macros.save(macroYaml)
        rig.pipeline.submit(rig.request())
        runBlocking { withTimeout(5_000) { started.await() } }
        rig.pipeline.forget("deposit")
        assertEquals(1, rig.pipeline.retiredCount())
        gate.complete(Unit)
        rig.waitIdle()
        runBlocking { withTimeout(5_000) { while (rig.pipeline.retiredCount() != 0) delay(10) } }
    }

    @Test
    fun submittingAndForgettingAtTheSameTimeKeepsTheWakeLockPaired() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        repeat(300) {
            val start = java.util.concurrent.CountDownLatch(1)
            val a = Thread { start.await(); rig.pipeline.submit(rig.request()) }.also(Thread::start)
            val b = Thread { start.await(); rig.pipeline.forget("deposit") }.also(Thread::start)
            start.countDown()
            a.join(); b.join()
        }
        rig.waitIdle()
        assertEquals(rig.acquired.get(), rig.released.get())
    }

    // ---- M3a third review ----

    @Test
    fun aRequestTheConsumerAlreadyHoldsIsDroppedByTheDeletionAndNeverRunsAgainstTheNewMacro() {
        val executed = AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        val rig = Rig(
            handler = { _, _ -> executed.incrementAndGet(); emptyMap() },
            journalHook = { entry -> if (entry.stage == RunJournal.Stage.QUEUED) release.await() },
        )
        rig.macros.save(macroYaml)
        // The consumer takes the request out of the queue and waits for its "queued" entry, which is held back.
        rig.pipeline.submit(rig.request())
        Thread.sleep(200)
        // The macro is deleted and made again under the same id, while the request is held.
        rig.macros.delete("deposit")
        rig.pipeline.forget("deposit")
        rig.macros.save(macroYaml.replace("version: 2.0.0", "version: 3.0.0"))
        release.countDown()
        rig.waitIdle()
        assertEquals(0, executed.get())
        assertTrue(rig.summaries().isEmpty())
        assertTrue(rig.journal.list().isEmpty())
        assertEquals(rig.acquired.get(), rig.released.get())
    }

    @Test
    fun aRunWhoseActionStartedKeepsItsJournalEntryThroughTheDeletionUntilItsResultIsSettled() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val rig = Rig(handler = { _, _ -> started.complete(Unit); gate.await(); emptyMap() })
        rig.macros.save(macroYaml)
        runBlocking { rig.pipeline.submit(rig.request()).recorded.join(); withTimeout(5_000) { started.await() } }
        rig.macros.delete("deposit")
        rig.pipeline.forget("deposit")
        assertEquals(listOf(RunJournal.Stage.RUNNING), rig.journal.list().map { it.stage })
        gate.complete(Unit)
        rig.waitIdle()
        assertTrue(rig.journal.list().isEmpty())
        assertTrue(rig.summaries().isEmpty())
    }

    @Test
    fun aFiringWhoseRecordFolderCannotBeListedDoesNotRunAndKeepsItsJournalEntry() {
        val ran = AtomicInteger()
        lateinit var flaky: FlakyRunStore
        val rig = Rig(handler = { _, _ -> ran.incrementAndGet(); emptyMap() }, runsWrap = { FlakyRunStore(it).also { s -> flaky = s } })
        rig.macros.save(macroYaml)
        flaky.failHas = true
        runBlocking {
            rig.pipeline.submit(RunRequest("deposit", RunContext(TriggerEvent("time.at"), runId = "firing-9"), null, "2.0.0")).recorded.join()
        }
        rig.waitIdle()
        assertEquals(0, ran.get())
        assertEquals(listOf("firing-9"), rig.journal.list().map { it.runId })
        assertTrue(rig.summaries().isEmpty())
        assertEquals(rig.acquired.get(), rig.released.get())
    }
}
