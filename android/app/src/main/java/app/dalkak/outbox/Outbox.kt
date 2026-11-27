package app.dalkak.outbox

import app.dalkak.engine.spi.ActionFailure
import app.dalkak.runtime.WakePort
import java.io.IOException
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.supervisorScope

/** The device's word on whether a request can go out now. */
fun interface Connectivity {
    fun isOffline(): Boolean
}

/** A connection that could not be made or broke (DNS, refused, timed out): worth another try later. */
class NetworkFailure(message: String) : ActionFailure(message)

/** Sends a queued request and returns the HTTP status of the answer. Throws [NetworkFailure] to be tried again, any other failure ends the delivery. */
fun interface Transport {
    suspend fun send(item: OutboxItem): Int
}

class QueuedRequest(
    val macroId: String,
    val runId: String,
    val stepPath: String,
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
    val timeoutMillis: Long,
    /**
     * The delivery id, when the caller decided it before the first online attempt (it is then the `Idempotency-Key` of
     * that attempt too). Queuing an id that is waiting or ended already does nothing and returns it.
     */
    val id: String? = null,
)

class QueueRefused(val reason: Reason) : Exception(reason.name) {
    /** [GONE]: the macro is being deleted, or the run that makes the request is not alive any more. */
    enum class Reason { TOO_LARGE, FULL, STORAGE, GONE }
}

/** The pause before attempt number [attempts] + 1, after [attempts] network failures (1-based): 30 s, 2 min, 10 min, 30 min, then 1 h. */
fun retryDelayMillis(attempts: Int): Long = when {
    attempts <= 1 -> 30_000L
    attempts == 2 -> 120_000L
    attempts == 3 -> 600_000L
    attempts == 4 -> 1_800_000L
    else -> 3_600_000L
}

const val OUTBOX_MAX_BODY_BYTES = 256 * 1024
const val OUTBOX_MAX_ITEMS = 500
const val OUTBOX_RETENTION_MILLIS = 7L * 24 * 3_600_000L
private const val OFFLINE_POLL_MILLIS = 10L * 60_000L
private const val RETRY_AFTER_TROUBLE_MILLIS = 30_000L

/**
 * Requests that could not go out because the device was offline, sent later, at least once. A request leaves the
 * queue when an HTTP answer came (any status), when the retention time (7 days) ran out, or when it cannot be sent at
 * all; in each case the outcome is written next to the run's record first ([DeliveryStore]) and the file goes after.
 * An app that dies between the send and that write sends the request again, with the same `Idempotency-Key`.
 *
 * Requests of one macro go out in the order they were made, the next one only after the one before it has ended.
 * Nothing here knows Android: the network, the alarm, the clock and the notices come in through parameters.
 */
