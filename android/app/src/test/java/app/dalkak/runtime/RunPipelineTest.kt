package app.dalkak.runtime

import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.store.JsonRunStore
import app.dalkak.store.MacroStore
import app.dalkak.store.RunKind
import app.dalkak.triggers.Firing
import app.dalkak.triggers.FiringLedger
import app.dalkak.triggers.LedgerJson
import app.dalkak.triggers.LedgerState
import app.dalkak.triggers.Outcome
import app.dalkak.triggers.Stage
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The life of an accepted firing: queue, RUNNING before the action, DONE, the record, out of the ledger. */
class RunPipelineTest {
    @get:Rule val temporary = TemporaryFolder()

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
        val ledgerFile: MemoryLedgerFile = MemoryLedgerFile(),
        /** Runs when the consumer reads the macro, after the firing is QUEUED and before RUNNING. */
        val onLoad: () -> Unit = {},
        /** Runs when the macro file is to be deleted (it can hold the deletion there, or fail it). */
        val onDelete: () -> Unit = {},
        /** Removes the macro's waiting requests of the delivery queue. */
        val deleteQueued: (String) -> Unit = {},
        val onRecordSaved: (RunRecord, RunKind, String?) -> Unit = { _, _, _ -> },
        /** Removes what the widget and the tile hold about the macro. */
        val forgetLaunchers: (String) -> Unit = {},
        val marketDenied: (String) -> Boolean = { false },
        val marketMacro: (String) -> Boolean = { false },
    ) {
        val macros = MacroStore(File(dir, "macros"))
        private val source = object : app.dalkak.store.MacroSource by macros {
            override fun loadResult(id: String): app.dalkak.store.LoadResult {
                onLoad()
                return macros.loadResult(id)
            }

            override fun delete(id: String): Boolean {
                onDelete()
                return macros.delete(id)
            }
        }
        val store = JsonRunStore(File(dir, "runs"))
        val runs = FlakyRunStore(store)
        val ledger = FiringLedger(ledgerFile).also { it.load() }
        val recorded = AtomicInteger()
        val acquired = AtomicInteger()
        val released = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pipeline = RunPipeline(
            scope = scope, macros = source, runs = runs, ledger = ledger,
            executorFor = { lookup -> beforeExecute(); Executor(handler, macroLookup = lookup) },
            messages = TestMessages, hashOf = { "hash-of-${it.length}" }, maxPending = maxPending,
            onRecorded = { _, _ -> recorded.incrementAndGet() },
            onRecordSaved = onRecordSaved, deleteQueued = deleteQueued, forgetLaunchers = forgetLaunchers, marketDenied = marketDenied, marketMacro = marketMacro,
            wake = object : WakePort {
                override fun acquire() { acquired.incrementAndGet() }
                override fun release() { released.incrementAndGet() }
            },
            retryPause = { delay(20) },
        )

        /** What the trigger runtime does before submitting: the firing is accepted (ARRIVED). */
        fun accept(id: String = java.util.UUID.randomUUID().toString(), macroId: String = "deposit", trigger: String = "power.connected"): String {
            val generation = ledger.current()!!.generation(macroId)
            ledger.transact({ it.accept(Firing(id, macroId, generation, "2.0.0", trigger, null, Stage.ARRIVED, 1_000L, pipeline.session))!! to Unit })
            return id
        }

        fun request(trigger: String = "power.connected", id: String = "deposit", firing: String = accept(macroId = id, trigger = trigger)) =
            RunRequest(id, RunContext(TriggerEvent(trigger), runId = firing), null, "2.0.0")

        fun awaitRecords(count: Int) = runBlocking {
            withTimeout(5_000) { while (recorded.get() < count) delay(10) }
        }

        fun waitUntil(what: String, condition: () -> Boolean) = runBlocking {
            try {
                withTimeout(5_000) { while (!condition()) delay(10) }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("timed out waiting for $what")
            }
        }

        fun waitIdle() = waitUntil("no runs") { pipeline.activeRuns() == 0 }

        fun summaries(id: String = "deposit") = runs.history(id, 0, 50).records

        fun firings() = ledger.current()!!.firings
    }

    /** A ledger a process that died left behind, with [firing] in it. */
    private fun leftBehind(firing: Firing) = MemoryLedgerFile(LedgerJson.encode(LedgerState(firings = mapOf(firing.id to firing))))

    private fun dead(id: String, stage: Stage, outcome: Outcome? = null, macroId: String = "deposit") =
        Firing(id, macroId, 0, "2.0.0", "time.at", null, stage, Instant.parse("2026-11-27T01:00:00Z").toEpochMilli(), "dead", outcome = outcome)

    @Test
    fun theMacrosIdTravelsWithTheRunToTheActionHandler() {
        // The HTTP handler reads it to hold a macro that came from the market to the stricter rules.
        val seen = java.util.concurrent.atomic.AtomicReference<String?>()
        val rig = Rig(handler = ActionHandler { _, _ ->
            seen.set(kotlinx.coroutines.currentCoroutineContext()[app.dalkak.actions.RunningMacro]?.id)
            emptyMap()
        })
        rig.macros.save(macroYaml)
        assertTrue(rig.pipeline.submit(rig.request()).accepted)
        rig.awaitRecords(1)
        assertEquals("deposit", seen.get())
    }

    @Test
    fun aRealRunOfADeniedMarketMacroDoesNotStartButADryRunDoes() {
        val ran = AtomicInteger()
        val rig = Rig(handler = ActionHandler { _, _ -> ran.incrementAndGet(); emptyMap() }, marketDenied = { it == "deposit" })
        rig.macros.save(macroYaml)
        assertTrue(rig.pipeline.submit(rig.request()).accepted)
        rig.awaitRecords(1)
        assertEquals(0, ran.get())
        assertEquals(listOf(RunKind.NOT_STARTED), rig.summaries().map { it.kind })
        assertTrue(rig.firings().isEmpty())
        // A dry run changes nothing and is allowed.
        val dry = RunRequest("deposit", RunContext(TriggerEvent("manual"), dryRun = true), null, "2.0.0")
        assertTrue(rig.pipeline.submit(dry).accepted)
        rig.awaitRecords(2)
    }

    private val callerYaml = """
        dalkak: 1
        id: parent
        name: Parent
        version: 1.0.0
        when: [{ manual: {} }]
        do:
          - call: { macro: deposit }
    """.trimIndent()

    @Test
    fun aCallDoesNotFindAMarketMacroThatMayNotRun() {
        // A macro of the user's own that calls one the market blocked (or whose install waits): the called one does not run,
        // or it would run with the caller's rules instead of the stricter ones of a market macro.
        val ran = AtomicInteger()
        val denied = Rig(handler = ActionHandler { _, _ -> ran.incrementAndGet(); emptyMap() }, marketDenied = { it == "deposit" })
        denied.macros.save(macroYaml)
        denied.macros.save(callerYaml)
        assertTrue(denied.pipeline.submit(denied.request(trigger = "manual", id = "parent")).accepted)
        denied.awaitRecords(1)
        assertEquals(0, ran.get())
        assertEquals(RunStatus.FAILED, denied.summaries("parent").single().status)

        // The same call of a macro that may run goes through.
        val allowed = Rig(handler = ActionHandler { _, _ -> ran.incrementAndGet(); emptyMap() }, dir = temporary.newFolder())
        allowed.macros.save(macroYaml)
        allowed.macros.save(callerYaml)
        assertTrue(allowed.pipeline.submit(allowed.request(trigger = "manual", id = "parent")).accepted)
        allowed.awaitRecords(1)
        assertEquals(1, ran.get())
        assertEquals(RunStatus.SUCCESS, allowed.summaries("parent").single().status)
    }

    @Test
    fun aCallDoesNotFindAMarketMacroEvenWhenItMayRunAndADryRunDoesNotEither() {
        // A macro of the user's own calling one that came from the market: it would run with the caller's HTTP rules.
        val ran = AtomicInteger()
        val rig = Rig(handler = ActionHandler { _, _ -> ran.incrementAndGet(); emptyMap() }, marketMacro = { it == "deposit" })
        rig.macros.save(macroYaml)
        rig.macros.save(callerYaml)
        assertTrue(rig.pipeline.submit(rig.request(trigger = "manual", id = "parent")).accepted)
        rig.awaitRecords(1)
        assertEquals(0, ran.get())
        assertEquals(RunStatus.FAILED, rig.summaries("parent").single().status)
        // The same in a dry run.
        val dry = RunRequest("parent", RunContext(TriggerEvent("manual"), dryRun = true), null, "1.0.0")
        assertTrue(rig.pipeline.submit(dry).accepted)
        rig.awaitRecords(2)
        assertEquals(0, ran.get())
        assertEquals(listOf(RunStatus.FAILED, RunStatus.FAILED), rig.summaries("parent").map { it.status })
        // The market macro itself still runs by its own trigger (the check is for what a call finds).
        assertTrue(rig.pipeline.submit(rig.request()).accepted)
        rig.awaitRecords(3)
        assertEquals(1, ran.get())
    }

    @Test
    fun aTriggerRunIsRecordedWithItsTriggerAndLeavesTheLedgerEmpty() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        assertTrue(rig.pipeline.submit(rig.request()).accepted)
        rig.awaitRecords(1)
        val only = rig.summaries().single()
        assertEquals(RunStatus.SUCCESS, only.status)
        assertEquals("power.connected", only.triggerType)
        assertEquals(RunKind.NORMAL, only.kind)
        assertEquals("2.0.0", only.macroVersion)
        rig.waitUntil("firing out of the ledger") { rig.firings().isEmpty() }
    }

    @Test
    fun theLedgerSaysRunningOnDiskBeforeTheActionStarts() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        lateinit var rig: Rig
        var onDiskWhenStarted: Stage? = null
        rig = Rig(handler = { _, _ ->
            onDiskWhenStarted = LedgerJson.decode(rig.ledgerFile.text!!).firings.values.single().stage
            started.complete(Unit); gate.await(); emptyMap()
        })
        rig.macros.save(macroYaml)
        rig.pipeline.submit(rig.request())
        runBlocking { withTimeout(5_000) { started.await() } }
        assertEquals(Stage.RUNNING, onDiskWhenStarted)
        assertEquals("hash-of-${macroYaml.length}", rig.firings().values.single().yamlHash)
        assertTrue(rig.summaries().isEmpty())
        gate.complete(Unit)
        rig.awaitRecords(1)
        rig.waitUntil("firing out of the ledger") { rig.firings().isEmpty() }
    }

    @Test
    fun aRunThatDiedInTheMiddleIsFinishedAsInterruptedAtTheNextStart() {
        val rig = Rig(ledgerFile = leftBehind(dead("run-1", Stage.RUNNING)))
        rig.macros.save(macroYaml)
        rig.pipeline.recover(setOf("deposit"))
        val record = rig.summaries().single()
        assertEquals(RunKind.INTERRUPTED, record.kind)
        assertEquals(RunStatus.FAILED, record.status)
        assertEquals("time.at", record.triggerType)
        assertEquals("2.0.0", record.macroVersion)
        assertEquals("interrupted while running", record.failureReason)
        assertEquals(Instant.parse("2026-11-27T01:00:00Z"), record.startedAt)
        assertTrue(rig.firings().isEmpty())
        assertEquals(listOf(record.id), rig.store.listUnreviewedFailures(setOf("deposit"), emptySet()).map { it.id })
        // The next start has nothing left to do.
        rig.pipeline.recover(setOf("deposit"))
        assertEquals(1, rig.summaries().size)
    }

    @Test
    fun aFiringThatOnlyArrivedOrWasQueuedDidNotStartAndSaysSo() {
        val rig = Rig(ledgerFile = MemoryLedgerFile(LedgerJson.encode(LedgerState(firings = listOf(dead("a", Stage.ARRIVED), dead("q", Stage.QUEUED)).associateBy { it.id }))))
        rig.macros.save(macroYaml)
        rig.pipeline.recover(setOf("deposit"))
        val records = rig.summaries().associateBy { it.id }
        assertEquals(RunKind.NOT_STARTED, records.getValue("a").kind)
        assertEquals("arrived only", records.getValue("a").failureReason)
        assertEquals(RunKind.NOT_STARTED, records.getValue("q").kind)
        assertEquals("interrupted before start", records.getValue("q").failureReason)
    }

    @Test
    fun aRunWhoseRecordWasSavedButNotYetLeftTheLedgerIsLeftAlone() {
        val outcome = Outcome(RunKind.NORMAL, RunStatus.SUCCESS, 1L, 2L, null)
        val rig = Rig(ledgerFile = leftBehind(dead("done-1", Stage.DONE, outcome)))
        rig.runs.saveIfAbsent(RunRecord("done-1", "deposit", "2.0.0", "time.at", Instant.ofEpochMilli(1), Instant.ofEpochMilli(2), RunStatus.SUCCESS, emptyList(), false), null, RunKind.NORMAL)
        rig.macros.save(macroYaml)
        rig.pipeline.recover(setOf("deposit"))
        val after = rig.summaries().single()
        assertEquals(RunKind.NORMAL, after.kind)
        assertEquals(null, after.failureReason)
        assertTrue(rig.firings().isEmpty())
    }

    @Test
    fun aRunThatEndedBeforeItsRecordWasSavedGetsItsRecordFromTheLedger() {
        val outcome = Outcome(RunKind.NORMAL, RunStatus.FAILED, 1_000L, 2_000L, "server said 500")
        val rig = Rig(ledgerFile = leftBehind(dead("done-2", Stage.DONE, outcome)))
        rig.macros.save(macroYaml)
        rig.pipeline.recover(setOf("deposit"))
        val record = rig.summaries().single()
        assertEquals(RunKind.NORMAL, record.kind)
        assertEquals(RunStatus.FAILED, record.status)
        assertEquals("server said 500 (no steps)", record.failureReason)
        assertEquals(Instant.ofEpochMilli(2_000L), record.endedAt)
        assertTrue(rig.firings().isEmpty())
    }

    @Test
    fun aDeletedMacrosFiringLeavesWithoutARecord() {
        val rig = Rig(ledgerFile = leftBehind(dead("run-9", Stage.RUNNING, macroId = "gone")))
        rig.pipeline.recover(setOf("deposit"))
        assertTrue(rig.firings().isEmpty())
        assertTrue(rig.summaries("gone").isEmpty())
    }

    @Test
    fun anUnknownMacroInventorySettlesNothing() {
        val rig = Rig(ledgerFile = leftBehind(dead("run-9", Stage.RUNNING)))
        // With the inventory unknown the trigger runtime does not call recover at all; here it is asked with the macro absent.
        rig.pipeline.recover(emptySet())
        assertTrue(rig.summaries().isEmpty())
    }

    @Test
    fun dryRunsAreNotInTheLedger() {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        // A dry run does not call the action handlers, so the run is held where the engine is about to start.
        val rig = Rig(beforeExecute = { started.complete(Unit); runBlocking { gate.await() } })
        rig.macros.save(macroYaml)
        val stored = rig.macros.load("deposit")!!
        rig.pipeline.submit(RunRequest("deposit", RunContext(TriggerEvent("manual"), dryRun = true), stored, "2.0.0"))
        runBlocking { withTimeout(5_000) { started.await() } }
        assertTrue(rig.firings().isEmpty())
        assertEquals(0, rig.ledgerFile.writes.get())
        gate.complete(Unit)
        rig.awaitRecords(1)
        assertTrue(rig.summaries().single().dryRun)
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
        assertEquals("not started: NOT_PARSEABLE", record.failureReason)
        assertEquals("power.connected", record.triggerType)
        // The version the trigger was registered with is kept.
        assertEquals("2.0.0", record.macroVersion)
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
        // A missing file: the record would be for a macro that is not there (deleted), so there is none.
        file.delete()
        rig.pipeline.submit(rig.request())
        rig.waitIdle()
        rig.waitUntil("firing out of the ledger") { rig.firings().isEmpty() }
        assertEquals(1, rig.summaries().size)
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
            RunRequest("deposit", RunContext(TriggerEvent("intent.received", mapOf("n" to "run-$n")), runId = rig.accept(trigger = "intent.received")), null, "2.0.0"),
        )
        val results = (1..5).map { fire(it) }
        assertEquals(listOf(true, true, true, false, false), results.map { it.accepted })
        runBlocking { results.forEach { it.recorded.join() } }
        rig.awaitRecords(2)
        val dropped = rig.summaries().filter { it.kind == RunKind.DROPPED }
        assertEquals(2, dropped.size)
        assertTrue(dropped.all { it.failureReason == "queue full at 3" && it.status == RunStatus.FAILED && it.triggerType == "intent.received" })
        gate.complete(Unit)
        rig.awaitRecords(5)
        assertEquals(1, maxRunning.get())
        assertEquals(listOf("run-1", "run-2", "run-3"), order.toList())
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
        rig.pipeline.submit(RunRequest("deposit", RunContext(TriggerEvent("manual"), runId = rig.accept(trigger = "manual")), stored, "2.0.0"))
        rig.pipeline.submit(rig.request(trigger = "time.every"))
        gate.complete(Unit)
        rig.awaitRecords(2)
        assertEquals(1, maxRunning.get())
        assertEquals(setOf("manual", "time.every"), rig.summaries().map { it.triggerType }.toSet())
    }

    @Test
    fun aMissedFiringIsRecordedAndFoundByTheDailyCheck() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        val now = System.currentTimeMillis()
        rig.ledger.transact({
            it.accept(Firing("missed-1", "deposit", 0, "2.0.0", "time.at", "rev", Stage.DONE, now, rig.pipeline.session,
                outcome = Outcome(RunKind.MISSED, RunStatus.FAILED, now, now, "missed")))!! to Unit
        })
        runBlocking { rig.pipeline.settleDone("missed-1").join() }
        val missed = rig.summaries().single()
        assertEquals(RunKind.MISSED, missed.kind)
        assertEquals("missed", missed.failureReason)
        val since = Instant.now().minusSeconds(24 * 3600)
        assertEquals(listOf(missed.id), rig.runs.listSystemIssuesSince("deposit", since).map { it.id })
        assertTrue(rig.firings().isEmpty())
    }

    @Test
    fun deletingAMacroClearsItsFiringsAndItsQueue() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val executed = AtomicInteger()
        val rig = Rig(handler = { _, _ -> executed.incrementAndGet(); started.complete(Unit); gate.await(); emptyMap() })
        rig.macros.save(macroYaml)
        // One run in progress and two waiting behind it.
        val submissions = (1..3).map { rig.pipeline.submit(rig.request()) }
        runBlocking { submissions.forEach { it.recorded.join() }; withTimeout(5_000) { started.await() } }
        assertEquals(3, rig.firings().size)
        rig.pipeline.deleteMacro("deposit")
        // The waiting ones are gone; the running one stays (orphaned) until it ends.
        assertEquals(listOf(Stage.RUNNING), rig.firings().values.map { it.stage })
        assertTrue(rig.firings().values.single().orphaned)
        gate.complete(Unit)
        rig.waitIdle()
        rig.waitUntil("orphan out of the ledger") { rig.firings().isEmpty() }
        assertEquals(1, executed.get())
        assertTrue(rig.summaries().isEmpty())
        assertFalse(File(temporary.root, "runs/deposit").exists())
        assertEquals(rig.acquired.get(), rig.released.get())
    }

    @Test
    fun aFiringThatIsDoneAlreadyIsNotRunAgain() {
        val ran = AtomicInteger()
        val rig = Rig(handler = { _, _ -> ran.incrementAndGet(); emptyMap() })
        rig.macros.save(macroYaml)
        val id = rig.accept()
        runBlocking { rig.pipeline.finishWith(id, RunKind.NOT_STARTED, "not started").join() }
        // The same id submitted again (a repeat that slipped through): it is not QUEUED again, so it never runs.
        runBlocking { rig.pipeline.submit(RunRequest("deposit", RunContext(TriggerEvent("time.at"), runId = id), null, "2.0.0")).recorded.join() }
        rig.waitIdle()
        assertEquals(0, ran.get())
        assertEquals(listOf(RunKind.NOT_STARTED), rig.summaries().map { it.kind })
        assertEquals(rig.acquired.get(), rig.released.get())
    }

    @Test
    fun aResultForAFiringThatGotARecordMeanwhileIsDroppedAndNeverMakesASecondFile() {
        lateinit var rig: Rig
        val id = "firing-2"
        rig = Rig(handler = { _, _ ->
            // While the action runs, something else records the same firing: saveIfAbsent is the last line.
            rig.runs.saveIfAbsent(RunRecord(id, "deposit", "2.0.0", "time.at", Instant.now(), Instant.now(), RunStatus.FAILED, emptyList(), false, "x"), null, RunKind.NOT_STARTED)
            emptyMap()
        })
        rig.macros.save(macroYaml)
        rig.pipeline.submit(rig.request(firing = rig.accept(id)))
        rig.waitIdle()
        rig.waitUntil("firing out of the ledger") { rig.firings().isEmpty() }
        assertEquals(1, File(temporary.root, "runs/deposit").listFiles()!!.count { it.name.endsWith("-$id.json") })
        assertEquals(RunKind.NOT_STARTED, rig.summaries().single().kind)
    }

    @Test
    fun twoThreadsFinishingTheSameFiringMakeOneFile() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        repeat(100) { n ->
            val id = rig.accept("race-$n")
            val start = java.util.concurrent.CountDownLatch(1)
            val threads = (1..2).map {
                Thread {
                    start.await()
                    runBlocking { rig.pipeline.finishWith(id, RunKind.NOT_STARTED, "m").join() }
                }.also(Thread::start)
            }
            start.countDown()
            threads.forEach(Thread::join)
            assertEquals(id, 1, File(temporary.root, "runs/deposit").listFiles()!!.count { it.name.endsWith("-$id.json") })
        }
        assertTrue(rig.firings().isEmpty())
    }

    @Test
    fun aRetiredConsumerLeavesTheMapWhenItEnds() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val rig = Rig(handler = { _, _ -> started.complete(Unit); gate.await(); emptyMap() })
        rig.macros.save(macroYaml)
        rig.pipeline.submit(rig.request())
        runBlocking { withTimeout(5_000) { started.await() } }
        rig.pipeline.deleteMacro("deposit")
        assertEquals(1, rig.pipeline.retiredCount())
        gate.complete(Unit)
        rig.waitIdle()
        rig.waitUntil("retired gone") { rig.pipeline.retiredCount() == 0 }
    }

    @Test
    fun submittingAndDeletingAtTheSameTimeKeepsTheWakeLockPaired() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        repeat(300) {
            val start = java.util.concurrent.CountDownLatch(1)
            val a = Thread { start.await(); rig.pipeline.submit(rig.request()) }.also(Thread::start)
            val b = Thread { start.await(); rig.pipeline.deleteMacro("deposit") }.also(Thread::start)
            start.countDown()
            a.join(); b.join()
        }
        rig.waitIdle()
        assertEquals(rig.acquired.get(), rig.released.get())
    }

    @Test
    fun aRequestTheConsumerAlreadyHoldsIsDroppedByTheDeletionAndNeverRunsAgainstTheNewMacro() {
        val executed = AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        val holding = java.util.concurrent.CountDownLatch(1)
        val rig = Rig(handler = { _, _ -> executed.incrementAndGet(); emptyMap() }, onLoad = { holding.countDown(); release.await() })
        rig.macros.save(macroYaml)
        // The consumer has the request (QUEUED) and is reading the macro; meanwhile it is deleted and made again under the same id.
        rig.pipeline.submit(rig.request())
        assertTrue(holding.await(5, java.util.concurrent.TimeUnit.SECONDS))
        rig.pipeline.deleteMacro("deposit")
        rig.macros.save(macroYaml.replace("version: 2.0.0", "version: 3.0.0"))
        release.countDown()
        rig.waitIdle()
        rig.waitUntil("ledger empty") { rig.firings().isEmpty() }
        assertEquals(0, executed.get())
        assertTrue(rig.summaries().isEmpty())
        assertEquals(rig.acquired.get(), rig.released.get())
    }

    @Test
    fun aSaveThatIsTriedAgainAfterTheDeletionMakesNoRecord() {
        val rig = Rig()
        rig.macros.save(macroYaml)
        rig.runs.failNextSaves.set(1_000)
        rig.pipeline.submit(rig.request())
        // The run ended and its outcome is in the ledger; the record keeps failing and is retried.
        rig.waitUntil("outcome in the ledger") { rig.firings().values.singleOrNull()?.stage == Stage.DONE }
        rig.pipeline.deleteMacro("deposit")
        rig.runs.failNextSaves.set(0)
        Thread.sleep(200)
        assertTrue(rig.firings().isEmpty())
        assertFalse(File(temporary.root, "runs/deposit").exists())
    }

    @Test
    fun aStepThatFailsIsTriedAgainUntilItWorksAndTheActionRunsOnce() {
        val ran = AtomicInteger()
        val rig = Rig(handler = { _, _ -> ran.incrementAndGet(); emptyMap() })
        rig.macros.save(macroYaml)
        // The outcome write fails twice, then the record three times.
        val doneFailures = AtomicInteger(2)
        rig.runs.failNextSaves.set(3)
        rig.ledgerFile.failWriteWhen = { "\"stage\":\"DONE\"" in it && doneFailures.getAndDecrement() > 0 }
        rig.pipeline.submit(rig.request())
        rig.awaitRecords(1)
        rig.waitUntil("firing out of the ledger") { rig.firings().isEmpty() }
        assertEquals(1, ran.get())
        assertEquals(listOf(RunKind.NORMAL), rig.summaries().map { it.kind })
    }

    @Test
    fun aRunThatComesWhileADeletionHasBegunNeverRunsEvenWhileTheFileCannotGoYet() {
        val failing = java.util.concurrent.atomic.AtomicBoolean(true)
        val ran = AtomicInteger()
        val rig = Rig(handler = { _, _ -> ran.incrementAndGet(); emptyMap() }, onDelete = { if (failing.get()) throw java.io.IOException("the file cannot go") })
        rig.macros.save(macroYaml)
        val request = rig.request()
        assertTrue(runCatching { rig.pipeline.deleteMacro("deposit") }.exceptionOrNull() is RunPipeline.DeletionPending)
        // Deleted for good although the file is still there; it is tried again.
        assertTrue(File(temporary.root, "macros/deposit.yaml").exists())
        assertTrue("deposit" in rig.ledger.current()!!.deleting)
        rig.pipeline.submit(request)
        rig.waitIdle()
        assertEquals(0, ran.get())
        failing.set(false)
        rig.waitUntil("deletion ended") { rig.ledger.current()!!.deleting.isEmpty() }
        assertFalse(File(temporary.root, "macros/deposit.yaml").exists())
        assertTrue(rig.firings().isEmpty())
        assertTrue(rig.summaries().isEmpty())
        assertFalse(File(temporary.root, "runs/deposit").exists())
        assertEquals(1L, rig.ledger.current()!!.generation("deposit"))
        assertEquals(rig.acquired.get(), rig.released.get())
    }

    @Test
    fun aRunThatEndsWhileTheFileCannotBeDeletedLeavesNoRecordAndTheDeletionStillEnds() {
        val failing = java.util.concurrent.atomic.AtomicBoolean(true)
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val rig = Rig(handler = { _, _ -> started.complete(Unit); gate.await(); emptyMap() }, onDelete = { if (failing.get()) throw java.io.IOException("the file cannot go") })
        rig.macros.save(macroYaml)
        rig.pipeline.submit(rig.request())
        runBlocking { withTimeout(5_000) { started.await() } }
        assertTrue(runCatching { rig.pipeline.deleteMacro("deposit") }.exceptionOrNull() is RunPipeline.DeletionPending)
        // The action ends while the deletion is stuck: the outcome is not recorded (the macro is deleted) and leaves the ledger.
        gate.complete(Unit)
        rig.waitIdle()
        rig.waitUntil("outcome out of the ledger") { rig.firings().isEmpty() }
        assertTrue(rig.summaries().isEmpty())
        assertTrue("deposit" in rig.ledger.current()!!.deleting)
        // Storage works again: file and records go, the mark goes last, and still no record exists.
        failing.set(false)
        rig.waitUntil("deletion ended") { rig.ledger.current()!!.deleting.isEmpty() }
        assertFalse(File(temporary.root, "macros/deposit.yaml").exists())
        assertFalse(File(temporary.root, "runs/deposit").exists())
        assertTrue(rig.summaries().isEmpty())
    }

    @Test
    fun theMarkIsClearedOnlyWhenFileAndRecordsAreBothGoneAndASecondDeletionChangesNothing() {
        val fileFails = java.util.concurrent.atomic.AtomicBoolean(true)
        val rig = Rig(onDelete = { if (fileFails.get()) throw java.io.IOException("the file cannot go") })
        rig.macros.save(macroYaml)
        rig.runs.failDelete = true
        assertTrue(runCatching { rig.pipeline.deleteMacro("deposit") }.exceptionOrNull() is RunPipeline.DeletionPending)
        // A second deletion while one is going on does nothing at all (it neither fails nor starts another).
        val writes = rig.ledgerFile.writes.get()
        rig.pipeline.deleteMacro("deposit")
        assertEquals(writes, rig.ledgerFile.writes.get())
        // The file goes, the records still cannot: the mark stays (an earlier attempt must not free the id).
        fileFails.set(false)
        rig.waitUntil("file gone") { !File(temporary.root, "macros/deposit.yaml").exists() }
        Thread.sleep(100)
        assertTrue("deposit" in rig.ledger.current()!!.deleting)
        rig.runs.failDelete = false
        rig.waitUntil("deletion ended") { rig.ledger.current()!!.deleting.isEmpty() }
    }

    @Test
    fun theDeletionRemovesTheMacrosQueuedRequestsAndTriesAgainWhileTheyCannotGo() {
        val removed = java.util.Collections.synchronizedList(mutableListOf<String>())
        val failing = java.util.concurrent.atomic.AtomicBoolean(true)
        val rig = Rig(deleteQueued = { id ->
            if (failing.get()) throw java.io.IOException("the queue file cannot go")
            removed += id
        })
        rig.macros.save(macroYaml)
        assertTrue(runCatching { rig.pipeline.deleteMacro("deposit") }.exceptionOrNull() is RunPipeline.DeletionPending)
        // The mark stays while the queue cannot be cleared: the id is not free.
        Thread.sleep(100)
        assertTrue("deposit" in rig.ledger.current()!!.deleting)
        failing.set(false)
        rig.waitUntil("deletion ended") { rig.ledger.current()!!.deleting.isEmpty() }
        assertEquals(listOf("deposit"), removed.toList())
    }

    @Test
    fun theQueueIsClearedBeforeTheRecordsGo() {
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val rig = Rig(deleteQueued = { order += "queue:" + File(temporary.root, "runs/deposit").exists() })
        rig.macros.save(macroYaml)
        rig.pipeline.submit(rig.request())
        rig.awaitRecords(1)
        rig.pipeline.deleteMacro("deposit")
        // The records folder still existed when the queue was cleared: nothing can write next to a record that is gone.
        assertEquals(listOf("queue:true"), order.toList())
        assertFalse(File(temporary.root, "runs/deposit").exists())
    }

    @Test
    fun theWidgetsAndTheTileAreClearedOfTheMacroOnlyWhenTheDeletionIsAboutToEndAndBeforeTheLedgerEndsIt() {
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val failing = java.util.concurrent.atomic.AtomicBoolean(true)
        val ledgerOf = java.util.concurrent.atomic.AtomicReference<FiringLedger>()
        val rig = Rig(
            // The first try fails before that step (the queue cannot be cleared): nothing is cleared until it works.
            forgetLaunchers = { id -> seen += "$id:markStillThere=" + (id in ledgerOf.get().current()!!.deleting) },
            deleteQueued = { if (failing.get()) throw java.io.IOException("the queue file cannot go") },
        )
        ledgerOf.set(rig.ledger)
        rig.macros.save(macroYaml)
        assertTrue(runCatching { rig.pipeline.deleteMacro("deposit") }.exceptionOrNull() is RunPipeline.DeletionPending)
        failing.set(false)
        rig.waitUntil("deletion ended") { rig.ledger.current()!!.deleting.isEmpty() }
        // Cleared while the mark is still there: the id is not free yet, so no macro made under it later is found by an old widget.
        assertEquals(listOf("deposit:markStillThere=true"), seen.toList())
    }

    @Test
    fun theSavedRecordIsReportedOnceWithItsKind() {
        val seen = java.util.Collections.synchronizedList(mutableListOf<Pair<RunStatus, RunKind>>())
        val rig = Rig(onRecordSaved = { record, kind, _ -> seen += record.status to kind })
        rig.macros.save(macroYaml)
        rig.pipeline.submit(rig.request())
        rig.awaitRecords(1)
        rig.waitUntil("reported") { seen.size == 1 }
        assertEquals(listOf(RunStatus.SUCCESS to RunKind.NORMAL), seen.toList())
    }

    @Test
    fun aDeletionWhoseMarkCannotBeWrittenDoesNotBeginAndTheMacroAndItsFiringStay() {
        val ran = AtomicInteger()
        val rig = Rig(handler = { _, _ -> ran.incrementAndGet(); emptyMap() })
        rig.macros.save(macroYaml)
        val request = rig.request()
        rig.ledgerFile.failWriteWhen = { "\"deleting\":{\"deposit\"" in it }
        val failure = runCatching { rig.pipeline.deleteMacro("deposit") }.exceptionOrNull()
        assertTrue(failure is java.io.IOException && failure !is RunPipeline.DeletionPending)
        assertTrue(File(temporary.root, "macros/deposit.yaml").exists())
        assertTrue(rig.ledger.current()!!.deleting.isEmpty())
        // Nothing was deleted: the firing runs and is recorded.
        rig.pipeline.submit(request)
        rig.awaitRecords(1)
        assertEquals(1, ran.get())
        assertEquals(listOf(RunKind.NORMAL), rig.summaries().map { it.kind })
    }
}
