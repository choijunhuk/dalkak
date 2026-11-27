package app.dalkak.runtime

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.service.ServiceSupervisor
import app.dalkak.store.MacroSource
import app.dalkak.store.RunKind
import app.dalkak.store.StoredMacro
import app.dalkak.triggers.AlarmSlot
import app.dalkak.triggers.Firing
import app.dalkak.triggers.FiringLedger
import app.dalkak.triggers.LedgerState
import app.dalkak.triggers.NotificationDedupe
import app.dalkak.triggers.NotificationInfo
import app.dalkak.triggers.NotificationRules
import app.dalkak.triggers.SmsInfo
import app.dalkak.triggers.SmsRules
import app.dalkak.triggers.Outcome
import app.dalkak.triggers.RateLimiter
import app.dalkak.triggers.Registration
import app.dalkak.triggers.Stage
import app.dalkak.triggers.TriggerEvents
import app.dalkak.triggers.TriggerPlan
import app.dalkak.triggers.TriggerSpec
import app.dalkak.triggers.TriggerTime
import app.dalkak.triggers.planTriggers
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** What an alarm intent carries. The alarm was set for exactly this firing of exactly this trigger definition. */
data class AlarmFiring(
    val firingId: String,
    val macroId: String,
    val index: Int,
    val revision: String,
    val typeId: String,
    val macroVersion: String,
) {
    val key: String get() = "$macroId#$index"
}

/** An alarm firing the ledger accepted: it is ARRIVED on disk and waits to be run. */
class AlarmTicket(val firing: AlarmFiring)

/**
 * Triggers in motion: alarms, broadcasts, boots and manual runs become firings in the ledger, and the plan
 * of the enabled macros becomes the alarm slots. Every firing exists from the moment its arrival is
 * committed to the ledger and ends with at most one record (exactly one once storage works). Nothing here
 * needs Android: alarms, the service, notices and the clock come in through ports.
 *
 * Start order: [recoverStale] (deletions and firings a process that died left), then [releaseStart] (plan
 * published, slots put in line, boot checked) and only then are this process's firings run. Firings that
 * arrive before that are accepted (ARRIVED) and wait.
 *
 * Lock order: plan lock (coroutine mutex) before a macro's record lock (in the pipeline) before the ledger
 * lock. Inside the ledger lock only the state is computed and written, and alarms are set or cancelled.
 */
