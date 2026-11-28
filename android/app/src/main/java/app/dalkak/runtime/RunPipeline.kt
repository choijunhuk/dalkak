package app.dalkak.runtime

import app.dalkak.actions.RunningMacro
import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.MacroLookup
import app.dalkak.store.BrokenReason
import app.dalkak.store.LoadResult
import app.dalkak.store.MacroSource
import app.dalkak.store.RunKind
import app.dalkak.store.RunStore
import app.dalkak.store.SaveResult
import app.dalkak.store.StoredMacro
import app.dalkak.triggers.Firing
import app.dalkak.triggers.FiringLedger
import app.dalkak.triggers.Outcome
import app.dalkak.triggers.Stage
import app.dalkak.withoutHttpRequestPayloads
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The words of the records the app writes itself. The app fills them from resources; tests use plain text. */
interface RunMessages {
    fun interrupted(wasRunning: Boolean): String
    fun notStarted(reason: BrokenReason?, detail: String?): String
    fun queueFull(limit: Int): String
    fun tooOften(): String

    /** The same for notifications, which have a limit of their own. */
    fun notificationsTooOften(limit: Int): String = tooOften()
    fun smsTooOften(limit: Int): String = tooOften()
    fun missedWhileOff(): String
    fun notStartedJournal(): String
    fun notStartedTriggerChanged(): String
    fun notStartedArrived(): String
    fun unexpectedFailure(): String

    /** Added to a record made again from the ledger after a restart: the step records were lost with the process. */
    fun detailLost(): String

    /** A boot firing of a macro whose file could not be read at that boot. */
    fun notStartedBootUnreadable(): String

    /** A run of a macro the market blocked (or does not know) that was about to start. */
    fun notStartedMarketDenied(): String = notStarted(null, null)
}

/**
 * One request to run a macro. Manual runs pass the [macro] the editor has just saved; trigger runs
 * leave it null and the macro is read from disk when its turn comes. Every request that is not a dry run
 * names a firing that is in the ledger already ([RunContext.runId] is the firing id).
 */
class RunRequest(
    val macroId: String,
    val context: RunContext,
    val macro: StoredMacro? = null,
    /** The version the trigger was registered with. Used when the file cannot be read. */
    val knownVersion: String? = null,
) {
    val dryRun: Boolean get() = context.dryRun
    val trigger: TriggerEvent get() = context.trigger
}

class Submission(
    val accepted: Boolean,
    /** Completes once the run is queued in the ledger (or was refused and its outcome written). */
    val recorded: Job,
)

const val MAX_PENDING_PER_MACRO = 10

/**
 * The life of a firing after it was accepted: the per-macro queue, the ledger transitions (queued, running,
 * done), the engine call, the record, and the firing leaving the ledger. Nothing here is Android-specific.
 *
 * Each macro has one queue with one consumer, so runs go in the order they were submitted. A run's id is
 * the id of the firing that made it. An action runs only after its firing is RUNNING on disk. When a run ends,
 * its outcome is written to the ledger first (DONE), then the record, then the firing leaves: a process that
 * dies in between leaves a ledger the next start can finish without running anything again. A step that fails
 * is tried again in the same process after a pause; the action is never run again.
 */
