package app.dalkak.runtime

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import app.dalkak.service.ServiceSupervisor
import app.dalkak.store.LoadResult
import app.dalkak.store.MacroSource
import app.dalkak.store.RunKind
import app.dalkak.store.RunPage
import app.dalkak.store.RunStore
import app.dalkak.store.RunSummary
import app.dalkak.store.SaveResult
import app.dalkak.store.StoredMacro
import app.dalkak.store.StoredRun
import app.dalkak.triggers.FiringLedger
import app.dalkak.triggers.LedgerJson
import app.dalkak.triggers.TriggerEvents
import app.dalkak.triggers.TriggerSpec
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Test

/**
 * Random orders of events on fake devices: alarms (due, repeated, late), broadcasts, boots real and not,
 * process kills, write and read failures of the ledger and of the record store, macros turned off, deleted,
 * made again and edited, screens opened, actions finishing, history pushed past 200 records. After every
 * event, and at the end once storage works again and the process has started twice more, the rules of
 * docs/specs §7 must hold. Everything runs on one thread in a fixed order, so a seed replays exactly.
 *
 * `-Ddalkak.sim.sequences=N` changes how many sequences run; `-Ddalkak.sim.seed=S` runs one.
 */
class FiringSimulationTest {
    @Test
    fun randomOrdersOfEventsKeepOneOutcomePerFiring() {
        val one = System.getProperty("dalkak.sim.seed")?.toLong()
        val count = System.getProperty("dalkak.sim.sequences")?.toInt() ?: SEQUENCES
        val seeds = if (one != null) listOf(one) else (0 until count).map { 7_000L + it }
        // The runtime logs every write it could not make; thousands of sequences of that are noise here.
        quiet.level = java.util.logging.Level.OFF
        val started = System.nanoTime()
        val stats = Stats()
        for (seed in seeds) Simulation(seed, stats).run()
        val seconds = (System.nanoTime() - started) / 1e9
        println("firing simulation: ${seeds.size} sequences, ${seeds.size * EVENTS} events, %.1f s".format(seconds))
        println("  $stats")
        // The sequences must reach the paths they are for, or passing says nothing.
        check(stats.recordKinds.keys.containsAll(RunKind.entries)) { "some record kinds never happened: $stats" }
        check(stats.ignoredDeliveries > 0 && stats.pruned > 0 && stats.orphaned > 0 && stats.retried > 0 && stats.held > 0 && stats.recoveredDone > 0) { "a path was never taken: $stats" }
    }

    companion object {
        const val SEQUENCES = 5_000
        const val EVENTS = 50
        private val quiet: java.util.logging.Logger = java.util.logging.Logger.getLogger("app.dalkak")
    }
}

/** How often the sequences reached what they are meant to try. */
class Stats {
    val recordKinds = HashMap<RunKind, Int>()
    var accepted = 0
    var actions = 0
    var ignoredDeliveries = 0
    var pruned = 0
    var orphaned = 0
    var retried = 0
    var held = 0
    var recoveredDone = 0
    var deleted = 0

    override fun toString() = "accepted $accepted, actions $actions, records $recordKinds, repeated alarm deliveries ignored $ignoredDeliveries, " +
        "pruned $pruned, deleted while running $orphaned, write retries $retried, starts with the ledger unreadable $held, " +
        "done firings finished by a restart $recoveredDone, deletions $deleted"
}

/** Runs coroutines only when asked, on the calling thread, in the order they were dispatched. */
private class StepDispatcher : CoroutineDispatcher() {
    private val queue = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.add(block)
    }

    fun runAll() {
        var steps = 0
        while (true) {
            val next = queue.poll() ?: return
            next.run()
            check(++steps < 1_000_000) { "the process never settles" }
        }
    }
}

/** The record store "on disk": survives process kills, can fail to write or to read. */
private class SimRunStore : RunStore {
    class Saved(val record: RunRecord, val kind: RunKind)

    val folders = HashMap<String, MutableList<Saved>>()
    val saves = HashMap<String, Int>()
    val pruned = HashSet<String>()
    var failWrite = false
    var failRead = false
    var protect: () -> (String) -> Boolean = { { false } }

    fun records(id: String): List<Saved> = folders.values.flatten().filter { it.record.id == id }

    override fun saveIfAbsent(record: RunRecord, yamlHash: String?, kind: RunKind): SaveResult {
        if (failRead) throw IOException("record folder unreadable")
        val folder = folders[record.macroId]
        if (folder?.any { it.record.id == record.id } == true) return SaveResult.ALREADY_EXISTED
        if (failWrite) throw IOException("record folder full")
        val list = folders.getOrPut(record.macroId) { mutableListOf() }
        list += Saved(record, kind)
        saves.merge(record.id, 1, Int::plus)
        prune(list, record.id)
        return SaveResult.SAVED
    }

