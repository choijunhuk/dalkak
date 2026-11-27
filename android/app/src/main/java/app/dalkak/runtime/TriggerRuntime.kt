package app.dalkak.runtime

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.service.ServiceSupervisor
import app.dalkak.store.MacroStore
import app.dalkak.store.RunKind
import app.dalkak.store.RunStore
import app.dalkak.triggers.AlarmSlot
import app.dalkak.triggers.Arrival
import app.dalkak.triggers.FiringLedger
import app.dalkak.triggers.RateLimiter
import app.dalkak.triggers.Registration
import app.dalkak.triggers.TriggerEvents
import app.dalkak.triggers.TriggerPlan
import app.dalkak.triggers.TriggerSpec
import app.dalkak.triggers.TriggerTime
import app.dalkak.triggers.planTriggers
import java.io.IOException
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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

/** [current] is false when the alarm's slot has moved on or is gone, so this firing must not run. */
class AlarmTicket(val firing: AlarmFiring, val current: Boolean)

/**
 * The firing ledger in motion. Every firing of a trigger gets an id, leaves an arrival mark on disk
 * before anything else is done with it, and ends with exactly one record under that id: a run
 * (success, failure or skipped), interrupted, not started, dropped or missed. Nothing here needs
 * Android: alarms, the service, notices and the clock come in through [AlarmPort], [ServiceSupervisor],
 * [Notices] and [Clock].
 *
 * Start order matters (see [publish]): the plan is made and published before [ready] is released, so
 * an alarm that wakes a fresh process waits for a plan instead of seeing an empty one.
 */
