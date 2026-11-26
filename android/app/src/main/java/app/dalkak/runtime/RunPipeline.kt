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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The words of the records the app writes itself. The app fills them from resources; tests use plain text. */
interface RunMessages {
    fun interrupted(wasRunning: Boolean): String
    fun notStarted(reason: BrokenReason?, detail: String?): String
    fun queueFull(limit: Int): String
    fun tooOften(): String
    fun missedWhileOff(): String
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
) {
    private val lock = Any()
    private val queues = HashMap<String, Mutex>()
    private val pending = HashMap<String, Int>()

    fun submit(request: RunRequest): Submission {
        val id = request.macroId
        val queue = synchronized(lock) {
            val count = pending[id] ?: 0
            if (count >= maxPending) null
            else {
                pending[id] = count + 1
                queues.getOrPut(id) { Mutex() }
            }
        }
        val recorded = CompletableDeferred<Unit>()
        if (queue == null) {
            scope.launch(io) {
                try {
                    recordSystem(id, request.macro?.document?.metadata?.version ?: request.knownVersion,
                        request.trigger.typeId, RunKind.DROPPED, messages.queueFull(maxPending))
                } finally {
                    recorded.complete(Unit)
                }
            }
            return Submission(false, recorded)
        }
        scope.launch(io) {
            try {
                if (!request.dryRun) journalWrite(request, RunJournal.Stage.QUEUED)
                recorded.complete(Unit)
                queue.withLock {
                    if (synchronized(lock) { queues[id] } !== queue) return@withLock
                    runOne(request, queue)
                }
            } finally {
                recorded.complete(Unit)
                synchronized(lock) {
                    val left = (pending[id] ?: 1) - 1
                    if (left <= 0) pending.remove(id) else pending[id] = left
                }
            }
        }
        return Submission(true, recorded)
    }

    private suspend fun runOne(request: RunRequest, queue: Mutex) {
        val id = request.macroId
        val macro = request.macro ?: when (val result = macros.loadResult(id)) {
            is LoadResult.Loaded -> result.macro
            is LoadResult.Broken -> {
                finishUnstarted(request, result.broken.reason, result.broken.detail)
                return
            }
            LoadResult.Missing -> {
                finishUnstarted(request, null, null)
                return
            }
        }
        if (!request.dryRun) journalWrite(request, RunJournal.Stage.RUNNING, macro)
        val executor = executorFor(MacroLookup { macros.load(it)?.document })
        var completed: RunRecord? = null
        try {
            executor.run(macro.document, request.context) { completed = it }
        } finally {
            completed?.let { record -> withContext(NonCancellable) { persist(request, queue, record, macro) } }
        }
    }

    private suspend fun persist(request: RunRequest, queue: Mutex, record: RunRecord, macro: StoredMacro) {
        val live = synchronized(lock) { queues[request.macroId] } === queue
        try {
            if (live) {
                runs.save(record.withoutHttpRequestPayloads(), hashOf(macro.yaml), RunKind.NORMAL)
            }
            if (!request.dryRun) journal.finish(record.id)
        } catch (failure: IOException) {
            // The journal entry stays, so the next start still says this run did not finish cleanly.
            LOGGER.warning("실행 기록을 저장하지 못했습니다: ${request.macroId}: ${failure.message}")
            onWriteFailed()
            return
        }
        if (live) onRecorded(request.macroId, request.trigger.typeId)
    }

    private suspend fun finishUnstarted(request: RunRequest, reason: BrokenReason?, detail: String?) {
        recordSystem(
            request.macroId, request.knownVersion, request.trigger.typeId, RunKind.NOT_STARTED,
            messages.notStarted(reason, detail), request.context.runId,
        )
        if (!request.dryRun) runCatching { journal.finish(request.context.runId) }
    }

    /**
     * Writes a record for something that happened to a trigger without a run: not started, dropped,
     * missed. The macro's version is "?" when nothing better is known.
     */
    suspend fun recordSystem(
        macroId: String,
        version: String?,
        triggerType: String,
        kind: RunKind,
        message: String,
        runId: String = java.util.UUID.randomUUID().toString(),
    ) {
        val now = clock()
        val record = RunRecord(runId, macroId, version ?: "?", triggerType, now, now, RunStatus.FAILED, emptyList(), false, message)
        try {
            withContext(NonCancellable) { runs.save(record, null, kind) }
        } catch (failure: IOException) {
            LOGGER.warning("실행 기록을 저장하지 못했습니다: $macroId: ${failure.message}")
            onWriteFailed()
            return
        }
        onRecorded(macroId, triggerType)
    }

    private fun journalWrite(request: RunRequest, stage: RunJournal.Stage, macro: StoredMacro? = request.macro) {
        val version = macro?.document?.metadata?.version ?: request.knownVersion ?: "?"
        try {
            journal.write(
                RunJournal.Entry(
                    request.context.runId, request.macroId, version, request.trigger.typeId, clock(), stage,
                    macro?.let { hashOf(it.yaml) },
                ),
            )
        } catch (failure: IOException) {
            LOGGER.warning("실행 일지를 쓰지 못했습니다: ${request.macroId}: ${failure.message}")
            onWriteFailed()
        }
    }

    /** A deleted macro: stop queueing for it and drop its journal entries. */
    fun forget(macroId: String) {
        synchronized(lock) {
            queues.remove(macroId)
            pending.remove(macroId)
        }
        runCatching { journal.deleteMacro(macroId) }
    }

    /**
     * Run at process start before anything is submitted: every journal entry still on disk is a run
     * that never reached its final record. Each becomes an INTERRUPTED record (unless its final
     * record was written and only the cleanup was missed). Returns the macro ids that got a record.
     */
    fun recoverInterrupted(liveMacroIds: Set<String>?): Set<String> {
        val recovered = mutableSetOf<String>()
        for (entry in journal.list()) {
            try {
                val gone = liveMacroIds != null && entry.macroId !in liveMacroIds
                if (!gone && runs.load(entry.macroId, entry.runId) == null) {
                    val now = clock()
                    runs.save(
                        RunRecord(
                            entry.runId, entry.macroId, entry.macroVersion, entry.triggerType, entry.acceptedAt, now,
                            RunStatus.FAILED, emptyList(), false,
                            messages.interrupted(entry.stage == RunJournal.Stage.RUNNING),
                        ),
                        entry.yamlHash, RunKind.INTERRUPTED,
                    )
                    recovered += entry.macroId
                }
                journal.finish(entry.runId)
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