    private fun prune(list: MutableList<Saved>, keep: String) {
        if (list.size <= 200) return
        val recoverable = try {
            protect()
        } catch (failure: IOException) {
            return
        }
        val old = list.sortedWith(compareBy<Saved>({ it.record.startedAt }, { it.record.id })).dropLast(200)
        old.filter { it.record.id != keep && !recoverable(it.record.id) }.forEach {
            list.remove(it)
            pruned += it.record.id
        }
    }

    override fun save(record: RunRecord, yamlHash: String?, kind: RunKind) {
        saveIfAbsent(record, yamlHash, kind)
    }

    override fun has(macroId: String, runId: String): Boolean {
        if (failRead) throw IOException("record folder unreadable")
        return folders[macroId]?.any { it.record.id == runId } == true
    }

    override fun deleteMacro(macroId: String) {
        if (failWrite) throw IOException("cannot delete")
        folders.remove(macroId)
    }

    override fun listSummaries(macroId: String, limit: Int): List<RunSummary> = emptyList()
    override fun history(macroId: String, offset: Int, limit: Int) = RunPage(emptyList(), null)
    override fun load(macroId: String, runId: String): StoredRun? = null
    override fun countStartedBetween(macroId: String, start: Instant, end: Instant) = 0
    override fun listSystemIssuesSince(macroId: String, since: Instant): List<RunSummary> = emptyList()
}

/** The macro files "on disk". */
private class SimMacros : MacroSource {
    val files = LinkedHashMap<String, StoredMacro>()

    override fun load(id: String): StoredMacro? = files[id]
    override fun loadResult(id: String): LoadResult = files[id]?.let { LoadResult.Loaded(it) } ?: LoadResult.Missing
    override fun idsOnDisk(): Set<String> = files.keys.toSet()
    fun docs(): List<MacroDoc> = files.values.map { it.document }

    companion object {
        private val parsed = HashMap<String, StoredMacro>()

        fun parse(yaml: String): StoredMacro = parsed.getOrPut(yaml) {
            StoredMacro(yaml, (MacroParser().parse(yaml) as ParseResult.Success).document)
        }
    }
}

private class Simulation(private val seed: Long, private val stats: Stats) {
    private val random = Random(seed)
    private val log = mutableListOf<String>()
    private val utc = ZoneId.of("UTC")
    private val clock = FakeClock(Instant.parse("2026-11-27T06:00:00Z").toEpochMilli())
    private val ledgerFile = MemoryLedgerFile()
    private val store = SimRunStore()
    private val macros = SimMacros()
    private val alarms = FakeAlarms()
    private var bootCount = 1
    private var autoComplete = false

    /** Action starts per firing id, over every process. */
    private val executions = HashMap<String, Int>()

    /** Every firing the ledger ever held (it was accepted): macro and generation. */
    private val accepted = HashMap<String, Pair<String, Long>>()
    private val delivered = mutableListOf<AlarmFiring>()
    private val deletionIncomplete = HashSet<String>()
    private val orphanedIds = HashSet<String>()
    private var fillers = 0
    private var variant = HashMap<String, Int>()

    private lateinit var process: Proc

    init {
        ledgerFile.afterWrite = { text ->
            LedgerJson.decode(text).firings.values.forEach {
                if (accepted.putIfAbsent(it.id, it.macroId to it.generation) == null) stats.accepted++
                if (it.orphaned) orphanedIds += it.id
            }
        }
        store.protect = {
            val state = process.ledger.current() ?: throw IOException("ledger unknown")
            val ids = state.firings.keys + state.slots.values.map { it.firingId }
            ({ id: String -> id in ids })
        }
    }

    private fun yaml(id: String, n: Int): String {
        val whenClause = when (id) {
            "m1" -> "[{ time.at: { at: \"${listOf("06:30", "07:10", "08:00", "09:45")[n % 4]}\" } }]"
            "m2" -> "[{ time.every: { interval: \"${listOf("15m", "40m")[n % 2]}\" } }, { power.connected: {} }]"
            else -> if (n % 2 == 0) "[{ boot.completed: {} }, { intent.received: { action: app.sim.GO } }, { battery.level: { percent: 20 } }]"
            else "[{ intent.received: { action: app.sim.GO } }, { boot.completed: {} }]"
        }
        val enabled = if (n >= 100) "\nenabled: false" else ""
        return "dalkak: 1\nid: $id\nname: $id\nversion: 1.0.$n$enabled\nwhen: $whenClause\ndo:\n  - notify: { title: '{{run.id}}', text: x }\n"
    }

