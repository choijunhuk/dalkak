package app.dalkak.runtime

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.os.PowerManager
import androidx.annotation.StringRes
import androidx.core.content.edit
import app.dalkak.DalkakSnapshot
import app.dalkak.R
import app.dalkak.actions.AndroidActions
import app.dalkak.actions.AndroidConditions
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.health.HealthCheck
import app.dalkak.health.HealthInput
import app.dalkak.health.HealthReport
import app.dalkak.macroYamlHash
import app.dalkak.service.BackgroundController
import app.dalkak.service.BackgroundService
import app.dalkak.store.BrokenReason
import app.dalkak.store.JsonRunStore
import app.dalkak.store.MacroStore
import app.dalkak.store.RunKind
import app.dalkak.store.RunPage
import app.dalkak.store.StoredMacro
import app.dalkak.store.StoredRun
import app.dalkak.summarizeActionInput
import app.dalkak.triggers.AlarmScheduler
import app.dalkak.triggers.RateLimiter
import app.dalkak.triggers.Registration
import app.dalkak.triggers.TriggerEvents
import app.dalkak.triggers.TriggerPlan
import app.dalkak.triggers.TriggerSpec
import app.dalkak.triggers.planTriggers
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Everything that runs macros, kept for the life of the process so the screen and the background
 * triggers share one queue, one journal and one record store. The activity's ViewModel only reads
 * [snapshot] and forwards requests.
 */
