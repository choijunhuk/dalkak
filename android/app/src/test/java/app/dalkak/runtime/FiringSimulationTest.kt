package app.dalkak.runtime

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import app.dalkak.service.ServiceSupervisor
import app.dalkak.store.BrokenMacro
import app.dalkak.store.BrokenReason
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
import app.dalkak.triggers.LedgerState
import app.dalkak.triggers.NotificationInfo
import app.dalkak.triggers.Stage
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
 * Random orders of events on fake devices: alarms (due, repeated, late, refused by Android), broadcasts,
 * boots real and not (the counter going up, down and back), process kills and fresh processes woken by an
 * alarm, write, read and delete failures of the ledger, the record store and the macro folder (a folder that
 * cannot be listed, files whose lookup is refused), macros turned off, deleted, made again and edited (also
 * right before a run), screens opened, actions finishing, history pushed past 200 records, the clock moving
 * both ways, the same firing submitted or finished twice. After every event the rules of docs/specs §7 that
 * must hold at all times are checked. At the end storage is made to work again and time passes in the SAME
 * process (retries and retry alarms must do their work) and everything is checked; then the process starts
 * twice more and everything is checked again. Everything runs on one thread in a fixed order, so a seed
 * replays exactly.
 *
 * `-Ddalkak.sim.sequences=N` (on the test JVM) changes how many sequences run; `-Ddalkak.sim.seed=S` runs one.
 */