    private fun put(id: String, n: Int) {
        variant[id] = n
        macros.files[id] = SimMacros.parse(yaml(id, n))
    }

    private inner class Proc {
        val dispatcher = StepDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val parked = mutableListOf<CancellableContinuation<Unit>>()
        val gates = LinkedHashMap<String, CompletableDeferred<Unit>>()
        val ledger = FiringLedger(ledgerFile) { clock.wallMillis }

        /** The screen's snapshot of the macros (what MacroRuntime gives the plan). */
        var docs: List<MacroDoc> = emptyList()
        val handler = ActionHandler { _, parameters ->
            val id = parameters.getValue("title") as String
            executions.merge(id, 1, Int::plus)
            if (!autoComplete) gates.getOrPut(id) { CompletableDeferred() }.await()
            emptyMap()
        }
        val pipeline = RunPipeline(
            scope = scope, macros = macros, runs = store, ledger = ledger,
            executorFor = { lookup -> Executor(handler, clock = { clock.now() }, macroLookup = lookup) },
            messages = TestMessages, hashOf = { "h" }, clock = { clock.now() }, io = dispatcher,
            retryPause = { stats.retried++; suspendCancellableCoroutine { parked += it } },
        )
        val triggers = TriggerRuntime(
            scope, macros, pipeline, ledger, alarms, ServiceSupervisor(FakeService(), FakeNotices(), MutableStateFlow(false)),
            FakeNotices(), TestMessages, clock, docs = { docs }, bootCount = { bootCount }, zone = { utc }, waitMillis = 3_600_000L,
        )

        fun start() {
            // The steps of MacroRuntime.start.
            if (!store.failWrite) {
                macros.idsOnDisk().let { live -> store.folders.keys.filter { it !in live }.forEach { store.folders.remove(it) } }
                deletionIncomplete.retainAll(store.folders.keys)
            }
            if (ledgerFile.failRead) stats.held++
            ledger.current() ?: ledgerFile.text?.let { runCatching { LedgerJson.decode(it) }.getOrNull() }
                ?.takeIf { !ledgerFile.failRead }?.let { s -> stats.recoveredDone += s.firings.values.count { it.stage == app.dalkak.triggers.Stage.DONE } }
            triggers.recoverStale(macros.idsOnDisk())
            docs = macros.docs()
            launch { triggers.releaseStart() }
        }

        fun launch(block: suspend () -> Unit) {
            scope.launch { block() }
            pump()
        }

        fun pump() = dispatcher.runAll()

        fun tick() {
            val waiting = parked.toList()
            parked.clear()
            waiting.forEach { it.resumeWith(Result.success(Unit)) }
            pump()
        }
    }

    private fun restart() {
        // The old process is gone: nothing of it runs again, its memory is dropped.
        process = Proc()
        process.start()
    }

    fun run(): Int {
        put("m1", 0)
        put("m2", 0)
        put("m3", 0)
        restart()
        repeat(FiringSimulationTest.EVENTS) { step ->
            val event = event()
            log += "$step: $event"
            try {
                apply(event)
                checkAlways()
            } catch (failure: Throwable) {
                fail(failure)
            }
        }
        try {
            settle()
            checkAlways()
            checkSettled()
        } catch (failure: Throwable) {
            fail(failure)
        }
        store.folders.values.flatten().filter { !it.record.id.startsWith("fill-") }.forEach { stats.recordKinds.merge(it.kind, 1, Int::plus) }
        stats.actions += executions.size
        stats.pruned += store.pruned.count { it in accepted }
        stats.orphaned += orphanedIds.size
        return FiringSimulationTest.EVENTS
    }

    private fun fail(failure: Throwable): Nothing =
        throw AssertionError("seed $seed: ${failure.message}\n" + log.joinToString("\n"), failure)

    private fun event(): String {
        val roll = random.nextInt(100)
        return when {
            roll < 14 -> "time ${listOf(2, 5, 12, 30, 75, 150)[random.nextInt(6)]}m"
            roll < 28 -> "deliver"
            roll < 33 -> "redeliver"
            roll < 37 -> "power"
            roll < 40 -> "battery"
            roll < 44 -> "intent"
            roll < 47 -> "reboot"
            roll < 49 -> "boot broadcast"
            roll < 53 -> "kill"
            roll < 55 -> "wake by alarm"
            roll < 58 -> "ledger write ${if (ledgerFile.failWrite) "back" else "fails"}"
            roll < 60 -> "ledger read ${if (ledgerFile.failRead) "back" else "fails"}"
            roll < 63 -> "store write ${if (store.failWrite) "back" else "fails"}"
            roll < 65 -> "store read ${if (store.failRead) "back" else "fails"}"
            roll < 69 -> "toggle ${pick()}"
            roll < 72 -> "delete ${pick()}"
            roll < 75 -> "recreate ${pick()}"
            roll < 78 -> "edit ${pick()}"
            roll < 81 -> "screen"
            roll < 90 -> "finish action"
            roll < 92 -> "fill 200"
            roll < 96 -> "manual ${pick()} ${random.nextBoolean()}"
            else -> "tick"
        }
    }