class TriggerRuntime(
    private val scope: CoroutineScope,
    private val macros: MacroStore,
    private val runs: RunStore,
    private val pipeline: RunPipeline,
    private val ledger: FiringLedger,
    private val alarms: AlarmPort,
    private val supervisor: ServiceSupervisor,
    private val notices: Notices,
    private val messages: RunMessages,
    private val clock: Clock,
    private val docs: () -> List<MacroDoc>,
    private val intentEnabled: () -> Boolean = { true },
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val waitMillis: Long = ALARM_WAIT_MILLIS,
) {
    private val ready = CompletableDeferred<Unit>()
    private val planLock = Mutex()
    private val bootLock = Mutex()
    private val commitLock = Any()

    /** Firings that arrived in this process and have no final record yet. A restart's cleanup leaves them alone. */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val intentLimiter = RateLimiter(max = 6, windowMillis = 60_000L)

    @Volatile
    private var active = 0

    /** The alarm schedule could not be written the last time it was changed (disk full and the like). */
    @Volatile
    var scheduleSaveFailed = false
        private set

    val activeRuns: Int get() = active

    @Volatile
    var plan: TriggerPlan = TriggerPlan(emptyList(), emptyList())
        private set

    init {
        pipeline.onActivity = { count ->
            active = count
            updateService()
        }
    }

    suspend fun awaitReady() = ready.await()

    val isReady: Boolean get() = ready.isCompleted

    /** Called by the pipeline when a firing has its final record: its arrival mark can go. */
    fun settle(firingId: String) {
        try {
            ledger.resolve(firingId)
        } catch (failure: IOException) {
            LOGGER.warning("도착 표시를 지우지 못했습니다. 다음 대조에서 다시 확인합니다: $firingId")
        } catch (failure: IllegalArgumentException) {
            LOGGER.warning("올바르지 않은 도착 표시입니다: $firingId")
        }
        inFlight.remove(firingId)
    }

    // ---- start --------------------------------------------------------------------------------

    /** First step of a start: settle what the process that died left (journal entries, then arrival marks). */
    suspend fun recoverStale(liveMacroIds: Set<String>?) {
        pipeline.recoverInterrupted(liveMacroIds)
        reconcileArrivals(liveMacroIds)
        tellAboutLedgerDamage()
    }

    /** Damaged ledger files put aside in the last 24 hours (shown by the status check). */
    fun ledgerDamageLast24h(): Int = try {
        ledger.damageSince(System.currentTimeMillis() - 24L * 3_600_000L)
    } catch (failure: RuntimeException) {
        0
    }

    private fun tellAboutLedgerDamage() {
        if (ledger.takeDamageNotice()) notices.ledgerDamaged()
    }

    /**
     * Last step of a start, after the snapshot exists: publish the plan and release what waited for it,
     * then (unless the macro folder could not be read, which would look like "no macros") put alarms in
     * line, run a pending boot and bring the service up or down.
     */
    suspend fun releaseStart(touchAlarms: Boolean) {
        publish()
        if (touchAlarms) {
            applyPlan(rearm = true)
            fireBootIfPending()
        } else updateService()
    }

    /**
     * Marks left by a process that died: each is a firing without its final record. The journal was
     * recovered before this, so what is left has no journal entry either and did not start.
     */
    private suspend fun reconcileArrivals(liveMacroIds: Set<String>?) {
        ledger.discardUnreadableMarks()
        for (mark in ledger.marks()) {
            // Taking the id is one step with the check: a firing this process is handling is not ours to settle.
            if (!inFlight.add(mark.firingId)) continue
            settleMark(mark, liveMacroIds)
        }
    }

    /** [mark]'s firing id is in [inFlight] already: whoever put it there hands the mark over here. */
    private suspend fun settleMark(mark: Arrival, liveMacroIds: Set<String>?) {
        if (liveMacroIds != null && mark.macroId !in liveMacroIds) {
            settle(mark.firingId)
            return
        }
        // A firing that is settled here never runs, so its slot must not wait for it: an alarm set again for
        // it would arrive and run a firing that has a "not started" record.
        moveSlotPast(mark.firingId)
        val saved = pipeline.recordSystem(
            mark.macroId, mark.macroVersion, mark.typeId,
            if (mark.missed) RunKind.MISSED else RunKind.NOT_STARTED,
            if (mark.missed) messages.missedWhileOff() else messages.notStartedArrived(), mark.firingId,
        )
        if (!saved) {
            LOGGER.warning("도착한 발동의 기록을 쓰지 못했습니다. 다음 대조에서 다시 시도합니다: ${mark.firingId}")
            inFlight.remove(mark.firingId)
        }
    }

    private fun moveSlotPast(firingId: String) {
        try {
            val nowMillis = clock.now().toEpochMilli()
            val exactNow = alarms.canScheduleExact()
            val next = ledger.updateSlots { slots ->
                val slot = slots.values.firstOrNull { it.firingId == firingId } ?: return@updateSlots null
                slot.after(nowMillis, zone(), exactNow).also { slots[slot.key] = it }
            }
            next?.let(::setAlarm)
        } catch (failure: IOException) {
            LOGGER.warning("일정을 다음 발동으로 넘기지 못했습니다: $firingId")
        }
    }

    /** Makes the plan from what is on screen and on disk, then lets everything that waited for it go. */
    fun publish() {
        plan = planTriggers(docs().toList())
        ready.complete(Unit)
    }

    // ---- plan and alarms ----------------------------------------------------------------------

    /**
     * Brings alarms and service in line with the enabled macros, changing only what differs. An alarm
     * whose trigger definition is the same is left alone, so opening the screen cannot push today's
     * delayed run to tomorrow. [rearm]: the process or the device just started, or the exact alarm
     * permission changed, so alarms that may have been lost are set again with the same time and id.
     * [clockChanged]: wall clock times are worked out again.
     */
    suspend fun applyPlan(rearm: Boolean = false, clockChanged: Boolean = false) {
        val claimed = planLock.withLock {
            val next = planTriggers(docs().toList())
            plan = next
            val nowMillis = clock.now().toEpochMilli()
            val zoneNow = zone()
            val exactNow = alarms.canScheduleExact()
            val timed = next.registrations.filter { it.spec is TriggerSpec.At || it.spec is TriggerSpec.Every }
            val wanted = timed.map { it.key }.toSet()
            val lost = claimOverdue(nowMillis, zoneNow, exactNow, wanted)
            try {
                ledger.updateSlots { slots ->
                    (slots.keys - wanted).toList().forEach { key ->
                        alarms.cancel(key)
                        slots.remove(key)
                    }
                    for (reg in timed) {
                        val slot = slots[reg.key]
                        val expectedExact = reg.spec is TriggerSpec.At && exactNow
                        when {
                            slot == null || slot.revision != reg.revision -> {
                                val created = AlarmSlot.of(reg, AlarmSlot.firstDue(reg, nowMillis, zoneNow), expectedExact)
                                slots[reg.key] = created
                                setAlarm(created)
                            }
                            clockChanged && slot.typeId == "time.at" && slot.dueMillis > nowMillis &&
                                AlarmSlot.firstDue(reg, nowMillis, zoneNow) != slot.dueMillis -> {
                                val moved = slot.after(nowMillis, zoneNow, expectedExact)
                                slots[reg.key] = moved
                                setAlarm(moved)
                            }
                            slot.exact != expectedExact -> {
                                val changed = slot.copy(exact = expectedExact, macroVersion = reg.macroVersion)
                                slots[reg.key] = changed
                                setAlarm(changed)
                            }
                            else -> {
                                if (slot.macroVersion != reg.macroVersion) slots[reg.key] = slot.copy(macroVersion = reg.macroVersion)
                                if (rearm) setAlarm(slot)
                            }
                        }
                    }
                }
                scheduleSaveFailed = false
            } catch (failure: IOException) {
                // The rest of the start (pending boot, service, records of lost alarms) goes on.
                LOGGER.warning("알람 일정을 저장하지 못했습니다: ${failure.message}")
                if (!scheduleSaveFailed) {
                    scheduleSaveFailed = true
                    notices.scheduleSaveFailed()
                }
            }
            lost
        }
        // Outside the plan lock: writing records can take a while.
        val live = macros.idsOnDisk()
        claimed.forEach { settleMark(it, live) }
        tellAboutLedgerDamage()
        updateService()
    }

    /**
     * Alarms whose time is past the grace and that never arrived: each gets an arrival mark (made
     * "missed") and its slot moves to the next firing in one step, so a late delivery of the old alarm
     * finds the slot gone and cannot make a second outcome. Slots of macros that are no longer wanted
     * ([wanted]: turned off or deleted) are not claimed: what a user switched off was not missed, and
     * the time of the switch-off is not known, so they leave without a record.
     */
    private fun claimOverdue(nowMillis: Long, zone: ZoneId, exactNow: Boolean, wanted: Set<String>): List<Arrival> {
        val lost = mutableListOf<Arrival>()
        for (slot in ledger.slots().values) {
            if (!TriggerTime.overdue(slot.dueMillis, nowMillis, slot.exact)) continue
            if (slot.key !in wanted) continue
            // Before the mark is written: a reconcile that reads the mark must find the id already taken.
            if (!inFlight.add(slot.firingId)) continue
            val arrival = Arrival(slot.firingId, slot.macroId, slot.macroVersion, slot.typeId, slot.revision, nowMillis, missed = true)
            try {
                var next: AlarmSlot? = null
                val result = synchronized(commitLock) {
                    ledger.arrive(arrival, { it.after(nowMillis, zone, exactNow).also { n -> next = n } }, ifAbsent = true)
                }
                if (!result.written) {
                    inFlight.remove(slot.firingId)
                    continue
                }
                next?.let(::setAlarm)
                lost += arrival
            } catch (failure: IOException) {
                inFlight.remove(slot.firingId)
                LOGGER.warning("놓친 알람을 장부에 적지 못했습니다. 다음 적용에서 다시 시도합니다: ${slot.key}")
            }
        }
        return lost
    }

    private fun setAlarm(slot: AlarmSlot) {
        try {
            alarms.set(slot)
        } catch (failure: RuntimeException) {
            LOGGER.warning("알람을 걸지 못했습니다: ${slot.key}: ${failure.javaClass.simpleName}")
        }
    }

    fun serviceRejected() = supervisor.rejected()

    fun updateService(force: Boolean = false) = supervisor.update(plan.needsService || active > 0, force)

    // ---- alarms arriving ----------------------------------------------------------------------

    /**
     * The first thing an alarm does, on the receiver's own thread: write "this firing arrived" to disk
     * and move the slot to the next firing and set that alarm. Returns null for a delivery of a firing
     * this process already has.
     */
    fun commitAlarm(firing: AlarmFiring): AlarmTicket? = synchronized(commitLock) {
        // Before the mark is written, for the same reason as in claimOverdue.
        if (!inFlight.add(firing.firingId)) return null
        val nowMillis = clock.now().toEpochMilli()
        val before = ledger.slot(firing.key)
        val current = before?.firingId == firing.firingId
        val arrival = Arrival(
            firing.firingId, firing.macroId, before?.macroVersion ?: firing.macroVersion, firing.typeId, firing.revision, nowMillis,
        )
        val exactNow = alarms.canScheduleExact()
        var next: AlarmSlot? = null
        try {
            next = ledger.arrive(arrival, if (current) ({ it.after(nowMillis, zone(), exactNow) }) else null).next
        } catch (failure: IOException) {
            LOGGER.warning("도착 표시를 쓰지 못했습니다: ${firing.firingId}")
            // The next alarm must still be set, even if it cannot be written down.
            if (current) {
                next = checkNotNull(before).after(nowMillis, zone(), exactNow)
                runCatching { ledger.updateSlots { it[firing.key] = checkNotNull(next) } }
            }
        }
        next?.let(::setAlarm)
        AlarmTicket(firing, current)
    }

    /**
     * What follows the commit: wait for the plan, then run (or record why not). [done] ends the
     * broadcast once the run is on the journal, or after [waitMillis] whichever is first; the work
     * itself does not stop then, and the arrival mark covers a process that dies before it finishes.
     */
    fun dispatchAlarm(ticket: AlarmTicket, done: () -> Unit) {
        val queued = CompletableDeferred<Unit>()
        scope.launch {
            try {
                ready.await()
                val firing = ticket.firing
                val registration = plan.registrations.firstOrNull { it.key == firing.key }
                if (!ticket.current || registration == null || registration.revision != firing.revision) {
                    // The trigger changed or was removed since the alarm was set: no run, and no new alarm from the old definition.
                    if (macroExists(firing.macroId)) {
                        val saved = pipeline.recordSystem(
                            firing.macroId, firing.macroVersion, firing.typeId, RunKind.NOT_STARTED,
                            messages.notStartedTriggerChanged(), firing.firingId,
                        )
                        if (!saved) notices.runRecordLost()
                    } else settle(firing.firingId)
                } else {
                    val now = clock.now()
                    val event = when (val spec = registration.spec) {
                        is TriggerSpec.At -> TriggerEvents.at(spec, now)
                        is TriggerSpec.Every -> TriggerEvents.every(spec, now)
                        else -> null
                    }
                    if (event == null) settle(firing.firingId)
                    else pipeline.submit(
                        RunRequest(firing.macroId, RunContext(event, runId = firing.firingId), null, registration.macroVersion),
                    ).recorded.join()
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

    private fun macroExists(id: String): Boolean = macros.idsOnDisk()?.contains(id) ?: true

    // ---- other triggers -----------------------------------------------------------------------

    /** A firing of a trigger that is not waited for by alarm. It gets its id and arrival mark first, then runs. */
    fun fire(registration: Registration, event: TriggerEvent, firingId: String = UUID.randomUUID().toString()): Submission {
        commitArrival(Arrival(firingId, registration.macroId, registration.macroVersion, registration.spec.typeId, registration.revision, clock.now().toEpochMilli()))
        return pipeline.submit(
            RunRequest(registration.macroId, RunContext(event, runId = firingId), null, registration.macroVersion),
        )
    }

    private fun commitArrival(arrival: Arrival) {
        synchronized(commitLock) {
            inFlight += arrival.firingId
            try {
                ledger.arrive(arrival)
            } catch (failure: IOException) {
                // The journal is the next net; if that fails too, the pipeline tells the user.
                LOGGER.warning("도착 표시를 쓰지 못했습니다: ${arrival.firingId}")
            }
        }
    }

    /** A trigger that fires for every registration of the kinds [matches] accepts. */
    fun fireAll(matches: (TriggerSpec) -> Boolean, event: (Registration) -> TriggerEvent) {
        plan.matching(matches).forEach { fire(it, event(it)) }
    }

    /**
     * A broadcast with the action a macro listens for. [senderTrusted] is the receiver's check of who
     * sent it. The switch is read again here because unregistering a receiver is asynchronous. One
     * broadcast starts a macro once however many of its triggers listen for the action, and the limit
     * is per macro and counted on the elapsed-time clock. Returns how many macros it started.
     */
    suspend fun onIntent(action: String, extras: Map<String, Any?>, senderTrusted: Boolean): Int {
        if (!senderTrusted || !intentEnabled()) return 0
        ready.await()
        val now = clock.now()
        var started = 0
        plan.registrations.filter { (it.spec as? TriggerSpec.IntentReceived)?.action == action }
            .groupBy { it.macroId }.values.map { it.first() }.forEach { registration ->
                when (intentLimiter.check(registration.macroId, clock.elapsedMillis())) {
                    RateLimiter.Decision.ALLOWED -> {
                        fire(registration, TriggerEvents.intent(action, extras, now))
                        started++
                    }
                    RateLimiter.Decision.REFUSED_FIRST -> {
                        val saved = pipeline.recordSystem(
                            registration.macroId, registration.macroVersion, "intent.received", RunKind.DROPPED, messages.tooOften(),
                        )
                        if (!saved) notices.runRecordLost()
                    }
                    RateLimiter.Decision.REFUSED -> Unit
                }
            }
        return started
    }

    // ---- device start -------------------------------------------------------------------------

    /**
     * The first thing a `BOOT_COMPLETED` does, on the receiver's thread. It is a real boot only when the
     * device's boot counter is new; then the boot is written down as pending, before the plan exists.
     */
    fun noteBootBroadcast(bootCount: Int?): Boolean = try {
        ledger.beginBoot(bootCount)
    } catch (failure: IOException) {
        LOGGER.warning("부팅을 장부에 적지 못했습니다.")
        false
    }

    /** The `boot.completed` firings of a boot that is pending. Each has a fixed id, so a repeat after a crash adds none. */
    suspend fun fireBootIfPending() {
        bootLock.withLock {
            val count = ledger.pendingBoot() ?: return
            ready.await()
            val now = clock.now()
            val submissions = mutableListOf<Submission>()
            for (registration in plan.matching { it is TriggerSpec.Boot }) {
                val id = "boot-$count-${registration.macroId}-${registration.index}"
                val known = id in inFlight || ledger.hasMark(id) || try {
                    runs.load(registration.macroId, id) != null
                } catch (failure: IllegalArgumentException) {
                    false
                }
                if (!known) submissions += fire(registration, TriggerEvents.boot(now), id)
            }
            try {
                ledger.finishBoot()
            } catch (failure: IOException) {
                LOGGER.warning("부팅 처리를 마쳤다고 적지 못했습니다. 같은 발동 id라 다음에 다시 만들지 않습니다.")
            }
            submissions.forEach { it.recorded.join() }
        }
    }

    /** The device started, the app was replaced, the exact alarm permission changed or the clock changed. */
    fun afterSystemStart(clockChanged: Boolean, done: () -> Unit) {
        scope.launch {
            try {
                withTimeoutOrNull(waitMillis) {
                    ready.await()
                    applyPlan(rearm = true, clockChanged = clockChanged)
                    fireBootIfPending()
                }
            } finally {
                done()
            }
        }
    }

    companion object {
        const val ALARM_WAIT_MILLIS = 9_000L
        private val LOGGER: Logger = Logger.getLogger(TriggerRuntime::class.java.name)
    }
}