class RunPipeline(
    private val scope: CoroutineScope,
    private val macros: MacroSource,
    private val runs: RunStore,
    private val ledger: FiringLedger,
    private val executorFor: (MacroLookup) -> Executor,
    private val messages: RunMessages,
    private val hashOf: (String) -> String,
    private val clock: () -> Instant = Instant::now,
    private val maxPending: Int = MAX_PENDING_PER_MACRO,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Called after a record for the macro is on disk. [triggerType] is what started it. */
    private val onRecorded: suspend (macroId: String, triggerType: String) -> Unit = { _, _ -> },
    /**
     * Called once for each record that was saved (never for a dry run), with what kind of record it is and the
     * `source` its firing carried in the ledger (a restart's recovered records too), null when it had none.
     */
    private val onRecordSaved: (RunRecord, RunKind, String?) -> Unit = { _, _, _ -> },
    /**
     * Removes what points at the macro from the widget and the tile. Runs in the deletion right before the ledger
     * ends it (the id is free after that), so a macro made again under the id is not the one an old widget runs.
     */
    private val forgetLaunchers: (macroId: String) -> Unit = {},
    /**
     * Removes the macro's waiting requests of the delivery queue. Runs in the deletion before the records go, so a
     * delivery that ends later cannot write next to a record that is gone. Throws [IOException] to be tried again.
     */
    private val deleteQueued: (macroId: String) -> Unit = {},
    /** The market blocked the macro or does not know its install: a real run of it does not start (a dry run does). */
    private val marketDenied: (macroId: String) -> Boolean = { false },
    /** A macro that came from the market (its link is alive): `call` does not find it, whoever calls (dry runs too). */
    private val marketMacro: (macroId: String) -> Boolean = { false },
    /** Called when a ledger or record write failed (once per step that is then tried again). */
    private val onWriteFailed: () -> Unit = {},
    /** Called when an outcome cannot be recorded at all: it stays in the ledger (the status check counts it). */
    private val onUnrecordable: () -> Unit = {},
    private val wake: WakePort = object : WakePort {
        override fun acquire() = Unit
        override fun release() = Unit
    },
    /** The wait before attempt [attempt] + 1 of a write that failed. */
    private val retryPause: suspend (attempt: Int) -> Unit = { attempt -> delay(minOf(60_000L, 1_000L shl minOf(attempt, 6))) },
) {
    /** This process. A firing in the ledger with another session was left by a process that died. */
    val session: String = java.util.UUID.randomUUID().toString()

    private class Task(val request: RunRequest) {
        val queued = CompletableDeferred<Unit>()

        /** The QUEUED write failed: the run must not start. */
        @Volatile
        var unqueued = false

        /** The macro was deleted while this run waited, or the firing is not in the ledger. */
        @Volatile
        var dropped = false
    }

    private class MacroQueue(val after: Job?) {
        val tasks = ArrayDeque<Task>()
        var count = 0
        var consumer: Job? = null
        var forgotten = false
    }

    private val lock = Any()
    private val queues = HashMap<String, MacroQueue>()

    /** The consumer of a queue that was forgotten while it ran: a new queue of that id waits for it. */
    private val retired = HashMap<String, Job>()
    private var activeTotal = 0

    /** Per macro: saving a record and deleting the macro's records are one after the other, never interleaved. */
    private val recordLocks = ConcurrentHashMap<String, Any>()

    private fun recordLock(macroId: String): Any = recordLocks.getOrPut(macroId) { Any() }

    /** Called whenever the number of runs in flight or waiting changes. */
    @Volatile
    var onActivity: () -> Unit = {}

    fun activeRuns(): Int = synchronized(lock) { activeTotal }

    internal fun retiredCount(): Int = synchronized(lock) { retired.size }

    /** Queues a run. A request that is not a dry run must name a firing the ledger has accepted. */
    fun submit(request: RunRequest): Submission {
        val id = request.macroId
        val task = Task(request)
        val accepted = synchronized(lock) {
            val queue = queues.getOrPut(id) { MacroQueue(retired.remove(id)?.takeIf { it.isActive }) }
            if (queue.count >= maxPending) false
            else {
                queue.count++
                queue.tasks.addLast(task)
                activeTotal++
                // Inside the lock: a forget() between "accepted" and acquire would release before this acquire and leave the lock held.
                wake.acquire()
                if (queue.consumer == null) queue.consumer = scope.launch(io) { consume(id, queue) }
                true
            }
        }
        if (!accepted) {
            val recorded = if (request.dryRun) Job().apply { complete() } else {
                finishWith(request.context.runId, RunKind.DROPPED, messages.queueFull(maxPending))
            }
            return Submission(false, recorded)
        }
        onActivity()
        val recorded = scope.launch(io) {
            try {
                if (!request.dryRun) {
                    try {
                        // Under the macro's record lock: a deletion is either all before or all after this step.
                        val advanced = synchronized(recordLock(id)) {
                            ledger.transact({ it.advance(request.context.runId, Stage.QUEUED)?.let { s -> s to true } ?: (it to false) })
                        }
                        if (!advanced) {
                            // Not in the ledger (its macro was deleted) or past this stage: it is not ours to run.
                            task.dropped = true
                        }
                    } catch (failure: IOException) {
                        LOGGER.warning("대기 단계를 장부에 쓰지 못했습니다: ${request.context.runId}: ${failure.message}")
                        onWriteFailed()
                        task.unqueued = true
                    }
                }
            } finally {
                task.queued.complete(Unit)
            }
        }
        return Submission(true, recorded)
    }

    private suspend fun consume(id: String, queue: MacroQueue) {
        queue.after?.join()
        while (true) {
            val task = synchronized(lock) {
                val next = queue.tasks.removeFirstOrNull()
                if (next == null) {
                    queue.consumer = null
                    if (queues[id] === queue) queues.remove(id)
                }
                next
            } ?: return
            try {
                task.queued.await()
                runOne(task, queue)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // Whatever went wrong in one run must neither stop the queue nor end the process.
                LOGGER.severe("실행 중 예기치 못한 오류: $id: ${failure.javaClass.simpleName}")
                runCatching { unexpected(task) }
            } finally {
                synchronized(lock) {
                    queue.count--
                    activeTotal--
                }
                wake.release()
                onActivity()
            }
        }
    }

    private suspend fun runOne(task: Task, queue: MacroQueue) {
        val request = task.request
        val firingId = request.context.runId
        if (task.dropped || synchronized(lock) { queue.forgotten }) return
        if (task.unqueued) {
            finishWith(firingId, RunKind.NOT_STARTED, messages.notStartedJournal())
            return
        }
        val loaded = request.macro?.let { LoadResult.Loaded(it) } ?: macros.loadResult(request.macroId)
        val macro = when (loaded) {
            is LoadResult.Loaded -> loaded.macro
            is LoadResult.Broken -> {
                if (!request.dryRun) finishWith(firingId, RunKind.NOT_STARTED, messages.notStarted(loaded.broken.reason, loaded.broken.detail))
                return
            }
            LoadResult.Missing -> {
                if (!request.dryRun) finishWith(firingId, RunKind.NOT_STARTED, messages.notStarted(null, null))
                return
            }
        }
        // Checked here, where every real run (screen, trigger, widget, tile, queued) passes just before it starts.
        if (!request.dryRun && marketDenied(request.macroId)) {
            finishWith(firingId, RunKind.NOT_STARTED, messages.notStartedMarketDenied())
            return
        }
        val yamlHash = hashOf(macro.yaml)
        if (!request.dryRun) {
            // No RUNNING on disk, no effects: a run that cannot be found again after a crash does not start. What is
            // about to run (version, text) goes with it, so a record made again later says what really ran. Under the
            // record lock: a deletion that begins is never seen half way.
            val running = try {
                synchronized(recordLock(request.macroId)) {
                    ledger.transact({ it.advance(firingId, Stage.RUNNING, yamlHash, macro.document.metadata.version)?.let { s -> s to true } ?: (it to false) })
                }
            } catch (failure: IOException) {
                LOGGER.warning("실행 단계를 장부에 쓰지 못해 실행하지 않습니다: $firingId: ${failure.message}")
                onWriteFailed()
                finishWith(firingId, RunKind.NOT_STARTED, messages.notStartedJournal())
                return
            }
            // Refused: the macro was deleted (and maybe made again) since this firing was accepted, or its deletion is
            // past the file (it is not coming back). No run, no record.
            if (!running) return
        }
        // `call` does not find a macro that came from the market (blocked, waiting, or not): its steps would run with the caller's HTTP rules.
        val executor = executorFor(MacroLookup { id -> if (marketDenied(id) || marketMacro(id)) null else macros.load(id)?.document })
        val started = clock()
        var completed: RunRecord? = null
        var failure: Throwable? = null
        try {
            // The macro's id travels with the run, so the HTTP handler can hold a market macro to the stricter rules.
            withContext(RunningMacro(request.macroId)) { executor.run(macro.document, request.context) { completed = it } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (thrown: Throwable) {
            failure = thrown
        } finally {
            val record = completed ?: failure?.let {
                LOGGER.severe("실행이 예외로 끝났습니다: ${request.macroId}: ${it.javaClass.simpleName}")
                RunRecord(
                    firingId, request.macroId, macro.document.metadata.version, request.trigger.typeId, started, clock(),
                    RunStatus.FAILED, emptyList(), request.dryRun, messages.unexpectedFailure(),
                )
            }
            record?.let {
                withContext(NonCancellable) {
                    if (request.dryRun) saveDryRun(it, yamlHash, queue) else complete(firingId, it, yamlHash, RunKind.NORMAL)
                }
            }
        }
    }

    private suspend fun unexpected(task: Task) {
        if (!task.request.dryRun) finishWith(task.request.context.runId, RunKind.NORMAL, messages.unexpectedFailure())
    }

    /** A dry run has no firing: its record is written once, unless the macro was deleted meanwhile. */
    private suspend fun saveDryRun(record: RunRecord, yamlHash: String, queue: MacroQueue) {
        val saved = try {
            synchronized(recordLock(record.macroId)) {
                if (synchronized(lock) { queue.forgotten } || record.macroId in ledger.current()?.deleting.orEmpty() ||
                    macros.idsOnDisk()?.contains(record.macroId) == false) null
                else runs.saveIfAbsent(record.withoutHttpRequestPayloads(), yamlHash, RunKind.NORMAL)
            }
        } catch (failure: IOException) {
            LOGGER.warning("실행 기록을 저장하지 못했습니다: ${record.macroId}: ${failure.message}")
            onWriteFailed()
            null
        }
        if (saved == SaveResult.SAVED) onRecorded(record.macroId, record.triggerType)
    }

    // ---- the end of a firing -------------------------------------------------------------------

    /**
     * A firing that ends without a run of its actions ([kind]: not started, dropped, missed, interrupted, or an
     * unexpected failure) gets [message] as its record. Returns the job that finishes it; its first attempts run before this returns.
     */
    fun finishWith(firingId: String, kind: RunKind, message: String, version: String? = null): Job {
        val firing = ledger.current()?.firings?.get(firingId) ?: return Job().apply { complete() }
        val now = clock()
        val started = if (kind == RunKind.INTERRUPTED) Instant.ofEpochMilli(firing.arrivedAtMillis) else now
        val record = RunRecord(firingId, firing.macroId, version ?: firing.macroVersion, firing.typeId, started, now, RunStatus.FAILED, emptyList(), false, message)
        return complete(firingId, record, firing.yamlHash, kind)
    }

    /**
     * DONE with the outcome, then the record, then out of the ledger. Each step is tried again after a pause
     * until it succeeds; the first attempts run before this returns (the job starts undispatched).
     */
    private fun complete(firingId: String, record: RunRecord, yamlHash: String?, kind: RunKind): Job =
        scope.launch(io, start = CoroutineStart.UNDISPATCHED) {
            val outcome = Outcome(kind, record.status, record.startedAt.toEpochMilli(), record.endedAt.toEpochMilli(), record.errorMessage?.take(REASON_CHARS))
            val done = retrying("결과") {
                ledger.transact({ state ->
                    val firing = state.firings[firingId]
                    // "Dropped" means the actions did not run. A request for a firing that already runs (a second submit
                    // of it into a full queue) must not turn it into one; it ends with the run it is.
                    val next = if (kind == RunKind.DROPPED && firing != null && firing.stage >= Stage.RUNNING) null else state.finish(firingId, outcome)
                    // True only when the firing is now DONE and wants its record; a deleted macro's firing left instead.
                    (next ?: state) to (next != null && firing?.orphaned == false)
                })
            }
            if (done) settle(firingId, record, yamlHash, kind)
        }

    /** The firing is DONE in the ledger: its record, then it leaves. Also the way a restart finishes a DONE firing it found. */
    private suspend fun settle(firingId: String, record: RunRecord, yamlHash: String?, kind: RunKind) {
        // Read before the firing leaves the ledger.
        val source = ledger.current()?.firings?.get(firingId)?.source
        val saved = retrying("기록") { saveRecord(firingId, record, yamlHash, kind) }
        if (saved == Saved.CANNOT) {
            // Not removed: an accepted outcome never leaves without its record. The status check counts it.
            onUnrecordable()
            return
        }
        retrying("정리") { ledger.transact({ (it.remove(firingId) ?: it) to Unit }) }
        if (saved == Saved.SAVED) {
            onRecorded(record.macroId, record.triggerType)
            try {
                onRecordSaved(record, kind, source)
            } catch (failure: RuntimeException) {
                LOGGER.warning("실행 알림을 처리하지 못했습니다: ${failure.javaClass.simpleName}")
            }
        }
    }

    private enum class Saved { SAVED, THERE_ALREADY, NO_RECORD, CANNOT }

    /**
     * Saves the record of a firing that is still in the ledger, under the macro's record lock, so a deletion
     * either comes first (the firing is gone: no record) or after (it removes the record). No record for a macro
     * confirmed absent or being deleted; an unknown inventory still saves.
     */
    private fun saveRecord(firingId: String, record: RunRecord, yamlHash: String?, kind: RunKind): Saved =
        synchronized(recordLock(record.macroId)) {
            val state = ledger.current()
            val firing = state?.firings?.get(firingId)
            if (firing == null || firing.orphaned || record.macroId in state.deleting || macros.idsOnDisk()?.contains(record.macroId) == false) Saved.NO_RECORD
            else try {
                if (runs.saveIfAbsent(record.withoutHttpRequestPayloads(), yamlHash, kind) == SaveResult.SAVED) Saved.SAVED else Saved.THERE_ALREADY
            } catch (failure: IllegalArgumentException) {
                // Not reachable for an accepted firing (its ids are checked on acceptance); never a silent removal.
                LOGGER.severe("기록할 수 없는 발동입니다: $firingId")
                Saved.CANNOT
            }
        }

    private suspend fun <T> retrying(step: String, block: () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (failure: IOException) {
                LOGGER.warning("발동을 마무리하지 못했습니다($step). 잠시 뒤 다시 시도합니다: ${failure.message}")
                if (attempt == 0) onWriteFailed()
                retryPause(attempt++)
            }
        }
    }

    // ---- start and deletion --------------------------------------------------------------------

    /**
     * Run once at a start, before anything of this process is submitted: every firing another process left
     * ([Firing.session] differs) is finished without running anything. DONE: its record is made from the outcome
     * (the step records died with that process). RUNNING: interrupted, may have run. ARRIVED or QUEUED: not
     * started. A firing of a deleted macro, or one deleted while it ran, leaves without a record. [liveMacroIds]
     * must be known: with an unknown inventory nothing is settled.
     */
    fun recover(liveMacroIds: Set<String>) {
        val state = ledger.current() ?: return
        // A macro whose deletion is going on: the deletion's last transition removes every firing of it, so nothing is
        // left to settle here. A provisional boot firing waits for its file (settled at every plan application).
        val left = state.firings.values.filter { it.session != session && it.macroId !in state.deleting && !it.provisional }
        for (firing in left.sortedBy { it.arrivedAtMillis }) {
            when {
                firing.orphaned || firing.macroId !in liveMacroIds -> scope.launch(io, start = CoroutineStart.UNDISPATCHED) {
                    retrying("정리") { ledger.transact({ (it.remove(firing.id) ?: it) to Unit }) }
                }
                firing.stage == Stage.DONE -> scope.launch(io, start = CoroutineStart.UNDISPATCHED) {
                    val outcome = checkNotNull(firing.outcome)
                    settle(firing.id, recordFrom(firing, outcome), firing.yamlHash, outcome.kind)
                }
                firing.stage == Stage.RUNNING -> finishWith(firing.id, RunKind.INTERRUPTED, messages.interrupted(true))
                firing.stage == Stage.QUEUED -> finishWith(firing.id, RunKind.NOT_STARTED, messages.interrupted(false))
                else -> finishWith(firing.id, RunKind.NOT_STARTED, messages.notStartedArrived())
            }
        }
    }

    /** The record of a DONE firing whose process died before saving it: what the ledger kept, and a note that the steps are lost. */
    private fun recordFrom(firing: Firing, outcome: Outcome): RunRecord {
        val reason = if (outcome.kind == RunKind.NORMAL) listOfNotNull(outcome.reason, messages.detailLost()).joinToString(" ") else outcome.reason
        return RunRecord(
            firing.id, firing.macroId, firing.macroVersion, firing.typeId, Instant.ofEpochMilli(outcome.startedAtMillis),
            Instant.ofEpochMilli(outcome.endedAtMillis), outcome.status, emptyList(), false, reason,
        )
    }

    /** Finishes a firing that is DONE in the ledger already (an overdue alarm claimed as missed): record, then out. */
    fun settleDone(firingId: String): Job {
        val firing = ledger.current()?.firings?.get(firingId)
        val outcome = firing?.outcome ?: return Job().apply { complete() }
        return scope.launch(io, start = CoroutineStart.UNDISPATCHED) { settle(firingId, recordFrom(firing, outcome), null, outcome.kind) }
    }

    /**
     * Deletes a macro in steps the ledger knows, all under the macro's record lock: (1) the deletion is written
     * as begun; from then on the macro is deleted as far as everything else is concerned (its firings are neither
     * accepted nor started nor recorded, its queue is dropped) and the deletion is never taken back; (2) the file
     * goes; (3) its records go; (4) one transition takes its slots and the firings that did not start, moves its
     * generation on and ends the deletion. A failure of (2) or (3) is tried again after a pause, in this process
     * until it works and at every start ([resumeDeletions]); until then the id cannot be made again.
     * [slotsGone] runs under the ledger lock right after (4) with the keys of the slots that went. A deletion that
     * is going on already is left alone. Throws [IOException] when (1) failed (nothing was deleted) and
     * [DeletionPending] when (2) or (3) failed (the deletion goes on by itself).
     */
    fun deleteMacro(macroId: String, slotsGone: (List<String>) -> Unit = {}) {
        synchronized(recordLock(macroId)) {
            val begun = ledger.transact({ if (macroId in it.deleting) it to false else it.beginDeletion(macroId) to true })
            if (begun) proceed(macroId, slotsGone)
        }
    }

    /** The deletion of [macroId] began and has not ended: its file or records are still there, so the id is not free yet. */
    class DeletionPending(macroId: String) : IOException("삭제가 아직 끝나지 않았습니다: $macroId")

    /** Steps (2) to (4) for a deletion the ledger has begun; the record lock is held. */
    private fun proceed(macroId: String, slotsGone: (List<String>) -> Unit) {
        forget(macroId)
        try {
            finishDeletion(macroId, slotsGone)
        } catch (failure: IOException) {
            LOGGER.warning("삭제를 끝내지 못했습니다. 잠시 뒤 다시 시도합니다: $macroId: ${failure.message}")
            onWriteFailed()
            scope.launch(io) { retrying("삭제") { synchronized(recordLock(macroId)) { finishDeletion(macroId, slotsGone) } } }
            throw DeletionPending(macroId)
        }
    }

    private fun finishDeletion(macroId: String, slotsGone: (List<String>) -> Unit) {
        if (macroId !in ledger.current()?.deleting.orEmpty()) return
        try {
            macros.delete(macroId)
        } catch (failure: RuntimeException) {
            throw IOException("매크로 파일을 지울 수 없습니다.", failure)
        }
        deleteQueued(macroId)
        runs.deleteMacro(macroId)
        forgetLaunchers(macroId)
        ledger.transact({ state -> state.forgetMacro(macroId, session) to state.slots.values.filter { it.macroId == macroId }.map { it.key } }) { _, keys ->
            slotsGone(keys)
        }
    }

    /**
     * At a start, before anything else is settled: deletions a process left half done are finished. What cannot
     * be finished now is tried again after a pause; the macro stays deleted meanwhile.
     */
    fun resumeDeletions(slotsGone: (List<String>) -> Unit = {}) {
        for (macroId in ledger.current()?.deleting?.keys.orEmpty()) {
            try {
                synchronized(recordLock(macroId)) { proceed(macroId, slotsGone) }
            } catch (pending: DeletionPending) {
                LOGGER.warning("남은 삭제를 아직 끝내지 못했습니다: $macroId")
            }
        }
    }

    /**
     * Drops the queue of a deleted macro: waiting runs do not start. A run that is going on finishes without a
     * record (its firing is orphaned in the ledger). A macro made again under the same id gets a new queue that
     * starts only after the old consumer is gone, and the old runs never touch its count.
     */
    private fun forget(macroId: String) {
        var dropped = emptyList<Task>()
        var retiredJob: Job? = null
        synchronized(lock) {
            val queue = queues.remove(macroId) ?: return@synchronized
            queue.forgotten = true
            dropped = queue.tasks.toList()
            dropped.forEach { it.dropped = true }
            queue.tasks.clear()
            queue.count -= dropped.size
            activeTotal -= dropped.size
            queue.consumer?.let { retired[macroId] = it; retiredJob = it }
        }
        // After the lock: a consumer that is already finished runs this at once and removes itself.
        retiredJob?.invokeOnCompletion {
            synchronized(lock) { if (retired[macroId] === retiredJob) retired.remove(macroId) }
        }
        dropped.forEach { _ -> wake.release() }
        if (dropped.isNotEmpty()) onActivity()
    }

    private companion object {
        val LOGGER: Logger = Logger.getLogger(RunPipeline::class.java.name)
        const val REASON_CHARS = 300
    }
}
