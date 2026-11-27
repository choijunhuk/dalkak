package app.dalkak.runtime

import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.MacroLookup
import app.dalkak.store.BrokenReason
import app.dalkak.store.LoadResult
import app.dalkak.store.MacroStore
import app.dalkak.store.RunKind
import app.dalkak.store.RunStore
import app.dalkak.store.SaveResult
import app.dalkak.store.StoredMacro
import app.dalkak.withoutHttpRequestPayloads
import java.io.IOException
import java.time.Instant
import java.util.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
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
}

/**
 * One request to run a macro. Manual runs pass the [macro] the editor has just saved; trigger runs
 * leave it null and the macro is read from disk when its turn comes.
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
    /** Completes once the run is on the journal (or was refused and recorded). */
    val recorded: Job,
)

const val MAX_PENDING_PER_MACRO = 10

/**
 * The part of running that belongs to neither the screen nor the service: the per-macro queue, the
 * journal that makes a run visible before it starts, the engine call and the record. The screen and
 * the triggers submit to the same instance. Nothing here is Android-specific.
 *
 * Each macro has one queue with one consumer, so runs go in the order they were submitted. A run's
 * id is the id of the firing that made it, so the record, the journal entry and the arrival mark all
 * name the same thing.
 */
class RunPipeline(
    private val scope: CoroutineScope,
    private val macros: MacroStore,
    private val runs: RunStore,
    private val journal: RunJournal,
    private val executorFor: (MacroLookup) -> Executor,
    private val messages: RunMessages,
    private val hashOf: (String) -> String,
    private val clock: () -> Instant = Instant::now,
    private val maxPending: Int = MAX_PENDING_PER_MACRO,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Called after a record for the macro is on disk. [triggerType] is what started it. */
    private val onRecorded: suspend (macroId: String, triggerType: String) -> Unit = { _, _ -> },
    /** Called when a record or journal entry could not be written. */
    private val onWriteFailed: () -> Unit = {},
    /** Called when a run has neither a journal entry nor a record: the user must be told some other way. */
    private val onUnrecordable: () -> Unit = {},
    /** Called when a run id has its final record on disk (or the macro is gone). */
    private val onSettled: (runId: String) -> Unit = {},
    private val wake: WakePort = object : WakePort {
        override fun acquire() = Unit
        override fun release() = Unit
    },
) {
    private class Task(val request: RunRequest) {
        val queued = CompletableDeferred<Unit>()

        @Volatile
        var journaled = false

        /** The macro was deleted while this run waited. */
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

    /** Called with the number of runs in flight or waiting, whenever it changes. */
    @Volatile
    var onActivity: (Int) -> Unit = {}

    fun activeRuns(): Int = synchronized(lock) { activeTotal }

    internal fun retiredCount(): Int = synchronized(lock) { retired.size }

    fun submit(request: RunRequest): Submission {
        val id = request.macroId
        val task = Task(request)
        var count = -1
        val accepted = synchronized(lock) {
            val queue = queues.getOrPut(id) { MacroQueue(retired.remove(id)?.takeIf { it.isActive }) }
            if (queue.count >= maxPending) false
            else {
                queue.count++
                queue.tasks.addLast(task)
                activeTotal++
                count = activeTotal
                // Inside the lock: a forget() between "accepted" and acquire would release before this acquire and leave the lock held.
                wake.acquire()
                if (queue.consumer == null) queue.consumer = scope.launch(io) { consume(id, queue) }
                true
            }
        }
        val recorded = CompletableDeferred<Unit>()
        if (!accepted) {
            scope.launch(io) {
                try {
                    val saved = recordSystem(
                        id, request.macro?.document?.metadata?.version ?: request.knownVersion,
                        request.trigger.typeId, RunKind.DROPPED, messages.queueFull(maxPending), request.context.runId,
                    )
                    if (!saved && !request.dryRun) onUnrecordable()
                } finally {
                    recorded.complete(Unit)
                }
            }
            return Submission(false, recorded)
        }
        onActivity(count)
        scope.launch(io) {
            try {
                if (!request.dryRun) task.journaled = journalWrite(request, RunJournal.Stage.QUEUED)
                // A macro deleted in the meantime must not get its entry back.
                if (task.dropped) runCatching { journal.finish(request.context.runId) }
            } finally {
                task.queued.complete(Unit)
                recorded.complete(Unit)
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
            var activity = 0
            try {
                task.queued.await()
                runOne(task, queue)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // Whatever went wrong in one run must neither stop the queue nor end the process.
                LOGGER.severe("실행 중 예기치 못한 오류: $id: ${failure.javaClass.simpleName}")
                runCatching { recordUnexpected(task) }
            } finally {
                activity = synchronized(lock) {
                    queue.count--
                    activeTotal--
                    activeTotal
                }
                wake.release()
                onActivity(activity)
            }
        }
    }

    private suspend fun runOne(task: Task, queue: MacroQueue) {
        val request = task.request
        val id = request.macroId
        if (isDropped(task, queue)) return dropUnstarted(task)
        if (!request.dryRun) {
            val known = try {
                hasRecord(id, request.context.runId)
            } catch (failure: IOException) {
                // "Unknown" is not "none": nothing runs, the journal entry stays and the next start settles it.
                LOGGER.warning("기록이 있는지 확인하지 못해 실행하지 않습니다: $id ${request.context.runId}: ${failure.message}")
                onWriteFailed()
                return
            }
            if (known) {
                // The firing already has its final record (for example "not started"): running now would contradict it.
                LOGGER.warning("이미 기록이 있는 발동이라 실행하지 않습니다: $id ${request.context.runId}")
                runCatching { journal.finish(request.context.runId) }
                onSettled(request.context.runId)
                return
            }
        }
        val loaded = request.macro?.let { LoadResult.Loaded(it) } ?: macros.loadResult(id)
        // After the macro was read: a deletion that came in between has marked the queue, so a request made
        // for the old macro never runs against one made again under the same id.
        if (!claimStart(task, queue)) return dropUnstarted(task)
        val macro = when (loaded) {
            is LoadResult.Loaded -> loaded.macro
            is LoadResult.Broken -> {
                finishUnstarted(task, messages.notStarted(loaded.broken.reason, loaded.broken.detail))
                return
            }
            LoadResult.Missing -> {
                finishUnstarted(task, messages.notStarted(null, null))
                return
            }
        }
        if (!request.dryRun) {
            // No journal entry, no effects: a run that cannot be found again after a crash does not start.
            if (!journalWrite(request, RunJournal.Stage.RUNNING, macro)) {
                finishUnstarted(task, messages.notStartedJournal())
                return
            }
            task.journaled = true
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
                LOGGER.severe("실행이 예외로 끝났습니다: $id: ${it.javaClass.simpleName}")
                RunRecord(
                    request.context.runId, id, macro.document.metadata.version, request.trigger.typeId, started, clock(),
                    RunStatus.FAILED, emptyList(), request.dryRun, messages.unexpectedFailure(),
                )
            }
            record?.let { withContext(NonCancellable) { persist(task, queue, it, macro) } }
        }
    }

    private fun isDropped(task: Task, queue: MacroQueue): Boolean = synchronized(lock) { task.dropped || queue.forgotten }

    /**
     * One step with [forget]: either this run starts (and from then on keeps its journal entry until its result is
     * settled, whatever [forget] does) or it is dropped. Called after the macro was read.
     */
    private fun claimStart(task: Task, queue: MacroQueue): Boolean = synchronized(lock) { !(task.dropped || queue.forgotten) }

    /** A request of a deleted macro that had not started: no run, no record; its entry and mark go. */
    private fun dropUnstarted(task: Task) {
        val runId = task.request.context.runId
        runCatching { journal.finish(runId) }
        onSettled(runId)
    }

    private suspend fun persist(task: Task, queue: MacroQueue, record: RunRecord, macro: StoredMacro) {
        val request = task.request
        val live = synchronized(lock) { !queue.forgotten }
        var stored = SaveResult.SAVED
        try {
            if (live) stored = runs.saveIfAbsent(record.withoutHttpRequestPayloads(), hashOf(macro.yaml), RunKind.NORMAL)
        } catch (failure: IOException) {
            // The journal entry stays, so the next start still says this run did not finish cleanly.
            LOGGER.warning("실행 기록을 저장하지 못했습니다: ${request.macroId}: ${failure.message}")
            onWriteFailed()
            if (!task.journaled && !request.dryRun) onUnrecordable()
            return
        }
        if (!request.dryRun) {
            try {
                journal.finish(record.id)
            } catch (failure: IOException) {
                // The record is there; the next start finds the entry has a record and only removes it.
                LOGGER.warning("실행 일지를 지우지 못했습니다: ${record.id}")
            }
        }
        onSettled(record.id)
        if (stored == SaveResult.ALREADY_EXISTED) {
            // The firing already has a record; a second one would break "one record per firing". The result is dropped.
            LOGGER.warning("이미 기록이 있어 실행 결과를 버립니다: ${request.macroId} ${record.id}")
            return
        }
        if (live) onRecorded(request.macroId, request.trigger.typeId)
    }

    private suspend fun finishUnstarted(task: Task, message: String) {
        val request = task.request
        val saved = recordSystem(
            request.macroId, request.knownVersion ?: request.macro?.document?.metadata?.version, request.trigger.typeId,
            RunKind.NOT_STARTED, message, request.context.runId,
        )
        if (!saved) {
            if (!task.journaled && !request.dryRun) onUnrecordable()
            return
        }
        // The record is confirmed; only now may the journal entry go.
        if (!request.dryRun) runCatching { journal.finish(request.context.runId) }
    }

    private suspend fun recordUnexpected(task: Task) {
        val request = task.request
        val saved = recordSystem(
            request.macroId, request.knownVersion ?: request.macro?.document?.metadata?.version, request.trigger.typeId,
            RunKind.NORMAL, messages.unexpectedFailure(), request.context.runId,
        )
        if (saved && !request.dryRun) runCatching { journal.finish(request.context.runId) }
        if (!saved && !task.journaled && !request.dryRun) onUnrecordable()
    }

    /**
     * Writes a record for something that happened to a trigger without a run: not started, dropped,
     * missed. [runId] is the firing's id; when it already has a record nothing is written twice.
     * Returns false when the record could not be written. The macro's version is "?" when unknown.
     */
    suspend fun recordSystem(
        macroId: String,
        version: String?,
        triggerType: String,
        kind: RunKind,
        message: String,
        runId: String = java.util.UUID.randomUUID().toString(),
    ): Boolean {
        run {
            val now = clock()
            val record = RunRecord(runId, macroId, version ?: "?", triggerType, now, now, RunStatus.FAILED, emptyList(), false, message)
            val result = try {
                withContext(NonCancellable) { runs.saveIfAbsent(record, null, kind) }
            } catch (failure: IOException) {
                LOGGER.warning("실행 기록을 저장하지 못했습니다: $macroId: ${failure.message}")
                onWriteFailed()
                return false
            } catch (failure: IllegalArgumentException) {
                LOGGER.warning("실행 기록을 저장하지 못했습니다: $macroId")
                return false
            }
            if (result == SaveResult.SAVED) onRecorded(macroId, triggerType)
        }
        onSettled(runId)
        return true
    }

    /** Throws [IOException] when the folder cannot be listed: "unknown" must not be read as "none". */
    private fun hasRecord(macroId: String, runId: String): Boolean = try {
        runs.has(macroId, runId)
    } catch (failure: IllegalArgumentException) {
        false
    }

    /** What the journal holds, in three kinds (see [RunJournal.Scan]). Throws [IOException] when the folder cannot be read. */
    fun journalScan(): RunJournal.Scan = journal.scan()

    /** Removes a journal file (an entry or a damaged file) by run id. */
    fun journalFinish(runId: String) = journal.finish(runId)

    private fun journalWrite(request: RunRequest, stage: RunJournal.Stage, macro: StoredMacro? = request.macro): Boolean {
        val version = macro?.document?.metadata?.version ?: request.knownVersion ?: "?"
        return try {
            journal.write(
                RunJournal.Entry(
                    request.context.runId, request.macroId, version, request.trigger.typeId, clock(), stage,
                    macro?.let { hashOf(it.yaml) },
                ),
            )
            true
        } catch (failure: IOException) {
            LOGGER.warning("실행 일지를 쓰지 못했습니다: ${request.macroId}: ${failure.message}")
            onWriteFailed()
            false
        }
    }

    /**
     * A deleted macro: waiting runs are dropped with their journal entries. A run that is going on
     * finishes without a record. A macro made again under the same id gets a new queue that starts
     * only after the old consumer is gone, and the old runs never touch its count.
     */
    fun forget(macroId: String) {
        var dropped = emptyList<Task>()
        var activity = 0
        var retiredJob: Job? = null
        synchronized(lock) {
            val queue = queues.remove(macroId) ?: return@synchronized
            queue.forgotten = true
            dropped = queue.tasks.toList()
            dropped.forEach { it.dropped = true }
            // A task the consumer already holds is not in the queue: it sees the mark on the queue ([claimStart]) and drops itself.
            queue.tasks.clear()
            queue.count -= dropped.size
            activeTotal -= dropped.size
            queue.consumer?.let { retired[macroId] = it; retiredJob = it }
            activity = activeTotal
        }
        // After the lock: a consumer that is already finished runs this at once and removes itself.
        retiredJob?.invokeOnCompletion {
            synchronized(lock) { if (retired[macroId] === retiredJob) retired.remove(macroId) }
        }
        dropped.forEach {
            wake.release()
            runCatching { journal.finish(it.request.context.runId) }
            onSettled(it.request.context.runId)
        }
        if (dropped.isNotEmpty()) onActivity(activity)
        // The journal entries of runs that already started stay: they go when the run's result is settled.
        // "One record per firing" is the rule for living macros. Deleting a macro deletes its records (M2b), so a run
        // that was going on when the macro was deleted ends without one; its journal entry goes with it.
    }

    /**
     * Run at process start before anything is submitted: every journal entry still on disk is a run
     * that never reached its final record. Each becomes an INTERRUPTED record (unless its final
     * record was written and only the cleanup was missed). Returns the macro ids that got a record.
     * An entry of a macro that was deleted goes without a record: "one record per firing" is the rule for
     * living macros, and deleting a macro deletes its records (M2b).
     * Throws [IOException] when the journal folder cannot be read: nothing is recovered then, and the
     * caller must not settle anything else.
     */
    fun recoverInterrupted(liveMacroIds: Set<String>?): Set<String> {
        val recovered = mutableSetOf<String>()
        for (entry in journal.list()) {
            try {
                val gone = liveMacroIds != null && entry.macroId !in liveMacroIds
                if (!gone) {
                    val now = clock()
                    val result = runs.saveIfAbsent(
                        RunRecord(
                            entry.runId, entry.macroId, entry.macroVersion, entry.triggerType, entry.acceptedAt, now,
                            RunStatus.FAILED, emptyList(), false,
                            messages.interrupted(entry.stage == RunJournal.Stage.RUNNING),
                        ),
                        entry.yamlHash, RunKind.INTERRUPTED,
                    )
                    if (result == SaveResult.SAVED) recovered += entry.macroId
                }
                journal.finish(entry.runId)
                onSettled(entry.runId)
            } catch (failure: IOException) {
                LOGGER.warning("중단된 실행을 확정하지 못했습니다. 다음 시작에 다시 시도합니다: ${entry.runId}")
            } catch (failure: IllegalArgumentException) {
                LOGGER.warning("중단된 실행을 확정하지 못했습니다: ${entry.runId}")
            }
        }
        return recovered
    }

    private companion object {
        val LOGGER: Logger = Logger.getLogger(RunPipeline::class.java.name)
    }
}