class TriggerRuntime(
    private val scope: CoroutineScope,
    private val macros: MacroSource,
    private val pipeline: RunPipeline,
    private val ledger: FiringLedger,
    private val alarms: AlarmPort,
    private val supervisor: ServiceSupervisor,
    private val notices: Notices,
    private val messages: RunMessages,
    private val clock: Clock,
    private val docs: () -> List<MacroDoc>,
    /** Ids of macro files that exist but cannot be read now. Their slots are kept: only what the user turned off or deleted is let go. */
    private val unreadableIds: () -> Set<String> = { emptySet() },
    /** False while the macro folder could not be read: an unknown inventory must not look like "no macros". */
    private val listingKnown: () -> Boolean = { true },
    private val bootCount: () -> Int? = { null },
    private val intentEnabled: () -> Boolean = { true },
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val waitMillis: Long = ALARM_WAIT_MILLIS,
    /** Where receivers hand their ledger writes, so no broadcast writes the disk on the main thread. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** The wait before alarms Android refused are set again (a process that lives on repairs them by itself). */
    private val rearmPause: suspend () -> Unit = { kotlinx.coroutines.delay(RETRY_MILLIS) },
    /** This app's package: its own notifications never start a macro. */
    private val ownPackage: String = "",
    /** True while something else needs the foreground service too (requests wait in the delivery queue). */
    private val extraServiceNeed: () -> Boolean = { false },
) {
    /** This process (the pipeline's). A firing in the ledger with another session was left by a process that died. */
    private val session get() = pipeline.session

    /** The plan is published (the service and the status check wait for this). */
    private val ready = CompletableDeferred<Unit>()

    /** The firings left by a dead process are settled and the slots are in line: this process's firings may run. */
    private val recovered = CompletableDeferred<Unit>()
    private val staleSettled = AtomicBoolean(false)
    private val planLock = Mutex()
    private val intentLimiter = RateLimiter(max = 6, windowMillis = 60_000L)
    private val notificationLimiter = RateLimiter(max = NOTIFICATION_LIMIT, windowMillis = 60_000L)
    private val notificationSeen = NotificationDedupe()
    private val smsLimiter = RateLimiter(max = NOTIFICATION_LIMIT, windowMillis = 60_000L)

    /** A notification waiting for the runtime, and the end of its handling (the [Job] the listener's call returns). */
    private class QueuedNotification(val info: NotificationInfo, val done: CompletableDeferred<Unit>)

    private val notificationIntake = Channel<QueuedNotification>(Channel.UNLIMITED)

    /** Notifications queued or being handled; only the listener's one thread adds, so the bound holds exactly. */
    private val notificationsQueued = AtomicInteger()
    private val notificationsRefused = AtomicInteger()
    private val serviceLock = Any()

    /**
     * What this process has set: slot key to the firing id of its alarm. A process starts with none (a boot, a
     * force stop or an update clears alarms and ends the process), so a slot not here may have no alarm: every
     * plan application and every alarm sets those. Each process sets all of them once at its start.
     */
    private val armed = ConcurrentHashMap<String, String>()

    /** Slot keys whose alarm Android refused to set: the disk waits for an alarm that is not there. */
    private val unarmed = ConcurrentHashMap.newKeySet<String>()
    private val rearming = AtomicBoolean(false)

    /** The plan in force. Its registrations carry the macro generations of the same moment. */
    @Volatile
    var plan: TriggerPlan = TriggerPlan(emptyList(), emptyList())
        private set

    /** The last change of the alarm slots could not be written (disk full and the like). */
    @Volatile
    var scheduleSaveFailed = false
        private set

    /** The ledger could not be read: everything waits ("held"). */
    @Volatile
    var ledgerUnreadable = false
        private set

    val activeRuns: Int get() = pipeline.activeRuns()

    /** Slots on disk whose alarm could not be set (the status check shows it). */
    val unarmedAlarms: Int get() = unarmed.size

    /** Outcomes in the ledger whose record is not written yet (the status check shows them while storage fails). */
    fun pendingOutcomes(): Int = ledger.current()?.firings?.values?.count { it.stage == Stage.DONE } ?: 0

    /** A deletion of [macroId] began and has not ended: the macro is deleted already, and the id cannot be made again yet. */
    fun deletionPending(macroId: String): Boolean = macroId in ledger.current()?.deleting.orEmpty()

    /**
     * False when a deletion of one of [ids] has begun and not ended (its file or records may still be there). Throws
     * [IOException] while the ledger cannot be read: then it cannot be told, and nothing may be written under that id.
     */
    fun idsFree(ids: List<String>): Boolean {
        if (!ensureKnown(finishStart = false)) throw IOException("발동 장부를 읽을 수 없어 저장하지 않았습니다.")
        return ids.none(::deletionPending)
    }

    /** Deletions that began and have not ended (the status check shows them: file or records could not be removed yet). */
    fun pendingDeletions(): Int = ledger.current()?.deleting?.size ?: 0

    /** Macros whose file cannot be read now, except the ones being deleted: those are gone. */
    private fun unreadable(): Set<String> = unreadableIds() - ledger.current()?.deleting?.keys.orEmpty()

    init {
        // Each call reads the current number inside the lock, so a late "0" cannot take the service down after a newer submission.
        pipeline.onActivity = { updateService() }
    }

    suspend fun awaitReady() = ready.await()

    val isReady: Boolean get() = ready.isCompleted

    /** Damaged ledger put aside in the last 24 hours (the status check shows it). */
    fun ledgerDamageLast24h(): Int {
        val at = ledger.damagedAtMillis() ?: return 0
        return if (clock.now().toEpochMilli() - at < DAY_MILLIS) 1 else 0
    }

    // ---- the ledger is known or held -------------------------------------------------------------

    /**
     * True when the ledger is known. Reading is tried again at every call while it is not, so the next trigger
     * or screen opening is the next chance. While it is unknown nothing runs, no alarm is set or cancelled,
     * nothing is erased, and the user is told.
     */
    private fun ensureKnown(finishStart: Boolean = true): Boolean {
        val load = ledger.load()
        if (load == FiringLedger.Load.UNKNOWN) {
            if (!ledgerUnreadable) {
                ledgerUnreadable = true
                notices.ledgerUnreadable()
            }
            return false
        }
        if (load == FiringLedger.Load.KNOWN) return true
        ledgerUnreadable = false
        if (load == FiringLedger.Load.LOADED_AFTER_DAMAGE) notices.ledgerDamaged()
        // Read for the first time in the middle of a process that started without it: finish the start now.
        if (finishStart && ready.isCompleted) scope.launch { applyPlan(rearm = true) }
        return true
    }

    /** True when the ledger is known, so a firing can be accepted (reading is tried at each call, like [acceptAll] does). */
    fun canAccept(): Boolean = ensureKnown()

    /** True when the ledger can be read: the start may clean up what depends on it (orphaned records, old files). */
    fun ledgerKnown(): Boolean = ensureKnown(finishStart = false)

    // ---- start --------------------------------------------------------------------------------

    /**
     * First step of a start, before the screen's snapshot is made: deletions a process left half done are
     * finished (tried again by themselves if they cannot be now), then what a process that died left is settled, then the generations of macros
     * that are gone are dropped. Nothing of this runs while the ledger or the macro folder is unknown.
     */
    fun recoverStale(liveMacroIds: Set<String>?) {
        if (!ensureKnown() || liveMacroIds == null || !staleSettled.compareAndSet(false, true)) return
        pipeline.resumeDeletions { keys -> keys.forEach(::cancelAlarm) }
        val live = macros.idsOnDisk() ?: liveMacroIds
        pipeline.recover(live)
        try {
            ledger.transact({ (it.pruneGenerations(live) ?: it) to Unit })
        } catch (failure: IOException) {
            LOGGER.warning("지운 매크로의 세대를 정리하지 못했습니다. 다음 시작에 다시 합니다.")
        }
    }

    /** Last step of a start, after the snapshot exists: publish the plan, put the slots in line, check the boot, let runs go. */
    suspend fun releaseStart() = applyPlan(rearm = true)

    /**
     * The plan with the generations of the same moment written into its registrations: a firing takes its
     * generation from the registration it came from. A plan made while the ledger is unknown says "the ledger's"
     * ([UNKNOWN_GENERATION]): no deletion can happen while it is unknown, so the generation at acceptance is the one.
     */
    private fun publish(next: TriggerPlan, state: LedgerState?) {
        plan = next.copy(registrations = next.registrations.map { it.copy(generation = state?.generation(it.macroId) ?: UNKNOWN_GENERATION) })
        ready.complete(Unit)
    }

    /** The plan of the macros on the screen, without the ones whose deletion has begun (they are deleted, whatever the list says). */
    private fun planOf(state: LedgerState?): TriggerPlan =
        planTriggers(docs().filter { it.metadata.id !in state?.deleting.orEmpty() })

    // ---- plan and alarms ----------------------------------------------------------------------

    /**
     * Brings slots, alarms and service in line with the enabled macros, changing only what differs. An alarm
     * whose trigger definition is the same is left alone, so opening the screen cannot push today's delayed
     * run to tomorrow; but every slot whose alarm could not be set is set again. [rearm]: the process or
     * device just started or the exact alarm permission changed, so alarms that may have been lost are set
     * again with the same time and id. [clockChanged]: wall clock times are worked out again. Overdue slots
     * become "missed" in the same transaction.
     */
    suspend fun applyPlan(rearm: Boolean = false, clockChanged: Boolean = false) {
        planLock.withLock {
            // A deletion holds this lock too, so the macros and the generations read here belong together.
            val known = ensureKnown(finishStart = false)
            val first = !recovered.isCompleted
            // What a dead process left (deletions first) is settled before the plan is made: a macro whose deletion ends
            // here must not be in it. A macro whose deletion has begun is not in the plan whatever the list says.
            if (known && first && listingKnown()) recoverStale(macros.idsOnDisk())
            val state = ledger.current()
            val next = planOf(state)
            publish(next, state)
            if (!known) return@withLock
            if (!listingKnown()) {
                // Nothing is changed or cancelled with an unknown inventory, but the slots already on disk get their
                // alarms (after a boot nothing else would set them): same id, same time, nothing new is decided.
                armSlots()
                return@withLock
            }
            // The folder could not be listed just now: recovery has not run, so nothing of this process may run yet.
            if (first && !staleSettled.get()) {
                armSlots()
                return@withLock
            }
            val claimed = updateSlots(plan, rearm || first, clockChanged)
            claimed.forEach { pipeline.settleDone(it) }
            checkBoot(plan)
            settleProvisional(plan)
            if (first) recovered.complete(Unit)
        }
        updateService()
    }

    /** One transaction for the whole plan. Returns the ids of the overdue firings it made "missed" (DONE, record still to write). */
    private fun updateSlots(next: TriggerPlan, rearm: Boolean, clockChanged: Boolean): List<String> {
        val nowMillis = clock.now().toEpochMilli()
        val zoneNow = zone()
        val exactNow = alarms.canScheduleExact()
        val timed = next.registrations.filter { it.spec is TriggerSpec.At || it.spec is TriggerSpec.Every }
        val wanted = timed.map { it.key }.toSet()
        val unreadable = unreadable()
        val armedNow = HashMap(armed)
        class Change(val claimed: List<String>, val toSet: List<AlarmSlot>, val toCancel: List<String>)
        return try {
            ledger.transact({ state ->
                val slots = state.slots.toMutableMap()
                val firings = state.firings.toMutableMap()
                val claimed = mutableListOf<String>()
                val toSet = linkedMapOf<String, AlarmSlot>()
                val toCancel = mutableListOf<String>()
                // A slot past its grace never arrived: "missed", and the slot moves on, in this one write. A slot of a
                // macro that was turned off or deleted is not claimed: what the user switched off was not missed.
                for (slot in state.slots.values) {
                    if (!TriggerTime.overdue(slot.dueMillis, nowMillis, slot.exact)) continue
                    if (slot.key !in wanted && slot.macroId !in unreadable) continue
                    if (slot.firingId in firings || slot.macroId in state.deleting) continue
                    firings[slot.firingId] = Firing(
                        slot.firingId, slot.macroId, state.generation(slot.macroId), slot.macroVersion, slot.typeId, slot.revision,
                        Stage.DONE, nowMillis, session, slot.dueMillis,
                        outcome = Outcome(RunKind.MISSED, RunStatus.FAILED, nowMillis, nowMillis, messages.missedWhileOff()),
                    )
                    claimed += slot.firingId
                    slot.after(nowMillis, zoneNow, exactNow).also { slots[slot.key] = it; toSet[slot.key] = it }
                }
                // A file that cannot be read now (maybe only for a moment) keeps its slot and alarm: it was not turned off.
                (slots.keys - wanted).filter { slots.getValue(it).macroId !in unreadable }.forEach { key ->
                    toCancel += key
                    toSet.remove(key)
                    slots.remove(key)
                }
                for (reg in timed) {
                    val slot = slots[reg.key]
                    val expectedExact = reg.spec is TriggerSpec.At && exactNow
                    when {
                        slot == null || slot.revision != reg.revision ->
                            AlarmSlot.of(reg, AlarmSlot.firstDue(reg, nowMillis, zoneNow), expectedExact).also { slots[reg.key] = it; toSet[reg.key] = it }
                        clockChanged && slot.typeId == "time.at" && slot.dueMillis > nowMillis &&
                            AlarmSlot.firstDue(reg, nowMillis, zoneNow) != slot.dueMillis ->
                            slot.after(nowMillis, zoneNow, expectedExact).also { slots[reg.key] = it; toSet[reg.key] = it }
                        slot.exact != expectedExact ->
                            slot.copy(exact = expectedExact, macroVersion = reg.macroVersion).also { slots[reg.key] = it; toSet[reg.key] = it }
                        else -> {
                            if (slot.macroVersion != reg.macroVersion) slots[reg.key] = slot.copy(macroVersion = reg.macroVersion)
                            if (rearm) toSet.putIfAbsent(reg.key, slots.getValue(reg.key))
                        }
                    }
                }
                // Every slot on disk must have its alarm, whatever else changed: one this process has not set (Android
                // refused it, or nothing set it since the process started) is set now. Setting it again is harmless.
                slots.values.filter { armedNow[it.key] != it.firingId }.forEach { toSet.putIfAbsent(it.key, it) }
                state.copy(slots = slots, firings = firings) to Change(claimed, toSet.values.toList(), toCancel)
            }) { _, change ->
                // Under the ledger lock, after the write: the alarm set last for a key is always the slot on disk.
                change.toCancel.forEach(::cancelAlarm)
                change.toSet.forEach { setAlarm(it) }
            }.also { scheduleSaveFailed = false }.claimed
        } catch (failure: IOException) {
            // Nothing changed and the next application tries again. The slots already on disk still get their alarms.
            LOGGER.warning("알람 일정을 저장하지 못했습니다: ${failure.message}")
            noteScheduleSaveFailed()
            armSlots()
            emptyList()
        }
    }

    private fun setAlarm(slot: AlarmSlot, retry: Boolean = false) {
        try {
            alarms.set(slot, retry)
            if (!retry) {
                armed[slot.key] = slot.firingId
                unarmed.remove(slot.key)
            }
        } catch (failure: RuntimeException) {
            LOGGER.warning("알람을 걸지 못했습니다: ${slot.key}: ${failure.javaClass.simpleName}")
            // A refused retry leaves the slot without anything that brings its firing too: the slot's own alarm is set again later.
            if (!retry) armed.remove(slot.key)
            unarmed.add(slot.key)
            rearmLater()
        }
    }

    /** Sets, under the ledger lock with the committed slots, every alarm this process has not set. */
    private fun armSlots() {
        try {
            ledger.transact({ it to Unit }) { committed, _ ->
                committed.slots.values.filter { armed[it.key] != it.firingId }.forEach { setAlarm(it) }
            }
        } catch (failure: IOException) {
            // Not reachable: a transaction that changes nothing writes nothing.
        }
    }

    /** While some alarm is refused, try again now and then (plan applications and arriving alarms try too). */
    private fun rearmLater() {
        if (!rearming.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (unarmed.isNotEmpty()) {
                    rearmPause()
                    if (ledger.current() == null) continue
                    // Under the ledger lock with the committed slots, like every other alarm.
                    try {
                        ledger.transact({ it to Unit }) { committed, _ ->
                            committed.slots.values.filter { it.key in unarmed && armed[it.key] != it.firingId }.forEach { slot ->
                                try {
                                    alarms.set(slot, false)
                                    armed[slot.key] = slot.firingId
                                    unarmed.remove(slot.key)
                                } catch (failure: RuntimeException) {
                                    LOGGER.warning("알람을 다시 걸지 못했습니다: ${slot.key}")
                                }
                            }
                            unarmed.retainAll(committed.slots.keys)
                        }
                    } catch (failure: IOException) {
                        // Not reachable: a transaction that changes nothing writes nothing.
                    }
                }
            } finally {
                rearming.set(false)
                if (unarmed.isNotEmpty()) rearmLater()
            }
        }
    }

    /** Cancels both alarms of a slot that went: its own and a retry beside it. */
    private fun cancelAlarm(key: String) {
        unarmed.remove(key)
        armed.remove(key)
        try {
            alarms.cancel(key)
        } catch (failure: RuntimeException) {
            LOGGER.warning("알람을 취소하지 못했습니다: $key")
        }
    }

    private fun noteScheduleSaveFailed() {
        if (!scheduleSaveFailed) {
            scheduleSaveFailed = true
            notices.scheduleSaveFailed()
        }
    }

    fun serviceRejected() = supervisor.rejected()

    fun updateService(force: Boolean = false) = synchronized(serviceLock) {
        supervisor.update(plan.needsService || pipeline.activeRuns() > 0 || extraServiceNeed(), force)
    }

    // ---- alarms arriving ----------------------------------------------------------------------

    /**
     * An alarm broadcast, from the receiver. The commit is done off the main thread; [done] ends the broadcast
     * once the run is queued in the ledger or [waitMillis] after [receivedAtElapsed] (the time of receipt),
     * whichever is first.
     */
    fun receiveAlarm(firing: AlarmFiring, receivedAtElapsed: Long, done: () -> Unit) {
        scope.launch(io) {
            val ticket = commitAlarm(firing)
            if (ticket == null) done() else dispatchAlarm(ticket, waitMillis - (clock.elapsedMillis() - receivedAtElapsed), done)
        }
    }

    /**
     * One transaction: when the alarm's firing is the one its slot waits for, the firing is added (ARRIVED) and
     * the slot moves to the next firing, whose alarm is set after the write. A firing that is in progress
     * already (a repeated delivery) or that is no longer anywhere (settled long ago, or its slot moved on) is
     * ignored: whether it ran is never asked of the records, so pruning old records cannot make a firing run
     * again. Returns null when nothing is to be run.
     */
    fun commitAlarm(firing: AlarmFiring): AlarmTicket? {
        // An alarm that went off is not set any more: if nothing below sets another, the next chance must.
        armed.remove(firing.key, firing.firingId)
        // Held: the slot on disk still names this firing; it is set again or claimed as missed once the ledger is read.
        if (!ensureKnown()) return null
        val nowMillis = clock.now().toEpochMilli()
        if (!listingKnown()) {
            // Whether the macro is still there is unknown: the slot does not move; the same firing is asked for again.
            retryLater(firing, nowMillis)
            return null
        }
        val zoneNow = zone()
        val exactNow = alarms.canScheduleExact()
        return try {
            ledger.transact({ state ->
                val slot = state.slots[firing.key]
                if (slot == null || slot.firingId != firing.firingId) return@transact state to null
                // Its macro is being deleted, and a deletion is final: the alarm is not accepted (the slot goes with the macro).
                if (slot.macroId in state.deleting) return@transact state to null
                val arrived = Firing(
                    firing.firingId, slot.macroId, state.generation(slot.macroId), slot.macroVersion, slot.typeId, slot.revision,
                    Stage.ARRIVED, nowMillis, session, slot.dueMillis,
                )
                val next = slot.after(nowMillis, zoneNow, exactNow)
                state.copy(slots = state.slots + (slot.key to next), firings = state.firings + (arrived.id to arrived)) to next
            }) { state, next ->
                if (next != null) setAlarm(next)
                // Every chance is used to set an alarm this process has not set (Android refused it before).
                state.slots.values.filter { it.key in unarmed && armed[it.key] != it.firingId }.forEach { setAlarm(it) }
            }.let { next ->
                if (next == null) null else AlarmTicket(firing)
            }
        } catch (failure: IOException) {
            // Not accepted: nothing on disk changed. The same firing is tried again a little later.
            LOGGER.warning("도착한 알람을 장부에 적지 못했습니다. 잠시 뒤 다시 시도합니다: ${firing.firingId}")
            noteScheduleSaveFailed()
            retryLater(firing, nowMillis)
            null
        }
    }

    /** An alarm of its own identity for the same firing, so it cannot replace the slot's alarm. */
    private fun retryLater(firing: AlarmFiring, nowMillis: Long) {
        try {
            // Under the ledger lock with the committed slot, like every other alarm: a cancel cannot fall between the check and the set.
            ledger.transact({ it to Unit }) { committed, _ ->
                committed.slots[firing.key]?.takeIf { it.firingId == firing.firingId }?.let {
                    setAlarm(it.copy(dueMillis = nowMillis + RETRY_MILLIS, exact = false), retry = true)
                }
            }
        } catch (failure: IOException) {
            // The ledger is unknown: no slot is known to set an alarm for. A transaction that changes nothing writes nothing.
        }
    }

    /**
     * What follows the commit: wait for the start to finish, then run (or record why not). [done] ends the
     * broadcast once the run is queued in the ledger, or after [wait] whichever is first; the work itself
     * does not stop then, and the ledger covers a process that dies before it finishes.
     */
    fun dispatchAlarm(ticket: AlarmTicket, wait: Long = waitMillis, done: () -> Unit) {
        val queued = CompletableDeferred<Unit>()
        scope.launch {
            try {
                recovered.await()
                val firing = ticket.firing
                val registration = plan.registrations.firstOrNull { it.key == firing.key }
                if (registration == null && firing.macroId in unreadable()) {
                    // Its file cannot be read now (its slot was kept for that): the queue reads it and says what it found.
                    val event = TriggerEvent(firing.typeId, mapOf("fired_at" to clock.now().toString()))
                    pipeline.submit(RunRequest(firing.macroId, RunContext(event, runId = firing.firingId), null, firing.macroVersion)).recorded.join()
                } else if (registration == null || registration.revision != firing.revision) {
                    // The trigger changed or was removed since the alarm was set: no run, and no new alarm from the old definition.
                    pipeline.finishWith(firing.firingId, RunKind.NOT_STARTED, messages.notStartedTriggerChanged()).join()
                } else {
                    val now = clock.now()
                    val event = when (val spec = registration.spec) {
                        is TriggerSpec.At -> TriggerEvents.at(spec, now)
                        else -> TriggerEvents.every(spec as TriggerSpec.Every, now)
                    }
                    pipeline.submit(RunRequest(firing.macroId, RunContext(event, runId = firing.firingId), null, registration.macroVersion)).recorded.join()
                }
            } finally {
                queued.complete(Unit)
            }
        }
        scope.launch {
            withTimeoutOrNull(maxOf(0L, wait)) { queued.await() }
            done()
        }
    }

    // ---- other triggers -----------------------------------------------------------------------

    /**
     * Accepts [firings] (ARRIVED, or DONE with an outcome) in one transaction and returns the ones accepted.
     * One that is not accepted: the ledger is held or the write failed (nothing on disk names it, so there is
     * nothing to record; the user is told), the ledger is full of outcomes that cannot be recorded (told too),
     * the id is already there, or the macro was deleted since the plan was made or is being deleted (nothing
     * to tell: the macro is gone).
     */
    private fun acceptAll(firings: List<Firing>): List<Firing> {
        if (firings.isEmpty()) return emptyList()
        if (!ensureKnown()) return emptyList()
        return try {
            val (accepted, full) = ledger.transact({ state ->
                var next = state
                val taken = mutableListOf<Firing>()
                var full = false
                for (offered in firings) {
                    if (next.firings.size >= LedgerState.MAX_FIRINGS) {
                        full = true
                        break
                    }
                    val firing = if (offered.generation == UNKNOWN_GENERATION) offered.copy(generation = next.generation(offered.macroId)) else offered
                    next.accept(firing)?.let { next = it; taken += firing }
                }
                next to (taken to full)
            })
            if (full) {
                LOGGER.warning("장부에 기록하지 못한 결과가 너무 많아 새 발동을 받지 않습니다.")
                notices.runRecordLost()
            }
            if (accepted.size < firings.size && !full) LOGGER.info("받지 않은 발동(지운 매크로이거나 이미 있음): ${firings.size - accepted.size}")
            accepted
        } catch (failure: IOException) {
            LOGGER.warning("발동을 장부에 적지 못했습니다: ${failure.message}")
            notices.runRecordLost()
            emptyList()
        }
    }

    private fun arrival(id: String, macroId: String, generation: Long, version: String, typeId: String, source: String? = null) =
        Firing(id, macroId, generation, version, typeId, null, Stage.ARRIVED, clock.now().toEpochMilli(), session, source = source)

    /** Runs an accepted firing once the start is finished (at once when it is). False when the queue refused it at once. */
    private fun submitWhenRecovered(request: RunRequest): Boolean {
        if (recovered.isCompleted) return pipeline.submit(request).accepted
        scope.launch {
            recovered.await()
            pipeline.submit(request)
        }
        return true
    }

    /**
     * Firings of triggers that are not waited for by alarm (battery, power, intent): every pair is a
     * registration of the current plan (its generation comes with it) and the event. All of one broadcast are
     * accepted in one transaction; each exists once that is committed. Returns how many were accepted.
     */
    fun fireMany(fired: List<Pair<Registration, TriggerEvent>>): Int {
        val requests = fired.map { (registration, event) ->
            val id = UUID.randomUUID().toString()
            arrival(id, registration.macroId, registration.generation, registration.macroVersion, registration.spec.typeId) to
                RunRequest(registration.macroId, RunContext(event, runId = id), null, registration.macroVersion)
        }
        val accepted = acceptAll(requests.map { it.first }).map { it.id }.toSet()
        requests.filter { it.first.id in accepted }.forEach { submitWhenRecovered(it.second) }
        return accepted.size
    }

    fun fire(registration: Registration, event: TriggerEvent): Boolean = fireMany(listOf(registration to event)) == 1

    /** A trigger that fires for every registration of the kinds [matches] accepts, read from one plan. */
    fun fireAll(matches: (TriggerSpec) -> Boolean, event: (Registration) -> TriggerEvent) {
        // One macro once however many of its triggers match (two of the same kind in one macro are one change).
        fireMany(plan.matching(matches).distinctBy { it.macroId }.map { it to event(it) })
    }

    /**
     * A run the user asked for on screen. [isLive] is the screen's word that the macro exists; it is asked
     * after the generation is read, so a deletion in between is caught by the ledger. Dry runs have no effects
     * and no firing. Returns whether the run was accepted.
     */
    enum class Manual { REQUESTED, QUEUE_FULL, NOT_ACCEPTED }

    fun submitManual(
        macro: StoredMacro,
        dryRun: Boolean,
        trigger: TriggerEvent,
        /** The run's id when the caller must know it before the run ends (the widget and the tile follow their runs by it). */
        runId: String = UUID.randomUUID().toString(),
        isLive: () -> Boolean,
    ): Manual {
        val id = macro.document.metadata.id
        // Before the first plan there is no generation to compare with: the ledger's own is the one of this moment.
        val generation = plan.registrations.firstOrNull { it.macroId == id }?.generation
            ?: ledger.current()?.generation(id) ?: 0L
        if (!isLive()) return Manual.NOT_ACCEPTED
        val context = RunContext(trigger, dryRun = dryRun, runId = runId)
        val request = RunRequest(id, context, macro, macro.document.metadata.version)
        val queued = if (dryRun) pipeline.submit(request).accepted else {
            // The source is kept in the ledger: after a restart the recovered record still knows it came from the widget or the tile.
            val source = (trigger.values["source"] as? String)?.takeIf { it.length <= 32 }
            if (acceptAll(listOf(arrival(context.runId, id, generation, macro.document.metadata.version, trigger.typeId, source))).isEmpty()) return Manual.NOT_ACCEPTED
            submitWhenRecovered(request)
        }
        return if (queued) Manual.REQUESTED else Manual.QUEUE_FULL
    }

    /**
     * Deletes a macro under the plan lock (no plan is applied in between), in the steps of
     * [RunPipeline.deleteMacro]; the plan is made again afterwards. Throws [IOException] when the deletion could
     * not begin (nothing was deleted) and [RunPipeline.DeletionPending] when it began (the macro is deleted) but
     * file or records could not go yet (it is tried again by itself).
     */
    suspend fun deleteMacro(id: String) {
        if (!ensureKnown()) throw IOException("발동 장부를 읽을 수 없어 매크로를 지우지 않았습니다.")
        planLock.withLock {
            try {
                pipeline.deleteMacro(id) { keys -> keys.forEach(::cancelAlarm) }
            } finally {
                ledger.current().let { publish(planOf(it), it) }
            }
        }
    }

    /**
     * A broadcast with the action a macro listens for. [senderTrusted] is the receiver's check of who sent it.
     * The switch is read again here because unregistering a receiver is asynchronous. One broadcast starts a
     * macro once however many of its triggers listen for the action, and the limit is per macro and counted on
     * the elapsed-time clock. Everything one broadcast makes is one transaction. Returns how many macros it started.
     */
    suspend fun onIntent(action: String, extras: Map<String, Any?>, senderTrusted: Boolean): Int {
        if (!senderTrusted || !intentEnabled()) return 0
        ready.await()
        val now = clock.now()
        return fireLimited(
            plan.registrations.filter { (it.spec as? TriggerSpec.IntentReceived)?.action == action }, intentLimiter, now,
        ) { TriggerEvents.intent(action, extras, now) }
    }

    /**
     * A notification the listener reports (on the main thread). What does not need the plan is decided here,
     * at once and in order: the app's own, ongoing and group-summary notifications are ignored, and a repeat of a
     * notification (same key, same content) is dropped; a removed one is forgotten ([notificationRemoved]). The rest
     * goes into a queue of at most [NOTIFICATION_QUEUE_LIMIT] (a further one is refused: null, counted in the log,
     * no content), and one consumer on [io] hands them to [onNotification] in order, because accepting writes the ledger. Android keeps the process alive
     * while the listener is bound, and [onNotification] waits for the plan if the runtime is still starting.
     */
    fun receiveNotification(info: NotificationInfo): Job? {
        if (!NotificationRules.relevant(info, ownPackage)) return null
        if (notificationsQueued.get() >= NOTIFICATION_QUEUE_LIMIT) {
            // Refused before it counts as seen, so a repeat of it later is not taken for a repeat of one that ran.
            if (notificationsRefused.incrementAndGet() == 1) LOGGER.warning("알림 대기열이 가득 차 새 알림을 버립니다.")
            notices.intakeDropped()
            return null
        }
        if (!notificationSeen.isNew(info)) return null
        val done = CompletableDeferred<Unit>()
        notificationsQueued.incrementAndGet()
        notificationIntake.trySend(QueuedNotification(info, done))
        return done
    }

    fun notificationRemoved(key: String) = notificationSeen.forget(key)

    /** What the listener finds showing when it connects: remembered as seen, nothing starts. */
    fun notificationsShowing(showing: List<NotificationInfo>) {
        showing.filter { NotificationRules.relevant(it, ownPackage) }.forEach(notificationSeen::remember)
    }

    /** The one consumer of [notificationIntake]: notifications are handled one at a time, in the order they came. */
    private suspend fun handleQueuedNotifications() {
        for (queued in notificationIntake) {
            try {
                onNotification(queued.info)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: RuntimeException) {
                // Never the content: only what kind of failure.
                LOGGER.warning("알림을 처리하지 못했습니다: ${failure.javaClass.simpleName}")
            } finally {
                notificationsQueued.decrementAndGet()
                queued.done.complete(Unit)
                val refused = notificationsRefused.getAndSet(0)
                if (refused > 0) LOGGER.warning("대기열이 가득 차 버린 알림: ${refused}건")
            }
        }
    }

    /**
     * Starts every macro with a matching `notification.received` trigger: one macro once however many of its
     * triggers match, at most [NOTIFICATION_LIMIT] times a minute for each macro (the note about the limit is
     * made once per window, like the intent's). All of one notification are one transaction. Returns how many
     * macros it started. The accepted firings wait for the end of the start like every other ([submitWhenRecovered]).
     */
    suspend fun onNotification(info: NotificationInfo): Int {
        ready.await()
        val now = clock.now()
        return fireLimited(
            plan.registrations.filter { (it.spec as? TriggerSpec.NotificationReceived)?.let { spec -> NotificationRules.matches(spec, info) } == true },
            notificationLimiter, now, dropped = { messages.notificationsTooOften(NOTIFICATION_LIMIT) },
        ) { TriggerEvents.notification(info, now) }
    }

    /** A text message waiting for the runtime, and what ends the broadcast that carried it. */
    private val smsIntake = Channel<Pair<List<SmsInfo>, () -> Unit>>(Channel.UNLIMITED)
    private val smsQueued = AtomicInteger()

    /**
     * Messages of one `SMS_RECEIVED` broadcast (on the main thread). They go into an ordered queue (one consumer on
     * [io], like notifications) because accepting writes the ledger; [done] runs when they are handled, so the receiver
     * holds the broadcast open until then. A queue past [SMS_QUEUE_LIMIT] refuses the new broadcast (counted in the log, no
     * content), tells the user once a day ([Notices.intakeDropped]) and ends it at once. Nothing of a message is ever logged.
     * Limit: a broadcast whose wait for the runtime ran out (the receiver stops waiting) stays queued, and a process that
     * is reclaimed after that loses it; nothing tells the user about that rarer case.
     */
    fun receiveSms(messages: List<SmsInfo>, done: () -> Unit) {
        if (smsQueued.get() >= SMS_QUEUE_LIMIT) {
            LOGGER.warning("문자 대기열이 가득 차 새 문자를 버립니다.")
            notices.intakeDropped()
            done()
            return
        }
        smsQueued.incrementAndGet()
        smsIntake.trySend(messages to done)
    }

    private suspend fun handleQueuedSms() {
        for ((messages, done) in smsIntake) {
            try {
                // A broadcast may be held a short time only; a runtime that is not ready by then still takes the messages, the receiver just stops waiting.
                messages.forEach { onSms(it) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: RuntimeException) {
                LOGGER.warning("문자를 처리하지 못했습니다: ${failure.javaClass.simpleName}")
            } finally {
                smsQueued.decrementAndGet()
                done()
            }
        }
    }

    /**
     * Starts every macro with a matching `sms.received` trigger: one macro once however many of its triggers match,
     * at most [NOTIFICATION_LIMIT] times a minute for each macro (the same value as notifications), all of one message
     * in one transaction. Waits for the plan like [onNotification]. Returns how many macros it started. The `play`
     * build has no such trigger in its plan, so nothing matches there.
     */
    suspend fun onSms(info: SmsInfo): Int {
        ready.await()
        val now = clock.now()
        return fireLimited(
            plan.registrations.filter { (it.spec as? TriggerSpec.SmsReceived)?.let { spec -> SmsRules.matches(spec, info) } == true },
            smsLimiter, now, dropped = { messages.smsTooOften(NOTIFICATION_LIMIT) },
        ) { TriggerEvents.sms(info, now) }
    }

    /** [matching] (the registrations an event is for) become firings, one per macro, within what [limiter] allows. */
    private fun fireLimited(
        matching: List<Registration>, limiter: RateLimiter, now: Instant,
        dropped: () -> String = messages::tooOften, event: () -> TriggerEvent,
    ): Int {
        val nowMillis = now.toEpochMilli()
        val allowed = mutableListOf<Pair<Registration, TriggerEvent>>()
        val notes = mutableListOf<Firing>()
        matching.groupBy { it.macroId }.values.map { it.first() }.forEach { registration ->
            when (limiter.check(registration.macroId, clock.elapsedMillis())) {
                RateLimiter.Decision.ALLOWED -> allowed += registration to event()
                // Not a firing of the macro: a note that the limit was reached, once per window, kept like a firing that ended dropped.
                RateLimiter.Decision.REFUSED_FIRST -> notes += arrival(UUID.randomUUID().toString(), registration.macroId, registration.generation, registration.macroVersion, registration.spec.typeId)
                    .copy(stage = Stage.DONE, outcome = Outcome(RunKind.DROPPED, RunStatus.FAILED, nowMillis, nowMillis, dropped()))
                RateLimiter.Decision.REFUSED -> Unit
            }
        }
        val requests = allowed.map { (registration, made) ->
            val id = UUID.randomUUID().toString()
            arrival(id, registration.macroId, registration.generation, registration.macroVersion, registration.spec.typeId) to
                RunRequest(registration.macroId, RunContext(made, runId = id), null, registration.macroVersion)
        }
        val accepted = acceptAll(requests.map { it.first } + notes).map { it.id }.toSet()
        requests.filter { it.first.id in accepted }.forEach { submitWhenRecovered(it.second) }
        notes.filter { it.id in accepted }.forEach { pipeline.settleDone(it.id) }
        return requests.count { it.first.id in accepted }
    }

    // ---- device start -------------------------------------------------------------------------

    /**
     * One transaction: when the device's boot counter is not the one the ledger handled (a change either way:
     * a counter that went down after a reset is a new start too), the counter is recorded and the
     * `boot.completed` firings of that boot are added (ARRIVED) with new ids. A macro file that cannot be read
     * at that moment may be a boot macro: it gets a provisional firing that waits for the file
     * ([settleProvisional]). Done at every start and every `BOOT_COMPLETED`, so a broadcast that was missed or
     * whose write failed is caught later; a `BOOT_COMPLETED` that was not a boot (a force-stopped app opened
     * again on Android 15) has the same counter and makes nothing. The first start of the app only remembers the counter.
     */
    private fun checkBoot(next: TriggerPlan) {
        val count = bootCount() ?: return
        val registrations = next.matching { it is TriggerSpec.Boot }
        val unreadable = unreadable()
        val made = try {
            ledger.transact({ state ->
                when (state.bootCount) {
                    count -> state to emptyList()
                    null -> state.copy(bootCount = count) to emptyList()
                    else -> {
                        // From the plan of this moment: a registration of another generation is a macro deleted since.
                        val firings = registrations.filter { it.macroId !in state.deleting && it.generation == state.generation(it.macroId) }.map { reg ->
                            arrival(UUID.randomUUID().toString(), reg.macroId, reg.generation, reg.macroVersion, "boot.completed")
                        }
                        // One provisional firing per unreadable macro is enough: a later boot does not add another.
                        val waiting = state.firings.values.filter { it.provisional }.map { it.macroId }.toSet()
                        val provisional = (unreadable - waiting - state.deleting.keys).map { id ->
                            arrival(UUID.randomUUID().toString(), id, state.generation(id), "?", "boot.completed").copy(provisional = true)
                        }
                        state.copy(bootCount = count, firings = state.firings + (firings + provisional).associateBy { it.id }) to firings
                    }
                }
            })
        } catch (failure: IOException) {
            LOGGER.warning("부팅을 장부에 적지 못했습니다. 다음 시작에 다시 확인합니다.")
            return
        }
        val now = clock.now()
        made.forEach { firing ->
            submitWhenRecovered(RunRequest(firing.macroId, RunContext(TriggerEvents.boot(now), runId = firing.id), null, firing.macroVersion))
        }
    }

    /**
     * Provisional boot firings whose file can be read again (or is confirmed gone): an enabled boot macro gets
     * "not started" (its boot passed while the file could not be read; it is not run late), any other macro's
     * provisional firing goes (it was not a firing of that macro). A file still unreadable keeps it waiting.
     */
    private fun settleProvisional(next: TriggerPlan) {
        val state = ledger.current() ?: return
        val waiting = state.firings.values.filter { it.provisional }
        if (waiting.isEmpty()) return
        val unreadable = unreadable()
        val onDisk = macros.idsOnDisk() ?: return
        val bootMacros = next.matching { it is TriggerSpec.Boot }.associateBy { it.macroId }
        for (firing in waiting) {
            if (firing.macroId in unreadable || firing.macroId in state.deleting) continue
            val boot = bootMacros[firing.macroId]
            if (boot != null && firing.macroId in onDisk) {
                pipeline.finishWith(firing.id, RunKind.NOT_STARTED, messages.notStartedBootUnreadable(), boot.macroVersion)
            } else {
                try {
                    ledger.transact({ (it.remove(firing.id) ?: it) to Unit })
                } catch (failure: IOException) {
                    LOGGER.warning("임시 부팅 발동을 정리하지 못했습니다. 다음 기회에 다시 합니다.")
                }
            }
        }
    }

    /** The device started, the app was replaced, the exact alarm permission changed or the clock changed. */
    fun afterSystemStart(clockChanged: Boolean, done: () -> Unit) {
        scope.launch {
            try {
                withTimeoutOrNull(waitMillis) {
                    ready.await()
                    applyPlan(rearm = true, clockChanged = clockChanged)
                }
            } finally {
                done()
            }
        }
    }

    // Last, after every property: the consumer starts on another thread and reads them.
    init {
        scope.launch(io) { handleQueuedNotifications() }
        scope.launch(io) { handleQueuedSms() }
    }

    companion object {
        const val ALARM_WAIT_MILLIS = 9_000L

        /**
         * Notifications waiting for the runtime (the start is slow, or the disk is). Further ones are refused and
         * counted. 64: more than a busy chat room posts while the start finishes, and it holds at most 64 bodies.
         */
        const val NOTIFICATION_QUEUE_LIMIT = 64

        /** Runs of one macro a minute from notifications (a busy chat room posts faster than that; `intent.received` allows 6). */
        const val NOTIFICATION_LIMIT = 20

        /** Broadcasts of text messages waiting for the runtime: messages are rare next to notifications, so a small bound. */
        const val SMS_QUEUE_LIMIT = 16
        private const val UNKNOWN_GENERATION = -1L
        private const val RETRY_MILLIS = 60_000L
        private const val DAY_MILLIS = 24L * 3_600_000L
        private val LOGGER: Logger = Logger.getLogger(TriggerRuntime::class.java.name)
    }
}