class MacroRuntime(private val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val macros by lazy { MacroStore(File(app.filesDir, "macros")) }
    private val runs by lazy { JsonRunStore(File(app.filesDir, "runs")) }
    private val journal by lazy { RunJournal(File(app.filesDir, "run-journal")) }
    private val uiPreferences = app.getSharedPreferences("run_ui", Application.MODE_PRIVATE)
    private val settings = app.getSharedPreferences("dalkak_settings", Application.MODE_PRIVATE)
    private val alarms by lazy { AlarmScheduler(app, app.getSharedPreferences("triggers", Application.MODE_PRIVATE)) }
    private val background = BackgroundController(app)
    private val disk = Mutex()
    private val planLock = Mutex()
    private val loaded = CompletableDeferred<Unit>()
    private val mutableSnapshot = MutableStateFlow(DalkakSnapshot())
    private val mutableHealth = MutableStateFlow(HealthReport.Empty)
    private val mutableIntentEnabled = MutableStateFlow(settings.getBoolean(INTENT_TRIGGERS, false))
    private val messages = Channel<Int>(Channel.BUFFERED)
    private val intentLimiter = RateLimiter(max = 6, windowMillis = 60_000L)

    val snapshot: StateFlow<DalkakSnapshot> = mutableSnapshot.asStateFlow()
    val health: StateFlow<HealthReport> = mutableHealth.asStateFlow()
    val intentTriggersEnabled: StateFlow<Boolean> = mutableIntentEnabled.asStateFlow()
    val notices = messages.receiveAsFlow()

    @Volatile
    var plan: TriggerPlan = TriggerPlan(emptyList(), emptyList())
        private set

    private val pipeline by lazy {
        RunPipeline(
            scope = scope,
            macros = macros,
            runs = runs,
            journal = journal,
            executorFor = { lookup ->
                Executor(
                    AndroidActions(app), AndroidConditions(app),
                    macroLookup = lookup, summarizeActionInput = ::summarizeActionInput,
                )
            },
            messages = AndroidRunMessages(app),
            hashOf = ::macroYamlHash,
            onRecorded = ::afterRecorded,
            onWriteFailed = { messages.trySend(R.string.run_record_write_failed) },
        )
    }

    fun start() {
        scope.launch(Dispatchers.IO) {
            val initial = guarded(R.string.storage_read_failed) {
                val listing = macros.listAll()
                val onDisk = macros.idsOnDisk()
                // Skip the cleanup when the macro directory could not be read.
                onDisk?.let(runs::deleteOrphans)
                // First thing after a start: runs that were on the journal never finished.
                pipeline.recoverInterrupted(onDisk)
                val ids = listing.macros.map { it.document.metadata.id }.toSet()
                DalkakSnapshot(
                    loading = false,
                    macros = listing.macros,
                    broken = listing.broken,
                    records = ids.flatMap { runs.listSummaries(it) }.sortedByDescending { it.startedAt },
                    unreviewedFailures = runs.listUnreviewedFailures(ids + listing.broken.map { it.id }, reviewedIds()),
                    todayCounts = countToday(ids),
                )
            }
            mutableSnapshot.value = initial ?: DalkakSnapshot(loading = false)
            loaded.complete(Unit)
            applyPlan()
        }
    }

    suspend fun awaitLoaded() = loaded.await()

    // ---- macros -------------------------------------------------------------------------------

    suspend fun save(editorId: String, yaml: String, previousId: String?): StoredMacro? =
        scope.async {
            writeMacro(editorId) { macros.save(yaml, previousId ?: mutableSnapshot.value.savedEditorIds[editorId]) }
        }.await()

    suspend fun duplicate(id: String, newId: String, newName: String): StoredMacro? =
        writeMacro { macros.duplicate(id, newId, newName) }

    fun setEnabled(id: String, enabled: Boolean) {
        scope.launch { writeMacro { macros.setEnabled(id, enabled) } }
    }

    fun delete(id: String) {
        scope.launch {
            disk.withLock {
                guarded(R.string.storage_delete_failed) {
                    withContext(Dispatchers.IO) { macros.delete(id) }
                    pipeline.forget(id)
                    mutableSnapshot.update { state ->
                        state.copy(
                            macros = state.macros.filterNot { it.document.metadata.id == id },
                            broken = state.broken.filterNot { it.id == id },
                            records = state.records.filterNot { it.macroId == id },
                            unreviewedFailures = state.unreviewedFailures.filterNot { it.macroId == id },
                            todayCounts = state.todayCounts - id,
                            savedEditorIds = state.savedEditorIds.filterValues { it != id },
                        )
                    }
                    withContext(Dispatchers.IO) { runs.deleteMacro(id) }
                }
            }
            applyPlan()
        }
    }

    private suspend fun writeMacro(editorId: String? = null, write: () -> StoredMacro): StoredMacro? {
        val saved = disk.withLock {
            guarded(R.string.storage_write_failed) {
                val saved = withContext(Dispatchers.IO) { write() }
                val listing = withContext(Dispatchers.IO) { macros.listAll() }
                mutableSnapshot.update { state ->
                    val editors = if (editorId == null) state.savedEditorIds else state.savedEditorIds + (editorId to saved.document.metadata.id)
                    state.copy(macros = listing.macros, broken = listing.broken, savedEditorIds = editors)
                }
                saved
            }
        }
        if (saved != null) applyPlan()
        return saved
    }

    // ---- records ------------------------------------------------------------------------------

    fun markReviewed(record: RunRecord) {
        if (record.status != RunStatus.FAILED) return
        val reviewed = reviewedIds() + record.id
        uiPreferences.edit { putStringSet(REVIEWED_FAILURES, reviewed) }
        mutableSnapshot.update { state ->
            state.copy(unreviewedFailures = state.unreviewedFailures.filterNot { it.id == record.id })
        }
        scope.launch {
            disk.withLock {
                if (mutableSnapshot.value.macros.none { it.document.metadata.id == record.macroId }) return@withLock
                val failures = withContext(Dispatchers.IO) {
                    runs.listUnreviewedFailures(setOf(record.macroId), reviewedIds())
                }
                mutableSnapshot.update { state ->
                    val remaining = state.unreviewedFailures.filterNot { it.macroId == record.macroId }
                    state.copy(unreviewedFailures = (remaining + failures.filterNot { it.id in reviewedIds() })
                        .sortedByDescending { it.endedAt })
                }
            }
        }
    }

    fun refreshTodayCounts() {
        scope.launch {
            disk.withLock {
                val ids = mutableSnapshot.value.macros.map { it.document.metadata.id }.toSet()
                val counts = withContext(Dispatchers.IO) { countToday(ids) }
                mutableSnapshot.update { it.copy(todayCounts = counts) }
            }
        }
    }

    suspend fun loadRun(macroId: String, runId: String): StoredRun? = withContext(Dispatchers.IO) { runs.load(macroId, runId) }

    suspend fun history(macroId: String, offset: Int, limit: Int): RunPage =
        withContext(Dispatchers.IO) { runs.history(macroId, offset, limit) }

    private suspend fun afterRecorded(id: String, triggerType: String) {
        disk.withLock {
            guarded(R.string.run_record_write_failed) {
                val (recent, failures, today) = withContext(Dispatchers.IO) {
                    val only = setOf(id)
                    Triple(runs.listSummaries(id), runs.listUnreviewedFailures(only, reviewedIds()), countToday(only))
                }
                mutableSnapshot.update { state ->
                    val records = state.records.filterNot { it.macroId == id } + recent
                    val unread = state.unreviewedFailures.filterNot { it.macroId == id } + failures.filterNot { it.id in reviewedIds() }
                    state.copy(
                        records = records.sortedByDescending { it.startedAt },
                        unreviewedFailures = unread.sortedByDescending { it.endedAt },
                        todayCounts = state.todayCounts + today,
                    )
                }
                if (triggerType == "manual") messages.trySend(R.string.run_record_saved)
            }
        }
        refreshHealth()
    }

    // ---- running ------------------------------------------------------------------------------

    /** A run the user asked for on screen. It shares the queue and the records with trigger runs. */
    fun submitManual(macro: StoredMacro, dryRun: Boolean, trigger: TriggerEvent = TriggerEvent("manual")) {
        val id = macro.document.metadata.id
        if (mutableSnapshot.value.macros.none { it.document.metadata.id == id }) return
        val submission = pipeline.submit(
            RunRequest(id, RunContext(trigger, dryRun = dryRun), macro, macro.document.metadata.version),
        )
        messages.trySend(if (submission.accepted) R.string.run_requested else R.string.run_queue_full)
    }

    fun fire(registration: Registration, event: TriggerEvent): Submission =
        pipeline.submit(RunRequest(registration.macroId, RunContext(event), null, registration.macroVersion))

    /** A trigger that fires for every registration of the kinds [matches] accepts. */
    fun fireAll(matches: (TriggerSpec) -> Boolean, event: (Registration) -> TriggerEvent) {
        plan.matching(matches).forEach { fire(it, event(it)) }
    }

    /** A broadcast with the action a macro listens for. Values go in as data only. */
    fun fireIntent(action: String, extras: Map<String, Any?>) {
        val now = Instant.now()
        plan.registrations.filter { (it.spec as? TriggerSpec.IntentReceived)?.action == action }.forEach { registration ->
            when (intentLimiter.check(registration.key, now.toEpochMilli())) {
                RateLimiter.Decision.ALLOWED -> fire(registration, TriggerEvents.intent(action, extras, now))
                RateLimiter.Decision.REFUSED_FIRST -> scope.launch(Dispatchers.IO) {
                    pipeline.recordSystem(
                        registration.macroId, registration.macroVersion, "intent.received", RunKind.DROPPED,
                        app.getString(R.string.run_dropped_too_often),
                    )
                }
                RateLimiter.Decision.REFUSED -> Unit
            }
        }
    }

    /** An alarm went off. Makes the run, then sets the next alarm. [done] ends the broadcast. */
    fun onAlarm(key: String, done: () -> Unit) {
        scope.launch {
            try {
                withTimeoutOrNull(ALARM_WAIT_MILLIS) {
                    loaded.await()
                    val registration = plan.registrations.firstOrNull { it.key == key }
                    if (registration == null) {
                        applyPlan()
                        return@withTimeoutOrNull
                    }
                    val now = Instant.now()
                    val event = when (val spec = registration.spec) {
                        is TriggerSpec.At -> TriggerEvents.at(spec, now)
                        is TriggerSpec.Every -> TriggerEvents.every(spec, now)
                        else -> return@withTimeoutOrNull
                    }
                    val submission = fire(registration, event)
                    submission.recorded.join()
                    alarms.scheduleNext(registration)
                    background.apply(plan)
                }
            } finally {
                done()
            }
        }
    }

    /** The device started or the app was replaced: put every alarm and listener back, run `boot.completed`. */
    fun onSystemStart(isBoot: Boolean, done: () -> Unit) {
        scope.launch {
            try {
                withTimeoutOrNull(ALARM_WAIT_MILLIS) {
                    loaded.await()
                    applyPlan()
                    if (isBoot) {
                        val now = Instant.now()
                        fireAll({ it is TriggerSpec.Boot }) { TriggerEvents.boot(now) }
                    }
                }
            } finally {
                done()
            }
        }
    }

    /** The clock or the time zone changed: `time.at` alarms are set again for the new wall clock. */
    fun onClockChanged() {
        scope.launch {
            loaded.await()
            applyPlan()
        }
    }

    // ---- triggers and service -----------------------------------------------------------------

    /** Registers what the enabled macros wait for. Safe to call again at any time. */
    fun syncTriggers() {
        scope.launch {
            loaded.await()
            applyPlan()
        }
    }

    private suspend fun applyPlan() {
        planLock.withLock {
            val docs = mutableSnapshot.value.macros.map { it.document }
            val next = planTriggers(docs)
            plan = next
            val missed = try {
                alarms.schedule(next)
            } catch (failure: RuntimeException) {
                emptyList()
            }
            missed.forEach { miss ->
                pipeline.recordSystem(
                    miss.registration.macroId, miss.registration.macroVersion, miss.registration.spec.typeId,
                    RunKind.MISSED, app.getString(R.string.run_missed_while_off),
                )
            }
            background.apply(next)
        }
        refreshHealth()
        if (plan.needsService && !BackgroundService.running) {
            // The service starts a moment after the request; read the state again once it had the chance.
            kotlinx.coroutines.delay(SERVICE_START_WAIT_MILLIS)
            refreshHealth()
        }
    }

    fun setIntentTriggersEnabled(enabled: Boolean) {
        settings.edit { putBoolean(INTENT_TRIGGERS, enabled) }
        mutableIntentEnabled.value = enabled
        syncTriggers()
    }

    fun restartService() {
        background.apply(plan, force = true)
        scope.launch {
            kotlinx.coroutines.delay(SERVICE_START_WAIT_MILLIS)
            refreshHealth()
        }
    }

    // ---- health -------------------------------------------------------------------------------

    fun refreshHealth() {
        scope.launch(Dispatchers.IO) {
            if (!loaded.isCompleted) return@launch
            mutableHealth.value = computeHealth()
        }
    }

    // The permission name is only compared with the engine's list of what a macro needs; nothing here asks for it.
    @Suppress("InlinedApi")
    private fun computeHealth(): HealthReport {
        val snapshot = mutableSnapshot.value
        val current = plan
        val since = Instant.now().minusSeconds(24L * 3600L)
        val issues = try {
            (snapshot.macros.map { it.document.metadata.id } + snapshot.broken.map { it.id }).distinct()
                .flatMap { runs.listSystemIssuesSince(it, since) }
        } catch (failure: RuntimeException) {
            emptyList()
        }
        val notifies = snapshot.macros.filter { it.document.metadata.enabled }.any { macro ->
            Manifest.permission.POST_NOTIFICATIONS in MacroValidator.permissions(macro.document)
        }
        return HealthCheck.evaluate(
            HealthInput(
                needsService = current.needsService,
                usesExactTime = current.usesExactTime,
                usesIntentTrigger = current.usesIntent,
                usesNotifications = notifies,
                serviceRunning = BackgroundService.running,
                batteryOptimizationIgnored = app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName),
                canScheduleExactAlarms = alarms.canScheduleExact(),
                notificationsAllowed = app.getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
                intentTriggersEnabled = mutableIntentEnabled.value,
                systemIssuesLast24h = issues.size,
                latestIssueMacroId = issues.maxByOrNull { it.endedAt }?.macroId,
                problemTriggers = current.problems.size,
                firstProblemMacroId = current.problems.firstOrNull()?.macroId,
                unreadableFiles = snapshot.broken.size,
                firstUnreadableId = snapshot.broken.firstOrNull()?.id,
            ),
        )
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun reviewedIds() = uiPreferences.getStringSet(REVIEWED_FAILURES, null).orEmpty()

    private fun countToday(ids: Set<String>): Map<String, Int> {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val start = today.atStartOfDay(zone).toInstant()
        val end = today.plusDays(1).atStartOfDay(zone).toInstant()
        return ids.associateWith { runs.countStartedBetween(it, start, end) }
    }

    private suspend fun <T> guarded(@StringRes message: Int, block: suspend () -> T): T? =
        try {
            block()
        } catch (_: IOException) {
            messages.trySend(message)
            null
        } catch (_: IllegalArgumentException) {
            messages.trySend(message)
            null
        }

    companion object {
        private const val REVIEWED_FAILURES = "reviewed_failures"
        private const val INTENT_TRIGGERS = "intent_triggers_enabled"
        private const val ALARM_WAIT_MILLIS = 9_000L
        private const val SERVICE_START_WAIT_MILLIS = 1_500L
    }
}

internal class AndroidRunMessages(private val app: Application) : RunMessages {
    override fun interrupted(wasRunning: Boolean) =
        app.getString(if (wasRunning) R.string.run_interrupted_running else R.string.run_interrupted_queued)

    override fun notStarted(reason: BrokenReason?, detail: String?): String = when (reason) {
        null -> app.getString(R.string.run_not_started_missing)
        BrokenReason.TOO_LARGE, BrokenReason.UNREADABLE -> app.getString(R.string.run_not_started_unreadable)
        BrokenReason.ID_MISMATCH -> app.getString(R.string.run_not_started_id_mismatch)
        BrokenReason.NOT_PARSEABLE, BrokenReason.INVALID ->
            app.getString(R.string.run_not_started_invalid, detail ?: "")
    }

    override fun queueFull(limit: Int) = app.getString(R.string.run_dropped_queue_full, limit)
    override fun tooOften() = app.getString(R.string.run_dropped_too_often)
    override fun missedWhileOff() = app.getString(R.string.run_missed_while_off)
}