class FiringSimulationTest {
    @Test
    fun randomOrdersOfEventsKeepOneOutcomePerFiring() {
        val one = (System.getProperty("dalkak.sim.seed") ?: System.getenv("DALKAK_SIM_SEED"))?.toLong()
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
        if (one != null) return
        // The sequences must reach the paths they are for, or passing says nothing.
        check(stats.recordKinds.keys.containsAll(RunKind.entries)) { "some record kinds never happened: $stats" }
        check(stats.events.keys.containsAll(Simulation.EVENT_NAMES)) { "some events never happened: ${Simulation.EVENT_NAMES - stats.events.keys}" }
        check(listOf(stats.ignoredDeliveries, stats.pruned, stats.orphaned, stats.retried, stats.held, stats.deletionNotBegun,
            stats.deletionPending, stats.refusedWhileDeleting, stats.refusedAlarms, stats.provisional, stats.versionChanged).all { it > 0 }) { "a path was never taken: $stats" }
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
    val events = HashMap<String, Int>()
    var accepted = 0
    var actions = 0
    var ignoredDeliveries = 0
    var pruned = 0
    var orphaned = 0
    var retried = 0
    var held = 0
    var deletionNotBegun = 0
    var deletionPending = 0
    var refusedWhileDeleting = 0
    var refusedAlarms = 0
    var provisional = 0
    var versionChanged = 0

    override fun toString() = "accepted $accepted, actions $actions, records $recordKinds, repeated deliveries ignored $ignoredDeliveries, " +
        "pruned $pruned, deleted while running $orphaned, write retries $retried, starts with the ledger unreadable $held, " +
        "deletions that could not begin $deletionNotBegun, deletions left pending $deletionPending, saves refused while deleting $refusedWhileDeleting, alarms Android refused $refusedAlarms, " +
        "provisional boot firings $provisional, runs of another version than accepted $versionChanged, events $events"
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

/** The record store "on disk": survives process kills, can fail to write, to read or to delete. */
private class SimRunStore : RunStore {
    class Saved(val record: RunRecord, val kind: RunKind)

    val folders = HashMap<String, MutableList<Saved>>()
    val saves = HashMap<String, Int>()
    val pruned = HashSet<String>()
    var failWrite = false
    var failRead = false
    var failDelete = false
    var protect: () -> (String) -> Boolean = { { false } }

    /** Whether the macro's deletion has begun: no record may be written for it from then on. */
    var isDeleting: (String) -> Boolean = { false }

    /** A rule broken inside a write (reported by the next check). */
    var violation: String? = null

    fun records(id: String): List<Saved> = folders.values.flatten().filter { it.record.id == id }

    override fun saveIfAbsent(record: RunRecord, yamlHash: String?, kind: RunKind): SaveResult {
        if (failRead) throw IOException("record folder unreadable")
        val folder = folders[record.macroId]
        if (folder?.any { it.record.id == record.id } == true) return SaveResult.ALREADY_EXISTED
        if (failWrite) throw IOException("record folder full")
        if (isDeleting(record.macroId) && violation == null) violation = "a record ${record.id} (${kind}) was written for ${record.macroId} after its deletion began"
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
        if (failDelete || failWrite) throw IOException("cannot delete")
        folders.remove(macroId)
    }

    override fun listSummaries(macroId: String, limit: Int): List<RunSummary> = emptyList()
    override fun history(macroId: String, offset: Int, limit: Int) = RunPage(emptyList(), null)
    override fun load(macroId: String, runId: String): StoredRun? = null
    override fun countStartedBetween(macroId: String, start: Instant, end: Instant) = 0
    override fun listSystemIssuesSince(macroId: String, since: Instant): List<RunSummary> = emptyList()
}

/** The macro folder "on disk": files, files whose lookup is refused (listed by name only), a folder that cannot be listed. */
private class SimMacros : MacroSource {
    val files = LinkedHashMap<String, StoredMacro>()
    val unreadable = HashSet<String>()

    /** How many times each id's file was deleted: a macro made again is another incarnation (the test's own count). */
    val incarnation = HashMap<String, Int>()
    var failList = false
    var failDelete = false

    override fun load(id: String): StoredMacro? = files[id]?.takeIf { id !in unreadable }
    override fun loadResult(id: String): LoadResult = when {
        id !in files -> LoadResult.Missing
        id in unreadable -> LoadResult.Broken(BrokenMacro(id, null, BrokenReason.UNREADABLE, null))
        else -> LoadResult.Loaded(files.getValue(id))
    }
    override fun idsOnDisk(): Set<String>? = if (failList) null else files.keys.toSet()

    override fun delete(id: String): Boolean {
        // Like Files.deleteIfExists: a name that is not there is not an error.
        if (id !in files) return false
        if (failDelete) throw IOException("cannot delete the file")
        unreadable.remove(id)
        incarnation.merge(id, 1, Int::plus)
        return files.remove(id) != null
    }

    /** MacroStore.listAll: what can run and what cannot. Throws when the folder cannot be listed. */
    fun listAll(): Pair<List<MacroDoc>, Set<String>> {
        if (failList) throw IOException("folder unreadable")
        return files.filterKeys { it !in unreadable }.values.map { it.document } to unreadable.filter { it in files }.toSet()
    }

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

    /** Action starts per firing id, over every process, and the macro version each one ran. */
    private val executions = HashMap<String, Int>()
    private val executedVersion = HashMap<String, String>()

    /** Who owns every record id: an accepted firing, a filler or a dry run, with the macro's incarnation then. */
    private val owners = HashMap<String, Pair<String, Int>>()
    private val firingIds = HashSet<String>()

    /** Provisional boot firings: they may leave without a record (they were not firings of a boot macro). */
    private val provisionalIds = HashSet<String>()
    private val acceptedVersion = HashMap<String, String>()
    private val delivered = mutableListOf<AlarmFiring>()
    private val orphanedIds = HashSet<String>()
    private val stages = HashMap<String, MutableList<String>>()
    private var bootSeen: Int? = null

    /** A rule broken inside a ledger write (reported by the next check, not thrown inside the write). */
    private var violation: String? = null
    private var fillers = 0
    private val variant = HashMap<String, Int>()

    private lateinit var process: Proc

    init {
        ledgerFile.afterWrite = { text ->
            val state = LedgerJson.decode(text)
            if (::process.isInitialized && bootSeen != null && state.bootCount != bootSeen) {
                // A boot was handled: a macro whose file could not be read then may be a boot macro, so it waits with a firing.
                val waiting = state.firings.values.filter { it.typeId == "boot.completed" }.map { it.macroId }.toSet()
                val missing = process.unreadable - state.deleting.keys - waiting
                if (missing.isNotEmpty() && violation == null) violation = "a boot passed while $missing could not be read, and no firing waits for it"
            }
            bootSeen = state.bootCount
            state.firings.values.forEach {
                val seen = stages.getOrPut(it.id) { mutableListOf() }
                val mark = "${it.stage}${if (it.orphaned) "/orphan" else ""}@${log.size}"
                if (seen.lastOrNull()?.substringBefore('@') != mark.substringBefore('@')) seen += mark
                if (owners.putIfAbsent(it.id, it.macroId to (macros.incarnation[it.macroId] ?: 0)) == null) {
                    stats.accepted++
                    firingIds += it.id
                    acceptedVersion[it.id] = it.macroVersion
                    if (it.provisional) {
                        provisionalIds += it.id
                        stats.provisional++
                    }
                }
                if (it.orphaned) orphanedIds += it.id
            }
        }
        store.isDeleting = { id -> ::process.isInitialized && id in process.ledger.current()?.deleting.orEmpty() }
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
            else -> if (n % 2 == 0) "[{ boot.completed: {} }, { intent.received: { action: app.sim.GO } }, { battery.level: { percent: 20 } }, { notification.received: { app: app.sim.chat } }]"
            else "[{ intent.received: { action: app.sim.GO } }, { boot.completed: {} }, { notification.received: { text_contains: DEPOSIT } }]"
        }
        val enabled = if (n >= 100) "\nenabled: false" else ""
        return "dalkak: 1\nid: $id\nname: $id\nversion: 1.0.$n$enabled\nwhen: $whenClause\ndo:\n  - notify: { title: '{{run.id}}', text: '{{macro.version}}' }\n"
    }

    private fun put(id: String, n: Int) {
        variant[id] = n
        macros.files[id] = SimMacros.parse(yaml(id, n))
    }

    /** One process: the runtime, and what MacroRuntime keeps (the snapshot of the macro folder). */
    private inner class Proc {
        val dispatcher = StepDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val parked = mutableListOf<CancellableContinuation<Unit>>()
        val gates = LinkedHashMap<String, CompletableDeferred<Unit>>()
        val ledger = FiringLedger(ledgerFile) { clock.wallMillis }
        var docs: List<MacroDoc> = emptyList()
        var unreadable: Set<String> = emptySet()
        var listingKnown = false
        val handler = ActionHandler { _, parameters ->
            val id = parameters.getValue("title") as String
            executions.merge(id, 1, Int::plus)
            executedVersion[id] = parameters.getValue("text") as String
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
            FakeNotices(), TestMessages, clock, docs = { docs }, unreadableIds = { unreadable }, listingKnown = { listingKnown },
            bootCount = { bootCount }, zone = { utc }, waitMillis = 3_600_000L, io = dispatcher,
            rearmPause = { suspendCancellableCoroutine { parked += it } },
        )

        /** MacroStore.listAll into the snapshot; false when the folder cannot be listed (the snapshot stays). */
        fun relist(): Boolean = try {
            val (readable, broken) = macros.listAll()
            // A macro whose deletion has begun is deleted, whatever its file still says (MacroListing.without).
            docs = readable.filterNot { triggers.deletionPending(it.metadata.id) }
            unreadable = broken.filterNot { triggers.deletionPending(it) }.toSet()
            listingKnown = true
            true
        } catch (failure: IOException) {
            false
        }

        /** The steps of MacroRuntime.start. */
        fun start() {
            if (ledgerFile.failRead) stats.held++
            // Recovery first (it ends the deletions a dead process left), then the folder is read for the snapshot.
            triggers.recoverStale(macros.idsOnDisk())
            val listed = relist()
            val onDisk = if (listed) macros.idsOnDisk() else null
            if (onDisk != null && triggers.ledgerKnown() && !store.failDelete && !store.failWrite) {
                store.folders.keys.filter { it !in onDisk }.forEach { store.folders.remove(it) }
            }
            if (!listed) docs = emptyList()
            launch { triggers.releaseStart() }
        }

        /** MacroRuntime.syncPlan: read the folder again, then apply the plan. */
        fun sync() {
            listingKnown = relist()
            launch { triggers.applyPlan() }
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

    fun run() {
        put("m1", 0)
        put("m2", 0)
        put("m3", 0)
        restart()
        repeat(FiringSimulationTest.EVENTS) { step ->
            val event = event()
            log += "$step: $event"
            stats.events.merge(event.substringBefore(' '), 1, Int::plus)
            try {
                apply(event)
                checkAlways()
            } catch (failure: Throwable) {
                fail(failure)
            }
        }
        try {
            settleWithoutChances()
            checkAlways()
            checkArmed("in the same process, with no screen opened")
            settleInProcess()
            checkAlways()
            checkSettled("in the same process")
            log += "restart twice"
            repeat(2) {
                restart()
                process.tick()
            }
            checkAlways()
            checkSettled("after two restarts")
        } catch (failure: Throwable) {
            fail(failure)
        }
        store.folders.values.flatten().filter { it.record.id in firingIds }.forEach { stats.recordKinds.merge(it.kind, 1, Int::plus) }
        stats.actions += executions.size
        stats.pruned += store.pruned.count { it in firingIds }
        stats.orphaned += orphanedIds.size
        stats.versionChanged += executedVersion.count { (id, version) -> id in acceptedVersion && acceptedVersion[id] != version }
    }

    private fun fail(failure: Throwable): Nothing =
        throw AssertionError("seed $seed: ${failure.message}\n" + log.joinToString("\n"), failure)

    private fun event(): String {
        val roll = random.nextInt(110)
        return when {
            roll < 12 -> "time ${listOf(2, 5, 12, 30, 75, 150)[random.nextInt(6)]}m"
            roll < 13 -> "clockback ${listOf(5, 40, 120)[random.nextInt(3)]}m"
            roll < 25 -> "deliver"
            roll < 29 -> "redeliver"
            roll < 32 -> "power"
            roll < 34 -> "battery"
            roll < 37 -> "intent"
            roll < 40 -> "reboot ${if (random.nextInt(4) == 0) "down" else "up"}"
            roll < 42 -> "boot"
            roll < 46 -> "kill"
            roll < 48 -> "wake"
            roll < 50 -> "ledgerwrite"
            roll < 51 -> "ledgerread"
            roll < 53 -> "storewrite"
            roll < 54 -> "storeread"
            roll < 55 -> "storedelete"
            roll < 56 -> "macrodelete"
            roll < 57 -> "macrolist"
            roll < 59 -> "unreadable ${pick()}"
            roll < 60 -> "alarmrefuse"
            roll < 63 -> "toggle ${pick()}"
            roll < 67 -> "delete ${pick()}"
            roll < 70 -> "recreate ${pick()}"
            roll < 74 -> "edit ${pick()}"
            roll < 77 -> "screen"
            roll < 87 -> "finish"
            roll < 89 -> "fill"
            roll < 93 -> "manual ${pick()} ${random.nextBoolean()}"
            roll < 96 -> "resubmit"
            roll < 98 -> "resettle"
            roll < 104 -> "tick"
            else -> "notification"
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
            // The wall clock set back (the elapsed clock does not move back): then the clock-change broadcast.
            "clockback" -> {
                clock.wallMillis -= words[1].removeSuffix("m").toLong() * 60_000L
                p.triggers.afterSystemStart(clockChanged = true) {}
                p.pump()
            }
            "deliver" -> {
                val due = (alarms.pending.values + alarms.pendingRetries.values).filter { it.dueMillis <= clock.wallMillis }
                val slot = due.randomOrNull(random) ?: (alarms.pending.values.minByOrNull { it.dueMillis }?.also { clock.wallMillis = maxOf(clock.wallMillis, it.dueMillis) }) ?: return
                take(slot)
                deliver(AlarmFiring(slot.firingId, slot.macroId, slot.index, slot.revision, slot.typeId, slot.macroVersion))
            }
            "redeliver" -> delivered.randomOrNull(random)?.let(::deliver)
            "power" -> {
                p.triggers.fireAll({ it == TriggerSpec.PowerConnected }) { TriggerEvents.power(it.spec, null, clock.now()) }
                p.pump()
            }
            "battery" -> {
                p.triggers.fireMany(p.triggers.plan.matching { it is TriggerSpec.BatteryLevel }.map {
                    it to TriggerEvents.battery(it.spec as TriggerSpec.BatteryLevel, 20, clock.now())
                })
                p.pump()
            }
            "intent" -> p.launch { p.triggers.onIntent("app.sim.GO", emptyMap(), senderTrusted = true) }
            // A notification from the listener: a few keys and contents, so repeats, updates and non-matching ones all happen.
            "notification" -> {
                val key = "k${random.nextInt(3)}"
                val text = listOf("Deposit 10,000", "deposit again", "hello")[random.nextInt(3)]
                val from = listOf("app.sim.chat", "app.sim.other")[random.nextInt(2)]
                p.triggers.receiveNotification(NotificationInfo(key, from, "title", text, clock.wallMillis))
                if (random.nextInt(4) == 0) p.triggers.notificationRemoved(key)
                p.pump()
            }
            // A boot clears every alarm. The counter usually goes up; a reset or a restore can make it go down and come back.
            "reboot" -> {
                alarms.pending.clear()
                alarms.pendingRetries.clear()
                bootCount = if (words[1] == "down") maxOf(1, bootCount - 1) else bootCount + 1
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
                (alarms.pending.values + alarms.pendingRetries.values).minByOrNull { it.dueMillis }?.let { slot ->
                    clock.wallMillis = maxOf(clock.wallMillis, slot.dueMillis)
                    take(slot)
                    val firing = AlarmFiring(slot.firingId, slot.macroId, slot.index, slot.revision, slot.typeId, slot.macroVersion)
                    delivered += firing
                    process.triggers.commitAlarm(firing)?.let { process.triggers.dispatchAlarm(it) {} }
                }
                process.start()
            }
            "ledgerwrite" -> ledgerFile.failWrite = !ledgerFile.failWrite
            "ledgerread" -> ledgerFile.failRead = !ledgerFile.failRead
            "storewrite" -> store.failWrite = !store.failWrite
            "storeread" -> store.failRead = !store.failRead
            "storedelete" -> store.failDelete = !store.failDelete
            "macrodelete" -> macros.failDelete = !macros.failDelete
            "macrolist" -> macros.failList = !macros.failList
            "unreadable" -> if (words[1] in macros.files) {
                if (!macros.unreadable.remove(words[1])) macros.unreadable += words[1]
            }
            "alarmrefuse" -> {
                alarms.refuseSet = !alarms.refuseSet
                if (alarms.refuseSet) stats.refusedAlarms++
            }
            "toggle" -> macros.files[words[1]]?.let {
                val n = variant.getValue(words[1])
                save(words[1], if (n >= 100) n - 100 else n + 100)
            }
            "delete" -> if (words[1] in macros.files) delete(words[1])
            "recreate" -> if (words[1] !in macros.files) save(words[1], random.nextInt(4))
            "edit" -> macros.files[words[1]]?.let { save(words[1], variant.getValue(words[1]) + 1) }
            "screen" -> p.sync()
            "finish" -> {
                p.gates.values.filter { !it.isCompleted }.randomOrNull(random)?.complete(Unit)
                p.pump()
            }
            "fill" -> fill()
            "manual" -> macros.files[words[1]]?.let { macro ->
                val dry = words[2].toBoolean()
                val generation = macros.incarnation[words[1]] ?: 0
                val before = HashSet(store.saves.keys)
                p.triggers.submitManual(macro, dry, TriggerEvent("manual")) { words[1] in macros.files && p.docs.any { it.metadata.id == words[1] } }
                p.pump()
                // A dry run's record has no firing: its owner is the macro at the moment it was asked for.
                if (dry) (store.saves.keys - before).forEach { owners.putIfAbsent(it, words[1] to generation) }
            }
            // The same firing submitted again (a repeat that slipped through): it must not run twice nor go back a stage.
            "resubmit" -> p.ledger.current()?.firings?.values?.filter { !it.provisional }?.randomOrNull(random)?.let { firing ->
                p.pipeline.submit(RunRequest(firing.macroId, RunContext(TriggerEvent(firing.typeId), runId = firing.id), null, firing.macroVersion))
                p.pump()
            }
            // An outcome finished twice: one record.
            "resettle" -> p.ledger.current()?.firings?.values?.filter { it.stage == Stage.DONE }?.randomOrNull(random)?.let { firing ->
                p.pipeline.settleDone(firing.id)
                p.pump()
            }
            "tick" -> p.tick()
            else -> error("unknown event $event")
        }
    }

    private fun take(slot: app.dalkak.triggers.AlarmSlot) {
        if (alarms.pending[slot.key] == slot) alarms.pending.remove(slot.key) else alarms.pendingRetries.remove(slot.key)
    }

    private fun deliver(firing: AlarmFiring) {
        delivered += firing
        val p = process
        val ticket = p.triggers.commitAlarm(firing)
        if (ticket == null && p.ledger.current() != null) stats.ignoredDeliveries++
        ticket?.let { p.triggers.dispatchAlarm(it) {} }
        p.pump()
    }

    /** MacroRuntime.save: refused while a deletion of the id has not ended (or the ledger cannot say); then the file, the snapshot, the plan. */
    private fun save(id: String, n: Int) {
        val p = process
        val free = try {
            p.triggers.idsFree(listOf(id))
        } catch (failure: IOException) {
            return
        }
        if (!free) {
            stats.refusedWhileDeleting++
            return
        }
        put(id, n)
        p.relist()
        p.launch { p.triggers.applyPlan() }
    }

    /** MacroRuntime.delete: off the screen first, then the deletion; the screen reads the folder again when the deletion could not begin. */
    private fun delete(id: String) {
        val p = process
        p.docs = p.docs.filter { it.metadata.id != id }
        p.launch {
            try {
                p.triggers.deleteMacro(id)
            } catch (pending: RunPipeline.DeletionPending) {
                stats.deletionPending++
            } catch (failure: IOException) {
                // The mark could not be written: nothing was deleted.
                if (id in macros.files) stats.deletionNotBegun++
                p.relist()
            }
            p.triggers.applyPlan()
        }
    }

    /** History pushed past the limit: 200 newer records of the macro (not firings). */
    private fun fill() {
        val id = macros.files.keys.randomOrNull(random) ?: return
        val generation = macros.incarnation[id] ?: 0
        if (store.failWrite || store.failRead || id in process.ledger.current()?.deleting.orEmpty()) return
        repeat(200) {
            val at = clock.now().plusMillis(it.toLong())
            val fillId = "fill-${fillers++}"
            owners[fillId] = id to generation
            store.saveIfAbsent(RunRecord(fillId, id, "1.0.0", "manual", at, at, RunStatus.SUCCESS, emptyList(), false), null, RunKind.NORMAL)
        }
    }

    /**
     * Storage works again and only time passes in this same process: nothing opens the screen. In-process retries,
     * retry alarms and the re-arming of refused alarms must leave every slot with an alarm on their own.
     */
    private fun settleWithoutChances() {
        log += "storage works again, time passes"
        ledgerFile.failWrite = false
        ledgerFile.failRead = false
        store.failWrite = false
        store.failRead = false
        store.failDelete = false
        macros.failDelete = false
        alarms.refuseSet = false
        val p = process
        repeat(4) {
            clock.wallMillis += 2 * 60_000L
            clock.elapsed += 2 * 60_000L
            p.tick()
            alarms.pendingRetries.values.filter { it.dueMillis <= clock.wallMillis }.toList().forEach { slot ->
                take(slot)
                deliver(AlarmFiring(slot.firingId, slot.macroId, slot.index, slot.revision, slot.typeId, slot.macroVersion))
            }
            p.tick()
        }
    }

    /** Every slot on disk has an alarm that will bring its firing (when this process knows the ledger at all). */
    private fun checkArmed(`when`: String) {
        val state = process.ledger.current() ?: return
        for (slot in state.slots.values) {
            val armed = alarms.pending[slot.key]?.firingId == slot.firingId || alarms.pendingRetries[slot.key]?.firingId == slot.firingId
            check(armed) { "$`when`: slot ${slot.key} waits for ${slot.firingId}, the alarms are ${alarms.pending[slot.key]} / ${alarms.pendingRetries[slot.key]}" }
        }
    }

    /**
     * Storage works again and time passes in this same process: retries, retry alarms and alarms Android refused
     * must now do their work without a restart. The screen is opened once (a chance to re-list and re-arm),
     * every action ends, every retry runs, every due retry alarm is delivered.
     */
    private fun settleInProcess() {
        log += "settle in the same process"
        ledgerFile.failWrite = false
        ledgerFile.failRead = false
        store.failWrite = false
        store.failRead = false
        store.failDelete = false
        macros.failDelete = false
        macros.failList = false
        macros.unreadable.clear()
        alarms.refuseSet = false
        autoComplete = true
        val p = process
        repeat(4) {
            p.gates.values.forEach { it.complete(Unit) }
            p.sync()
            clock.wallMillis += 2 * 60_000L
            clock.elapsed += 2 * 60_000L
            p.tick()
            alarms.pendingRetries.values.filter { it.dueMillis <= clock.wallMillis }.toList().forEach { slot ->
                take(slot)
                deliver(AlarmFiring(slot.firingId, slot.macroId, slot.index, slot.revision, slot.typeId, slot.macroVersion))
            }
            p.tick()
        }
    }

    private fun checkAlways() {
        violation?.let { error(it) }
        store.violation?.let { error(it) }
        executions.forEach { (id, n) -> check(n <= 1) { "firing $id ran its action $n times" } }
        store.saves.forEach { (id, n) -> check(n <= 1) { "firing $id got $n records" } }
        val state = process.ledger.current()
        for ((macroId, saved) in store.folders) {
            // Records of a deleted macro stay only while its deletion has not ended (it removes them before it ends).
            // While the ledger cannot be read, whether a deletion is going on cannot be told: checked once it can.
            if (macroId !in macros.files && state != null && macroId !in state.deleting) {
                check(saved.isEmpty()) { "deleted macro $macroId has records ${saved.map { "${it.record.id} ${it.kind} ${it.record.triggerType} owner ${owners[it.record.id]}" }} (deleting ${state?.deleting}, generation ${state?.generation(macroId)})" }
            }
            for (record in saved) {
                val id = record.record.id
                val ran = executions[id] ?: 0
                when (record.kind) {
                    RunKind.NOT_STARTED, RunKind.MISSED, RunKind.DROPPED ->
                        check(ran == 0) { "$id is ${record.kind} but its action ran" }
                    // A macro that is off is skipped by the engine: a record, and no action.
                    RunKind.NORMAL -> if (!id.startsWith("fill-") && !record.record.dryRun) {
                        check(ran == if (record.record.status == RunStatus.SKIPPED) 0 else 1) { "$id has a run record (${record.record.status}) but its action ran $ran times" }
                    }
                    RunKind.INTERRUPTED -> Unit
                }
                // The record says the version that really ran.
                executedVersion[id]?.let { ran -> check(record.record.macroVersion == ran) { "$id ran $ran but its record says ${record.record.macroVersion}" } }
            }
        }
        state?.let { memory ->
            check(memory == ledgerFile.text?.let(LedgerJson::decode) ?: LedgerState()) { "memory and disk differ" }
        }
    }

    private fun checkSettled(`when`: String) {
        val state = checkNotNull(process.ledger.current()) { "$`when`: the ledger is still unknown" }
        check(state.firings.isEmpty()) { "$`when`: firings left in the ledger (this process ${process.pipeline.session}, parked ${process.parked.size}, store ${store.failWrite}/${store.failRead}): ${state.firings.values.map { "${it.id.take(8)} ${it.macroId} ${it.stage} ${it.session.take(8)} ${stages[it.id]}" }}" }
        check(state.deleting.isEmpty()) { "$`when`: deletions left: ${state.deleting}" }
        check(state.slots.values.all { it.macroId in macros.files }) { "$`when`: slots of macros that are gone: ${state.slots.keys.filter { state.slots.getValue(it).macroId !in macros.files }}" }
        for ((id, owner) in owners) {
            val (macroId, generation) = owner
            // A firing of a macro that was deleted (gone, or made again since) has no record; every other one has one.
            val live = macroId in macros.files && (macros.incarnation[macroId] ?: 0) == generation
            val records = store.records(id).size
            if (live && id in firingIds && id !in store.pruned && id !in provisionalIds) check(records == 1) { "$`when`: accepted firing $id of $macroId has $records records (stages ${stages[id]}, ran ${executions[id]})" }
            if (!live) check(records == 0) { "$`when`: $id of a deleted macro $macroId (generation $generation) has a record" }
        }
        // Every slot on disk has an alarm that will bring its firing: its own, or a retry for the same firing.
        checkArmed(`when`)
        check(alarms.pending.keys.all { it in state.slots }) { "$`when`: alarms without a slot: ${alarms.pending.keys - state.slots.keys}" }
    }

    companion object {
        val EVENT_NAMES = setOf(
            "time", "clockback", "deliver", "redeliver", "power", "battery", "intent", "reboot", "boot", "kill", "wake",
            "ledgerwrite", "ledgerread", "storewrite", "storeread", "storedelete", "macrodelete", "macrolist", "unreadable",
            "alarmrefuse", "toggle", "delete", "recreate", "edit", "screen", "finish", "fill", "manual", "resubmit", "resettle", "tick",
            "notification",
        )
    }
}
