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
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
 * Start order: [recoverStale] (firings a process that died left), then [releaseStart] (plan published,
 * slots put in line, boot checked) and only then are this process's firings run. Firings that arrive
 * before that are accepted (ARRIVED) and wait.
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
) {
    /** This process. A firing in the ledger with another session was left by a process that died. */
    private val session = UUID.randomUUID().toString()

    /** The plan is published (the service and the status check wait for this). */
    private val ready = CompletableDeferred<Unit>()

    /** The firings left by a dead process are settled and the slots are in line: this process's firings may run. */
    private val recovered = CompletableDeferred<Unit>()
    private val staleSettled = AtomicBoolean(false)
    private val planLock = Mutex()
    private val intentLimiter = RateLimiter(max = 6, windowMillis = 60_000L)
    private val serviceLock = Any()

    /** The plan and the macro generations it was made with, read together by every trigger. */
    private class Published(val plan: TriggerPlan, val generations: Map<String, Long>) {
        fun generation(macroId: String) = generations[macroId] ?: 0L
    }

    @Volatile
    private var published = Published(TriggerPlan(emptyList(), emptyList()), emptyMap())

    val plan: TriggerPlan get() = published.plan

    /** The last change of the alarm slots could not be written (disk full and the like). */
    @Volatile
    var scheduleSaveFailed = false
        private set

    /** The ledger could not be read: everything waits ("held"). */
    @Volatile
    var ledgerUnreadable = false
        private set

    val activeRuns: Int get() = pipeline.activeRuns()

    init {
        // Each call reads the current number inside the lock, so a late "0" cannot take the service down after a newer submission.
        pipeline.onActivity = { updateService() }
    }

    suspend fun awaitReady() = ready.await()

    val isReady: Boolean get() = ready.isCompleted

    /** Damaged ledger put aside in the last 24 hours (the status check shows it). */
    fun ledgerDamageLast24h(): Int {
        val at = ledger.current()?.damagedAtMillis ?: return 0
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

    // ---- start --------------------------------------------------------------------------------

    /** First step of a start, before the screen's snapshot is made: what a process that died left is settled. */
    fun recoverStale(liveMacroIds: Set<String>?) {
        if (!ensureKnown() || liveMacroIds == null || !staleSettled.compareAndSet(false, true)) return
        pipeline.recover(session, liveMacroIds)
    }

    /** Last step of a start, after the snapshot exists: publish the plan, put the slots in line, check the boot, let runs go. */
    suspend fun releaseStart() = applyPlan(rearm = true)

    private fun publish(next: TriggerPlan, generations: Map<String, Long>) {
        published = Published(next, generations)
        ready.complete(Unit)
    }

    // ---- plan and alarms ----------------------------------------------------------------------

    /**
     * Brings slots, alarms and service in line with the enabled macros, changing only what differs. An alarm
     * whose trigger definition is the same is left alone, so opening the screen cannot push today's delayed
     * run to tomorrow. [rearm]: the process or device just started or the exact alarm permission changed, so
     * alarms that may have been lost are set again with the same time and id. [clockChanged]: wall clock times
     * are worked out again. Overdue slots become "missed" in the same transaction.
     */
    suspend fun applyPlan(rearm: Boolean = false, clockChanged: Boolean = false) {
        planLock.withLock {
            // A deletion holds this lock too, so the macros and the generations read here belong together.
            val known = ensureKnown(finishStart = false)
            val next = planTriggers(docs().toList())
            publish(next, ledger.current()?.generations.orEmpty())
            if (!known || !listingKnown()) return@withLock
            val first = !recovered.isCompleted
            if (first) recoverStale(macros.idsOnDisk())
            val claimed = updateSlots(next, rearm || first, clockChanged)
            claimed.forEach { pipeline.settleDone(it) }
            checkBoot(next)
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
        val unreadable = unreadableIds()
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
                    if (slot.firingId in firings) continue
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
                state.copy(slots = slots, firings = firings) to Change(claimed, toSet.values.toList(), toCancel)
            }) { _, change ->
                // Under the ledger lock, after the write: the alarm set last for a key is always the slot on disk.
                change.toCancel.forEach(::cancelAlarm)
                change.toSet.forEach(::setAlarm)
            }.also { scheduleSaveFailed = false }.claimed
        } catch (failure: IOException) {
            // Nothing changed: the alarms already set stay, and the next application tries again.
            LOGGER.warning("알람 일정을 저장하지 못했습니다: ${failure.message}")
            noteScheduleSaveFailed()
            emptyList()
        }
    }

    private fun setAlarm(slot: AlarmSlot, retry: Boolean = false) {
        try {
            alarms.set(slot, retry)
        } catch (failure: RuntimeException) {
            LOGGER.warning("알람을 걸지 못했습니다: ${slot.key}: ${failure.javaClass.simpleName}")
        }
    }

    private fun cancelAlarm(key: String) {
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
        supervisor.update(plan.needsService || pipeline.activeRuns() > 0, force)
    }

    // ---- alarms arriving ----------------------------------------------------------------------

    /**
     * The first thing an alarm does, on the receiver's own thread, as one transaction: when the alarm's firing
     * is the one its slot waits for, the firing is added (ARRIVED) and the slot moves to the next firing, whose
     * alarm is set after the write. A firing that is in progress already (a repeated delivery) or that is no
     * longer anywhere (settled long ago, or its slot moved on) is ignored: whether it ran is never asked of the
     * records, so pruning old records cannot make a firing run again. Returns null when nothing is to be run.
     */
    fun commitAlarm(firing: AlarmFiring): AlarmTicket? {
        // Held: the slot on disk still names this firing; it is set again or claimed as missed once the ledger is read.
        if (!ensureKnown()) return null
        val nowMillis = clock.now().toEpochMilli()
        val zoneNow = zone()
        val exactNow = alarms.canScheduleExact()
        return try {
            ledger.transact({ state ->
                val slot = state.slots[firing.key]
                if (slot == null || slot.firingId != firing.firingId) return@transact state to null
                val arrived = Firing(
                    firing.firingId, slot.macroId, state.generation(slot.macroId), slot.macroVersion, slot.typeId, slot.revision,
                    Stage.ARRIVED, nowMillis, session, slot.dueMillis,
                )
                val next = slot.after(nowMillis, zoneNow, exactNow)
                state.copy(slots = state.slots + (slot.key to next), firings = state.firings + (arrived.id to arrived)) to next
            }) { _, next -> next?.let { setAlarm(it) } }?.let { AlarmTicket(firing) }
        } catch (failure: IOException) {
            // Not accepted: nothing on disk changed. The same firing is tried again a little later, by an alarm of
            // its own identity so it cannot replace the slot's alarm.
            LOGGER.warning("도착한 알람을 장부에 적지 못했습니다. 잠시 뒤 다시 시도합니다: ${firing.firingId}")
            noteScheduleSaveFailed()
            ledger.current()?.slots?.get(firing.key)?.takeIf { it.firingId == firing.firingId }?.let {
                setAlarm(it.copy(dueMillis = nowMillis + RETRY_MILLIS, exact = false), retry = true)
            }
            null
        }
    }

    /**
     * What follows the commit: wait for the start to finish, then run (or record why not). [done] ends the
     * broadcast once the run is queued in the ledger, or after [waitMillis] whichever is first; the work itself
     * does not stop then, and the ledger covers a process that dies before it finishes.
     */
    fun dispatchAlarm(ticket: AlarmTicket, done: () -> Unit) {
        val queued = CompletableDeferred<Unit>()
        scope.launch {
            try {
                recovered.await()
                val firing = ticket.firing
                val registration = plan.registrations.firstOrNull { it.key == firing.key }
                if (registration == null || registration.revision != firing.revision) {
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
            withTimeoutOrNull(waitMillis) { queued.await() }
            done()
        }
    }

    // ---- other triggers -----------------------------------------------------------------------

    /**
     * Accepts [firing] (ARRIVED, or DONE with an outcome) in one transaction. False when it was not accepted:
     * the ledger is held or the write failed (nothing on disk names it, so there is nothing to record), the id
     * is already there, or the macro was deleted since the plan was made.
     */
    private fun accept(firing: Firing): Boolean {
        if (!ensureKnown()) return false
        return try {
            ledger.transact({ state -> state.accept(firing)?.let { it to true } ?: (state to false) })
        } catch (failure: IOException) {
            LOGGER.warning("발동을 장부에 적지 못했습니다: ${firing.id}: ${failure.message}")
            notices.runRecordLost()
            false
        }
    }

    private fun arrival(id: String, macroId: String, generation: Long, version: String, typeId: String) =
        Firing(id, macroId, generation, version, typeId, null, Stage.ARRIVED, clock.now().toEpochMilli(), session)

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
     * A firing of a trigger that is not waited for by alarm (battery, power, intent). It exists once its arrival
     * is committed; a broadcast whose arrival cannot be written is lost and the user is told. Returns whether it was accepted.
     */
    fun fire(registration: Registration, event: TriggerEvent, firingId: String = UUID.randomUUID().toString()): Boolean {
        val current = published
        val firing = arrival(firingId, registration.macroId, current.generation(registration.macroId), registration.macroVersion, registration.spec.typeId)
        if (!accept(firing)) return false
        submitWhenRecovered(RunRequest(registration.macroId, RunContext(event, runId = firingId), null, registration.macroVersion))
        return true
    }

    /** A trigger that fires for every registration of the kinds [matches] accepts. */
    fun fireAll(matches: (TriggerSpec) -> Boolean, event: (Registration) -> TriggerEvent) {
        plan.matching(matches).forEach { fire(it, event(it)) }
    }

    /**
     * A run the user asked for on screen. [isLive] is the screen's word that the macro exists; it is asked
     * after the generation is read, so a deletion in between is caught by the ledger. Dry runs have no effects
     * and no firing. Returns whether the run was accepted.
     */
    enum class Manual { REQUESTED, QUEUE_FULL, NOT_ACCEPTED }

    fun submitManual(macro: StoredMacro, dryRun: Boolean, trigger: TriggerEvent, isLive: () -> Boolean): Manual {
        val id = macro.document.metadata.id
        val generation = published.generation(id)
        if (!isLive()) return Manual.NOT_ACCEPTED
        val context = RunContext(trigger, dryRun = dryRun)
        val request = RunRequest(id, context, macro, macro.document.metadata.version)
        val queued = if (dryRun) pipeline.submit(request).accepted else {
            if (!accept(arrival(context.runId, id, generation, macro.document.metadata.version, trigger.typeId))) return Manual.NOT_ACCEPTED
            submitWhenRecovered(request)
        }
        return if (queued) Manual.REQUESTED else Manual.QUEUE_FULL
    }

    /**
     * Deletes a macro: under the plan lock (no plan is applied in between), the ledger forgets it, its queue is
     * dropped, then [deleteFile] and its records go. The plan is made again without it. Throws [IOException]
     * when the ledger cannot be written (nothing is deleted then) or the file or records cannot be removed.
     */
    suspend fun deleteMacro(id: String, deleteFile: () -> Unit) {
        if (!ensureKnown()) throw IOException("발동 장부를 읽을 수 없어 매크로를 지우지 않았습니다.")
        planLock.withLock {
            try {
                pipeline.deleteMacro(id, { keys -> keys.forEach(::cancelAlarm) }, deleteFile)
            } finally {
                publish(planTriggers(docs().toList()), ledger.current()?.generations.orEmpty())
            }
        }
    }

    /**
     * A broadcast with the action a macro listens for. [senderTrusted] is the receiver's check of who sent it.
     * The switch is read again here because unregistering a receiver is asynchronous. One broadcast starts a
     * macro once however many of its triggers listen for the action, and the limit is per macro and counted on
     * the elapsed-time clock. Returns how many macros it started.
     */
    suspend fun onIntent(action: String, extras: Map<String, Any?>, senderTrusted: Boolean): Int {
        if (!senderTrusted || !intentEnabled()) return 0
        ready.await()
        val now = clock.now()
        var started = 0
        plan.registrations.filter { (it.spec as? TriggerSpec.IntentReceived)?.action == action }
            .groupBy { it.macroId }.values.map { it.first() }.forEach { registration ->
                when (intentLimiter.check(registration.macroId, clock.elapsedMillis())) {
                    RateLimiter.Decision.ALLOWED -> if (fire(registration, TriggerEvents.intent(action, extras, now))) started++
                    RateLimiter.Decision.REFUSED_FIRST -> {
                        // Not a firing of the macro: a note that the limit was reached, written once per window like a firing that ended dropped.
                        val nowMillis = now.toEpochMilli()
                        val note = arrival(UUID.randomUUID().toString(), registration.macroId, published.generation(registration.macroId), registration.macroVersion, "intent.received")
                            .copy(stage = Stage.DONE, outcome = Outcome(RunKind.DROPPED, RunStatus.FAILED, nowMillis, nowMillis, messages.tooOften()))
                        if (accept(note)) pipeline.settleDone(note.id)
                    }
                    RateLimiter.Decision.REFUSED -> Unit
                }
            }
        return started
    }

    // ---- device start -------------------------------------------------------------------------

    /**
     * One transaction: when the device's boot counter is not the one the ledger handled, the counter is
     * recorded and the `boot.completed` firings of that boot are added (ARRIVED). Their ids come from the
     * counter. Done at every start and every `BOOT_COMPLETED`, so a broadcast that was missed or whose write
     * failed is caught later; a `BOOT_COMPLETED` that was not a boot (a force-stopped app opened again on
     * Android 15) has the same counter and makes nothing. The first start of the app only remembers the counter.
     */
    private fun checkBoot(next: TriggerPlan) {
        val count = bootCount() ?: return
        val registrations = next.matching { it is TriggerSpec.Boot }
        val made = try {
            ledger.transact({ state ->
                when (state.bootCount) {
                    count -> state to emptyList()
                    null -> state.copy(bootCount = count) to emptyList()
                    else -> {
                        val firings = registrations.map { reg ->
                            arrival("boot-$count-${reg.macroId}-${reg.index}", reg.macroId, state.generation(reg.macroId), reg.macroVersion, "boot.completed")
                        }.filter { it.id !in state.firings }
                        state.copy(bootCount = count, firings = state.firings + firings.associateBy { it.id }) to firings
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

    companion object {
        const val ALARM_WAIT_MILLIS = 9_000L
        private const val RETRY_MILLIS = 60_000L
        private const val DAY_MILLIS = 24L * 3_600_000L
        private val LOGGER: Logger = Logger.getLogger(TriggerRuntime::class.java.name)
    }
}