    private fun pick() = listOf("m1", "m2", "m3")[random.nextInt(3)]

    private fun apply(event: String) {
        val words = event.split(" ")
        val p = process
        when (words[0]) {
            "time" -> {
                val millis = words[1].removeSuffix("m").toLong() * 60_000L
                clock.wallMillis += millis
                clock.elapsed += millis
                p.tick()
            }
            "deliver" -> {
                val due = (alarms.pending.values + alarms.pendingRetries.values).filter { it.dueMillis <= clock.wallMillis }
                val slot = due.randomOrNull(random) ?: (alarms.pending.values.minByOrNull { it.dueMillis }?.also { clock.wallMillis = maxOf(clock.wallMillis, it.dueMillis) }) ?: return
                if (alarms.pending[slot.key] == slot) alarms.pending.remove(slot.key) else alarms.pendingRetries.remove(slot.key)
                deliver(AlarmFiring(slot.firingId, slot.macroId, slot.index, slot.revision, slot.typeId, slot.macroVersion))
            }
            "redeliver" -> delivered.randomOrNull(random)?.let(::deliver)
            "power" -> {
                p.triggers.fireAll({ it == TriggerSpec.PowerConnected }) { TriggerEvents.power(it.spec, null, clock.now()) }
                p.pump()
            }
            "battery" -> {
                p.triggers.plan.matching { it is TriggerSpec.BatteryLevel }.forEach {
                    p.triggers.fire(it, TriggerEvents.battery(it.spec as TriggerSpec.BatteryLevel, 20, clock.now()))
                }
                p.pump()
            }
            "intent" -> p.launch { p.triggers.onIntent("app.sim.GO", emptyMap(), senderTrusted = true) }
            "reboot" -> {
                alarms.pending.clear()
                alarms.pendingRetries.clear()
                bootCount++
                restart()
                process.triggers.afterSystemStart(clockChanged = false) {}
                process.pump()
            }
            "boot" -> {
                p.triggers.afterSystemStart(clockChanged = false) {}
                p.pump()
            }
            "kill" -> restart()
            "wake" -> {
                // The process is gone and an alarm starts a new one: the receiver commits before the start has run.
                process = Proc()
                val slot = (alarms.pending.values + alarms.pendingRetries.values).minByOrNull { it.dueMillis }
                if (slot != null) {
                    clock.wallMillis = maxOf(clock.wallMillis, slot.dueMillis)
                    if (alarms.pending[slot.key] == slot) alarms.pending.remove(slot.key) else alarms.pendingRetries.remove(slot.key)
                    val firing = AlarmFiring(slot.firingId, slot.macroId, slot.index, slot.revision, slot.typeId, slot.macroVersion)
                    delivered += firing
                    process.triggers.commitAlarm(firing)?.let { process.triggers.dispatchAlarm(it) {} }
                }
                process.start()
            }
            "ledger" -> if (words[1] == "write") ledgerFile.failWrite = !ledgerFile.failWrite else ledgerFile.failRead = !ledgerFile.failRead
            "store" -> if (words[1] == "write") store.failWrite = !store.failWrite else store.failRead = !store.failRead
            "toggle" -> macros.files[words[1]]?.let {
                val n = variant.getValue(words[1])
                editAndSync(words[1], if (n >= 100) n - 100 else n + 100)
            }
            "delete" -> if (words[1] in macros.files) delete(words[1])
            "recreate" -> if (words[1] !in macros.files && words[1] !in deletionIncomplete) editAndSync(words[1], random.nextInt(4))
            "edit" -> macros.files[words[1]]?.let { editAndSync(words[1], variant.getValue(words[1]) + 1) }
            "screen" -> p.launch { p.triggers.applyPlan() }
            "finish" -> {
                p.gates.values.filter { !it.isCompleted }.randomOrNull(random)?.complete(Unit)
                p.pump()
            }
            "fill" -> fill()
            "manual" -> macros.files[words[1]]?.let { macro ->
                p.triggers.submitManual(macro, words[2].toBoolean(), TriggerEvent("manual")) { words[1] in macros.files }
                p.pump()
            }
            "tick" -> p.tick()
            else -> error("unknown event $event")
        }
    }

