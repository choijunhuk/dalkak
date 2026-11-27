package app.dalkak.runtime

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
    fun missedWhileOff(): String
    fun notStartedJournal(): String
    fun notStartedTriggerChanged(): String
    fun notStartedArrived(): String
    fun unexpectedFailure(): String

    /** Added to a record made again from the ledger after a restart: the step records were lost with the process. */
    fun detailLost(): String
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
    /** Called when a ledger or record write failed (once per step that is then tried again). */
    private val onWriteFailed: () -> Unit = {},
    private val wake: WakePort = object : WakePort {
        override fun acquire() = Unit
        override fun release() = Unit
    },
    /** The wait before attempt [attempt] + 1 of a write that failed. */
    private val retryPause: suspend (attempt: Int) -> Unit = { attempt -> delay(minOf(60_000L, 1_000L shl minOf(attempt, 6))) },
) {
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
                        if (!ledger.transact({ it.advance(request.context.runId, Stage.QUEUED)?.let { s -> s to true } ?: (it to false) })) {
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
        val yamlHash = hashOf(macro.yaml)
        if (!request.dryRun) {
            // No RUNNING on disk, no effects: a run that cannot be found again after a crash does not start.
            val running = try {
                ledger.transact({ it.advance(firingId, Stage.RUNNING, yamlHash)?.let { s -> s to true } ?: (it to false) })
            } catch (failure: IOException) {
                LOGGER.warning("실행 단계를 장부에 쓰지 못해 실행하지 않습니다: $firingId: ${failure.message}")
                onWriteFailed()
                finishWith(firingId, RunKind.NOT_STARTED, messages.notStartedJournal())
                return
            }
            // Refused: the macro was deleted (and maybe made again) since this firing was accepted. No run, no record.
            if (!running) return
        }
        val executor = executorFor(MacroLookup { macros.load(it)?.document })
        val started = clock()
        var completed: RunRecord? = null
        var failure: Throwable? = null
        try {
            executor.run(macro.document, request.context) { completed = it }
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
                if (synchronized(lock) { queue.forgotten } || macros.idsOnDisk()?.contains(record.macroId) == false) null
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
    fun finishWith(firingId: String, kind: RunKind, message: String): Job {
        val firing = ledger.current()?.firings?.get(firingId) ?: return Job().apply { complete() }
        val now = clock()
        val started = if (kind == RunKind.INTERRUPTED) Instant.ofEpochMilli(firing.arrivedAtMillis) else now
        val record = RunRecord(firingId, firing.macroId, firing.macroVersion, firing.typeId, started, now, RunStatus.FAILED, emptyList(), false, message)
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
                    val next = state.finish(firingId, outcome)
                    // True only when the firing is now DONE and wants its record; a deleted macro's firing left instead.
                    (next ?: state) to (next != null && firing?.orphaned == false)
                })
            }
            if (done) settle(firingId, record, yamlHash, kind)
        }

    /** The firing is DONE in the ledger: its record, then it leaves. Also the way a restart finishes a DONE firing it found. */
    private suspend fun settle(firingId: String, record: RunRecord, yamlHash: String?, kind: RunKind) {
        val saved = retrying("기록") { saveRecord(firingId, record, yamlHash, kind) }
        retrying("정리") { ledger.transact({ (it.remove(firingId) ?: it) to Unit }) }
        if (saved == SaveResult.SAVED) onRecorded(record.macroId, record.triggerType)
    }

    /**
     * Saves the record of a firing that is still in the ledger, under the macro's record lock, so a deletion
     * either comes first (the firing is gone: no record) or after (it removes the record). Null: no record.
     */
    private fun saveRecord(firingId: String, record: RunRecord, yamlHash: String?, kind: RunKind): SaveResult? =
        synchronized(recordLock(record.macroId)) {
            val firing = ledger.current()?.firings?.get(firingId)
            if (firing == null || firing.orphaned || macros.idsOnDisk()?.contains(record.macroId) == false) null
            else try {
                runs.saveIfAbsent(record.withoutHttpRequestPayloads(), yamlHash, kind)
            } catch (failure: IllegalArgumentException) {
                LOGGER.warning("기록할 수 없는 발동입니다: $firingId")
                null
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
    fun recover(session: String, liveMacroIds: Set<String>) {
        val left = ledger.current()?.firings?.values?.filter { it.session != session }.orEmpty()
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
     * A deleted macro, as one step with the saving of its records: the ledger forgets the macro (its slots, the
     * firings that did not start, a new generation), waiting runs are dropped, then [deleteFile] and the records go.
     * [slotsGone] runs under the ledger lock right after the write, with the keys of the slots that went (their
     * alarms are cancelled there). Throws [IOException] when the ledger cannot be written; then nothing was deleted.
     */
    fun deleteMacro(macroId: String, slotsGone: (List<String>) -> Unit = {}, deleteFile: () -> Unit) {
        synchronized(recordLock(macroId)) {
            ledger.transact({ state -> state.forgetMacro(macroId) to state.slots.values.filter { it.macroId == macroId }.map { it.key } }) { _, keys ->
                slotsGone(keys)
            }
            forget(macroId)
            deleteFile()
            runs.deleteMacro(macroId)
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
