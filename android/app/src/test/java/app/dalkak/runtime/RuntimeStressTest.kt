package app.dalkak.runtime

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.service.ServiceSupervisor
import app.dalkak.store.JsonRunStore
import app.dalkak.store.MacroStore
import app.dalkak.store.RunKind
import app.dalkak.triggers.FiringLedger
import app.dalkak.triggers.LedgerJson
import app.dalkak.triggers.TriggerSpec
import java.io.File
import java.io.IOException
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Real threads at the same time, on one process with the real record store and macro folder: alarms arriving
 * (also repeated), broadcasts, manual runs, macros edited, deleted and made again, plans applied, actions ending,
 * and the ledger's writes failing now and then. What a single-threaded order cannot show (two threads between
 * a check and a write) shows here. Afterwards the same rules are checked as in [FiringSimulationTest].
 */
class RuntimeStressTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun manyThreadsAtOnceKeepOneOutcomePerFiring() {
        java.util.logging.Logger.getLogger("app.dalkak").level = java.util.logging.Level.OFF
        repeat(ROUNDS) { round -> Round(temporary.newFolder(), round.toLong()).run() }
    }

    private inner class Round(dir: File, private val seed: Long) {
        private val clock = FakeClock(System.currentTimeMillis())
        private val ledgerFile = MemoryLedgerFile()
        private val macros = MacroStore(File(dir, "macros"))

        /** Deletions of each id's file, counted by the test: a macro made again is another incarnation. */
        private val incarnation = ConcurrentHashMap<String, Int>()
        @Volatile private var failDelete = false
        private val source = object : app.dalkak.store.MacroSource by macros {
            override fun delete(id: String): Boolean {
                // A file that cannot be deleted now and then: the macro is deleted all the same and the deletion is tried again.
                if (failDelete && macros.idsOnDisk()?.contains(id) == true) {
                    // Slow, as a sick disk is: other threads get their chance while the deletion has begun.
                    Thread.sleep(3)
                    throw IOException("cannot delete")
                }
                return macros.delete(id).also { if (it) incarnation.merge(id, 1, Int::plus) }
            }
        }
        private val ledger = FiringLedger(ledgerFile)
        private val runs = JsonRunStore(File(dir, "runs"), protect = {
            val state = ledger.current() ?: throw IOException("unknown")
            ({ id: String -> id in state.firings || state.slots.values.any { it.firingId == id } })
        })
        private val alarms = FakeAlarms()
        private val executions = ConcurrentHashMap<String, AtomicInteger>()
        private val owners = ConcurrentHashMap<String, Pair<String, Int>>()
        private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val finishAll = AtomicBoolean(false)

        @Volatile private var docs: List<MacroDoc> = emptyList()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val pipeline = RunPipeline(
            scope = scope, macros = source, runs = runs, ledger = ledger,
            executorFor = { lookup ->
                Executor(ActionHandler { _, parameters ->
                    val id = parameters.getValue("title") as String
                    executions.getOrPut(id) { AtomicInteger() }.incrementAndGet()
                    if (!finishAll.get()) gates.getOrPut(id) { CompletableDeferred() }.await()
                    emptyMap()
                }, macroLookup = lookup)
            },
            messages = TestMessages, hashOf = { "h" }, clock = { clock.now() }, retryPause = { delay(5) },
        )
        private val triggers = TriggerRuntime(
            scope, source, pipeline, ledger, alarms, ServiceSupervisor(FakeService(), FakeNotices(), MutableStateFlow(false)),
            FakeNotices(), TestMessages, clock, docs = { docs }, bootCount = { 1 }, zone = { ZoneId.of("UTC") }, rearmPause = { delay(5) },
        )

        private fun yaml(id: String, n: Int) = """
            dalkak: 1
            id: $id
            name: $id
            version: 1.0.$n
            when: [{ time.every: { interval: "15m" } }, { power.connected: {} }, { intent.received: { action: app.stress.GO } }]
            do:
              - notify: { title: '{{run.id}}', text: x }
        """.trimIndent()

        private fun relist() {
            docs = macros.listAll().macros.map { it.document }
        }

        fun run() {
            ledgerFile.afterWrite = { text ->
                LedgerJson.decode(text).firings.values.forEach { owners.putIfAbsent(it.id, it.macroId to (incarnation[it.macroId] ?: 0)) }
            }
            listOf("s1", "s2", "s3").forEach { macros.save(yaml(it, 0)) }
            relist()
            runBlocking {
                triggers.recoverStale(macros.idsOnDisk())
                triggers.releaseStart()
            }
            val stop = AtomicBoolean(false)
            val failures = ConcurrentHashMap.newKeySet<Throwable>()
            val start = CountDownLatch(1)
            fun worker(name: String, body: (Random) -> Unit) = Thread({
                val random = Random(seed * 31 + name.hashCode())
                start.await()
                try {
                    while (!stop.get()) body(random)
                } catch (failure: Throwable) {
                    failures += failure
                }
            }, name).also(Thread::start)
            val ids = listOf("s1", "s2", "s3")
            val versions = ConcurrentHashMap<String, Int>()
            // The work is a number of editor steps, not a stretch of time: a loaded machine takes longer and does the same work.
            val steps = AtomicInteger()
            val threads = listOf(
                // The editor: one at a time, like MacroRuntime's disk lock.
                worker("editor") { random ->
                    if (steps.incrementAndGet() >= EDITOR_STEPS) stop.set(true)
                    val id = ids.random(random)
                    when (random.nextInt(12)) {
                        0, 3, 4 -> if (!triggers.deletionPending(id)) runCatching { macros.save(yaml(id, versions.merge(id, 1, Int::plus)!!), id.takeIf { macros.idsOnDisk()!!.contains(it) }) }
                        1 -> {
                            docs = docs.filter { it.metadata.id != id }
                            runCatching { runBlocking { triggers.deleteMacro(id) } }
                        }
                        2 -> if (!triggers.deletionPending(id) && id !in macros.idsOnDisk()!!) runCatching { macros.save(yaml(id, 0)) }
                        else -> Unit
                    }
                    relist()
                    runBlocking { triggers.applyPlan() }
                    Thread.sleep(2)
                },
                worker("alarms") { random ->
                    alarms.pending.values.toList().randomOrNull(random)?.let { slot ->
                        clock.wallMillis = maxOf(clock.wallMillis, slot.dueMillis)
                        val firing = AlarmFiring(slot.firingId, slot.macroId, slot.index, slot.revision, slot.typeId, slot.macroVersion)
                        repeat(1 + random.nextInt(2)) { triggers.commitAlarm(firing)?.let { triggers.dispatchAlarm(it) {} } }
                    }
                    Thread.sleep(1)
                },
                worker("broadcasts") { random ->
                    if (random.nextBoolean()) triggers.fireAll({ it == TriggerSpec.PowerConnected }) { TriggerEvent("power.connected") }
                    else runBlocking { triggers.onIntent("app.stress.GO", emptyMap(), true) }
                    clock.elapsed += 20_000L
                    Thread.sleep(1)
                },
                worker("manual") { random ->
                    val id = ids.random(random)
                    macros.load(id)?.let { macro -> triggers.submitManual(macro, random.nextInt(5) == 0, TriggerEvent("manual")) { docs.any { it.metadata.id == id } } }
                    Thread.sleep(1)
                },
                worker("finisher") { random ->
                    gates.values.filter { !it.isCompleted }.randomOrNull(random)?.complete(Unit)
                    // Now and then the disk fills up for a moment.
                    ledgerFile.failWrite = random.nextInt(20) == 0
                    failDelete = random.nextInt(3) == 0
                },
            )
            start.countDown()
            threads.forEach { it.join(SETTLE_MILLIS) }
            assertTrue("a worker is stuck: ${threads.filter { it.isAlive }.map { it.name }}", threads.none { it.isAlive })
            assertTrue("a worker failed: ${failures.firstOrNull()}", failures.isEmpty())

            // Settle: storage works, every action ends, the plan is applied once more.
            ledgerFile.failWrite = false
            failDelete = false
            finishAll.set(true)
            gates.values.forEach { it.complete(Unit) }
            relist()
            runBlocking {
                triggers.applyPlan()
                withTimeout(SETTLE_MILLIS) {
                    while (pipeline.activeRuns() > 0 || ledger.current()!!.firings.isNotEmpty() || ledger.current()!!.deleting.isNotEmpty()) {
                        gates.values.forEach { it.complete(Unit) }
                        delay(20)
                    }
                }
            }
            check()
        }

        private fun check() {
            val state = ledger.current()!!
            executions.forEach { (id, n) -> assertTrue("firing $id ran ${n.get()} times", n.get() <= 1) }
            val onDisk = macros.idsOnDisk()!!
            val summaries = ids().associateWith { runs.history(it, 0, 1_000).records }
            val byId = summaries.values.flatten().groupBy { it.id }
            byId.forEach { (id, records) -> assertEquals("$id has ${records.size} records", 1, records.size) }
            ids().forEach { macroId -> if (macroId !in onDisk) assertTrue("deleted $macroId has records", summaries.getValue(macroId).isEmpty()) }
            for (record in byId.values.flatten()) {
                val ran = executions[record.id]?.get() ?: 0
                when (record.kind) {
                    RunKind.NOT_STARTED, RunKind.MISSED, RunKind.DROPPED -> assertEquals("${record.id} is ${record.kind}", 0, ran)
                    RunKind.NORMAL -> if (!record.dryRun) assertEquals("${record.id} has a run record", if (record.status == RunStatus.SKIPPED) 0 else 1, ran)
                    RunKind.INTERRUPTED -> Unit
                }
            }
            for ((id, owner) in owners) {
                val (macroId, made) = owner
                val live = macroId in onDisk && (incarnation[macroId] ?: 0) == made
                val records = byId[id].orEmpty().size
                if (!live) assertEquals("$id of a deleted macro $macroId has a record", 0, records)
                // Live macros' accepted firings each have their record (unless the 200 limit took it).
                else if (summaries.getValue(macroId).size < 200) assertEquals("accepted firing $id of $macroId has no record", 1, records)
            }
            for (slot in state.slots.values) {
                assertEquals("slot ${slot.key} has no alarm", slot.firingId, alarms.pending[slot.key]?.firingId ?: alarms.pendingRetries[slot.key]?.firingId)
            }
            println("stress round $seed: ${owners.size} firings, ${executions.size} actions, ${byId.size} records")
        }

        private fun ids() = listOf("s1", "s2", "s3")
    }

    private companion object {
        const val ROUNDS = 3

        /** About two seconds of editing on an idle machine. */
        const val EDITOR_STEPS = 400

        /** Settling is bounded only to catch a hang: it is a handful of retries unless something is stuck. */
        const val SETTLE_MILLIS = 120_000L
    }
}