    private fun deliver(firing: AlarmFiring) {
        delivered += firing
        val p = process
        val ticket = p.triggers.commitAlarm(firing)
        if (ticket == null && p.ledger.current() != null) stats.ignoredDeliveries++
        ticket?.let { p.triggers.dispatchAlarm(it) {} }
        p.pump()
    }

    /** Saving a macro in the editor: the file, the snapshot (when the folder lists), then the plan. */
    private fun editAndSync(id: String, n: Int) {
        put(id, n)
        val p = process
        p.docs = macros.docs()
        p.launch { p.triggers.applyPlan() }
    }

    /** MacroRuntime.delete: off the screen first, then the ledger, the file and the records; the screen reads again on failure. */
    private fun delete(id: String) {
        val p = process
        p.docs = p.docs.filter { it.metadata.id != id }
        p.launch {
            try {
                stats.deleted++
                p.triggers.deleteMacro(id) { macros.files.remove(id) }
            } catch (failure: IOException) {
                // The file went but the records could not: the next start removes them.
                if (id !in macros.files) deletionIncomplete += id
                p.docs = macros.docs()
            }
            p.triggers.applyPlan()
        }
    }

    /** History pushed past the limit: 200 newer records of something else. */
    private fun fill() {
        val id = macros.files.keys.randomOrNull(random) ?: return
        if (store.failWrite || store.failRead) return
        repeat(200) {
            val at = clock.now().plusMillis(it.toLong())
            store.saveIfAbsent(RunRecord("fill-${fillers++}", id, "1.0.0", "manual", at, at, RunStatus.SUCCESS, emptyList(), false), null, RunKind.NORMAL)
        }
    }

    /** Storage works again, every action finishes, and the process starts twice more. */
    private fun settle() {
        log += "settle"
        ledgerFile.failWrite = false
        ledgerFile.failRead = false
        store.failWrite = false
        store.failRead = false
        autoComplete = true
        repeat(2) {
            restart()
            process.tick()
            process.tick()
        }
    }

    private fun checkAlways() {
        executions.forEach { (id, n) -> check(n <= 1) { "firing $id ran its action $n times" } }
        store.saves.forEach { (id, n) -> check(n <= 1) { "firing $id got $n records" } }
        for ((macroId, saved) in store.folders) {
            if (macroId !in macros.files && macroId !in deletionIncomplete) {
                check(saved.isEmpty()) { "deleted macro $macroId has records ${saved.map { it.record.id }}" }
            }
            for (record in saved) {
                val ran = executions[record.record.id] ?: 0
                when (record.kind) {
                    RunKind.NOT_STARTED, RunKind.MISSED, RunKind.DROPPED ->
                        check(ran == 0) { "${record.record.id} is ${record.kind} but its action ran" }
                    // A macro that is off is skipped by the engine: a record, and no action.
                    RunKind.NORMAL -> if (!record.record.id.startsWith("fill-") && !record.record.dryRun) {
                        check(ran == if (record.record.status == RunStatus.SKIPPED) 0 else 1) { "${record.record.id} has a run record (${record.record.status} ${record.record.errorMessage} ${record.record.triggerType}) but its action ran $ran times" }
                    }
                    RunKind.INTERRUPTED -> Unit
                }
            }
        }
        process.ledger.current()?.let { memory ->
            check(memory == ledgerFile.text?.let(LedgerJson::decode) ?: app.dalkak.triggers.LedgerState()) { "memory and disk differ" }
        }
    }

    private fun checkSettled() {
        val state = checkNotNull(process.ledger.current()) { "the ledger is still unknown" }
        check(state.firings.isEmpty()) { "firings left in the ledger: ${state.firings.values}" }
        for ((id, owner) in accepted) {
            val (macroId, generation) = owner
            val live = macroId in macros.files && state.generation(macroId) == generation
            val records = store.records(id).size
            if (live && id !in store.pruned) check(records == 1) { "accepted firing $id of $macroId has $records records" }
            if (!live) check(records == 0) { "firing $id of a deleted macro $macroId has a record" }
        }
        for (slot in state.slots.values) {
            check(alarms.pending[slot.key]?.firingId == slot.firingId) { "slot ${slot.key} waits for ${slot.firingId}, the alarm is ${alarms.pending[slot.key]}" }
        }
        check(alarms.pending.keys.all { it in state.slots }) { "alarms without a slot: ${alarms.pending.keys - state.slots.keys}" }
    }
}