class Outbox(
    private val store: OutboxStore,
    private val results: DeliveryStore,
    private val transport: Transport,
    private val connectivity: Connectivity,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Wakes the process at that time (wall clock millis); null cancels. */
    private val alarm: (Long?) -> Unit,
    private val wake: WakePort,
    /** Ids of macros whose deletion has begun; null while that is unknown (nothing is sent then). */
    private val deleting: () -> Set<String>?,
    private val onFailed: (DeliveryResult) -> Unit = {},
    /** Called after the queue changed (not under a lock). */
    private val onChanged: () -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /**
     * True while the run [runId] of [macroId] may still put a request in the queue: its macro is not being deleted and the
     * run was not cut off by a deletion. Asked under the same lock a deletion takes.
     */
    private val admits: (macroId: String, runId: String) -> Boolean = { _, _ -> true },
) {
    private val lock = Any()
    private val passLock = Mutex()

    /** item id to macro id, for what is on disk; guarded by [lock]. */
    private val index = HashMap<String, String>()

    @Volatile
    private var loaded = false

    @Volatile
    private var count = 0

    /** The number the next request gets; guarded by [lock]. */
    private var nextSeq = 1L

    /** The send going on for a macro, so its deletion can stop it. Guarded by [lock]. */
    private val inFlight = HashMap<String, Job>()

    /** How many requests wait. The foreground service is needed while this is not zero. */
    val pending: Int get() = count

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val items = store.list()
            items.forEach { index[it.id] = it.macroId }
            nextSeq = (items.maxOfOrNull { it.seq } ?: 0L) + 1
            count = index.size
            loaded = true
        }
    }

    /** Process start: reads the queue and sends what can go. */
    fun start() {
        try {
            ensureLoaded()
        } catch (failure: IOException) {
            LOGGER.warning("전송 대기열을 읽지 못했습니다: ${failure.message}")
        }
        onChanged()
        kick()
    }

    /** True when the macro has a request in the queue: a new request of it goes behind them. */
    fun hasPending(macroId: String): Boolean {
        ensureLoaded()
        return synchronized(lock) { index.containsValue(macroId) }
    }

    /**
     * Puts a request in the queue and returns its delivery id. Throws [QueueRefused]. A request whose id is queued or
     * ended already (the step is called again after a time limit that ended it while this write was still going) is not
     * queued twice. All of it is under the lock a deletion takes: a macro being deleted, or a run it cut off, queues nothing.
     */
    fun enqueue(request: QueuedRequest): String {
        if ((request.body?.toByteArray(Charsets.UTF_8)?.size ?: 0) > OUTBOX_MAX_BODY_BYTES) throw QueueRefused(QueueRefused.Reason.TOO_LARGE)
        val id = request.id ?: newId()
        val headers = if (request.headers.keys.any { it.equals("Idempotency-Key", ignoreCase = true) }) request.headers
        else request.headers + ("Idempotency-Key" to id)
        try {
            ensureLoaded()
            synchronized(lock) {
                if (deleting()?.contains(request.macroId) != false || !admits(request.macroId, request.runId)) {
                    throw QueueRefused(QueueRefused.Reason.GONE)
                }
                if (index.containsKey(id) || results.has(request.macroId, request.runId, id)) return id
                if (index.size >= OUTBOX_MAX_ITEMS) throw QueueRefused(QueueRefused.Reason.FULL)
                val now = clock()
                val item = OutboxItem(
                    id, request.macroId, request.runId, request.stepPath, now, request.method, request.url, headers,
                    request.body, request.timeoutMillis, 0, now, seq = nextSeq,
                )
                if (!store.create(item)) throw QueueRefused(QueueRefused.Reason.STORAGE)
                nextSeq++
                index[id] = request.macroId
                count = index.size
            }
        } catch (failure: IOException) {
            throw QueueRefused(QueueRefused.Reason.STORAGE)
        }
        onChanged()
        kick()
        return id
    }

    /** Sends what is due, in the background. The wake lock is held until it is done; [done] is called then. */
    fun kick(done: () -> Unit = {}) {
        wake.acquire()
        // The lock is let go when the job ends, also when it never got to run (a scope that was cancelled).
        scope.launch(io) {
            try {
                drainNow()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                LOGGER.warning("전송 대기열 처리 중 오류: ${failure.javaClass.simpleName}")
            }
        }.invokeOnCompletion {
            wake.release()
            done()
        }
    }

    /**
     * The queue's alarm went off. The alarm that wakes the process again is set first (now + 10 minutes; the pass
     * replaces it with the real schedule when it ends), so a process taken away in the middle of a send is not left
     * without one: the alarm that rang is used up and the next would be set only after the send.
     */
    fun kickFromAlarm(done: () -> Unit) {
        alarm(clock() + OFFLINE_POLL_MILLIS)
        kick(done)
    }

    /**
     * One pass: every request that is due and first in line for its macro is sent, until none is due. Then the alarm is
     * set for the next time something is due. Passes never overlap.
     */
    suspend fun drainNow() = passLock.withLock {
        try {
            pass()
        } finally {
            reschedule()
        }
    }

    private suspend fun pass() {
        ensureLoaded()
        while (true) {
            val gone = deleting() ?: return
            val now = clock()
            val heads = store.list().filter { it.macroId !in gone }.groupBy { it.macroId }.values
                .map { it.first() }.sortedWith(compareBy({ it.seq }, { it.id }))
            val due = heads.firstOrNull { it.nextAttemptAtMillis <= now } ?: return
            if (results.has(due)) {
                // The outcome is written but the file was not removed (the app ended in between): it is not sent again.
                remove(due)
                continue
            }
            if (now - due.createdAtMillis >= OUTBOX_RETENTION_MILLIS) {
                finish(due, DeliveryState.FAILED, null, FailReason.EXPIRED)
                continue
            }
            if (connectivity.isOffline()) return
            try {
                if (!attempt(due)) return
            } catch (failure: IOException) {
                LOGGER.warning("전송 결과를 저장하지 못했습니다. 나중에 다시 시도합니다: ${failure.message}")
                return
            }
        }
    }

    /** False when the pass must stop (the send was stopped by a deletion). [head] is a listed item, without its body. */
    private suspend fun attempt(head: OutboxItem): Boolean {
        val item = store.load(head.id) ?: run {
            // Gone since the list was read, or a file that cannot be sent at all.
            if (synchronized(lock) { stillQueued(head) }) finish(head, DeliveryState.FAILED, null, FailReason.REJECTED)
            return true
        }
        var gone = false
        val outcome: Result<Int> = supervisorScope {
            // Chosen, checked and made cancellable under the lock a deletion takes: an item deleted before this point is
            // not sent, one deleted after it is stopped (see [deleteMacro]).
            val send = synchronized(lock) {
                if (!stillQueued(item) || deleting()?.contains(item.macroId) != false) null
                else async(io) { transport.send(item) }.also { inFlight[item.macroId] = it }
            }
            if (send == null) {
                gone = true
                return@supervisorScope null
            }
            try {
                Result.success(send.await())
            } catch (cancelled: CancellationException) {
                // Stopped by the macro's deletion: this pass is still alive. Otherwise the pass itself was cancelled.
                if (!currentCoroutineContext().isActive) throw cancelled
                return@supervisorScope null
            } catch (failure: Exception) {
                Result.failure(failure)
            } finally {
                synchronized(lock) { if (inFlight[item.macroId] === send) inFlight.remove(item.macroId) }
            }
        } ?: return gone
        val failure = outcome.exceptionOrNull()
        when {
            failure == null -> finish(item, DeliveryState.DELIVERED, outcome.getOrThrow(), null)
            failure is NetworkFailure -> {
                val attempts = item.attempts + 1
                // Under the lock a deletion takes: a request deleted while it was out is not written back.
                val updated = synchronized(lock) {
                    if (!stillQueued(item) || deleting()?.contains(item.macroId) != false) false
                    else {
                        store.update(
                            item.copy(attempts = attempts, nextAttemptAtMillis = clock() + retryDelayMillis(attempts), lastResult = "network"),
                        )
                        true
                    }
                }
                if (updated) onChanged()
            }
            else -> finish(item, DeliveryState.FAILED, null, FailReason.REJECTED)
        }
        return true
    }

    /** Callers hold [lock]. */
    private fun stillQueued(item: OutboxItem): Boolean = index.containsKey(item.id) && store.exists(item.id)

    /**
     * The outcome first, then the file, both under the lock a macro's deletion takes: a macro deleted while its request
     * was out gets no outcome and no file back.
     */
    private fun finish(item: OutboxItem, state: DeliveryState, status: Int?, reason: FailReason?) {
        val result = DeliveryResult(
            item.id, item.macroId, item.runId, item.stepPath, item.method, item.host, state, status, reason,
            item.attempts + if (state == DeliveryState.DELIVERED) 1 else 0, item.createdAtMillis, clock(),
        )
        val done = synchronized(lock) {
            if (!stillQueued(item) || deleting()?.contains(item.macroId) != false) false
            else {
                results.write(result)
                dropFile(item)
                true
            }
        }
        if (!done) return
        onChanged()
        if (state == DeliveryState.FAILED) onFailed(result)
    }

    /** Callers hold [lock]. */
    private fun dropFile(item: OutboxItem) {
        store.delete(item.id)
        index.remove(item.id)
        count = index.size
    }

    /** An item whose outcome is already written: only the file is left to remove. */
    private fun remove(item: OutboxItem) {
        synchronized(lock) { dropFile(item) }
        onChanged()
    }

    private fun reschedule() {
        try {
            val items = store.list()
            if (items.isEmpty()) {
                alarm(null)
                return
            }
            val now = clock()
            val next = items.groupBy { it.macroId }.values.minOf { it.first().nextAttemptAtMillis }
            alarm(
                when {
                    connectivity.isOffline() -> now + OFFLINE_POLL_MILLIS
                    next <= now -> now + RETRY_AFTER_TROUBLE_MILLIS
                    else -> next
                },
            )
        } catch (failure: IOException) {
            alarm(clock() + RETRY_AFTER_TROUBLE_MILLIS)
        }
    }

    // ---- what the screens and the deletion need ----------------------------------------------

    /** The requests of one run that still wait, and those that ended. Never the content of a request. */
    fun viewsFor(macroId: String, runId: String): List<DeliveryView> {
        val waiting = try {
            store.list().filter { it.macroId == macroId && it.runId == runId }
                .map { DeliveryView.Waiting(it.stepPath, it.method, it.host, it.attempts, it.nextAttemptAtMillis) }
        } catch (_: IOException) {
            emptyList()
        }
        val ended = try {
            results.forRun(macroId, runId).map(DeliveryView::Ended)
        } catch (_: IOException) {
            emptyList()
        }
        return waiting + ended
    }

    /** The oldest waiting request's age and the count: the status check shows them. */
    fun waitingSummary(): Pair<Int, Long?> = try {
        val items = store.list()
        items.size to items.minOfOrNull { it.createdAtMillis }
    } catch (_: IOException) {
        count to null
    }

    /**
     * Removes the macro's requests and stops one that is on its way. Under the same lock a finished send is
     * recorded with, so a result never lands after this. Throws [IOException] when a file cannot go (tried again by the deletion).
     */
    fun deleteMacro(macroId: String) {
        ensureLoaded()
        synchronized(lock) {
            inFlight[macroId]?.cancel()
            store.deleteMacro(macroId)
            index.entries.removeAll { it.value == macroId }
            count = index.size
        }
        onChanged()
    }

    /** Requests of macros that are not on disk any more (their files are gone): removed at a start, like their records. */
    fun deleteOrphans(liveMacroIds: Set<String>) {
        ensureLoaded()
        val orphans = synchronized(lock) { index.values.toSet() } - liveMacroIds
        orphans.forEach {
            try {
                deleteMacro(it)
            } catch (failure: IOException) {
                LOGGER.warning("지워진 매크로의 대기열 정리에 실패했습니다: $it")
            }
        }
    }

    private companion object {
        val LOGGER: Logger = Logger.getLogger(Outbox::class.java.name)
    }
}
