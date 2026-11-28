package app.dalkak.runtime

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import app.dalkak.BuildConfig
import app.dalkak.actions.SmsPermissions
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import app.dalkak.DalkakSnapshot
import app.dalkak.R
import app.dalkak.actions.AndroidActions
import app.dalkak.actions.AndroidConditions
import app.dalkak.actions.MacroSwitch
import app.dalkak.actions.canPostOpenNotice
import app.dalkak.actions.MacroSwitchResult
import app.dalkak.actions.MarketHttpPolicy
import app.dalkak.market.AndroidMarketAlarm
import app.dalkak.market.AndroidMarketNotifier
import app.dalkak.market.HttpMarketTransport
import app.dalkak.market.MarketConfig
import app.dalkak.market.MarketHost
import app.dalkak.market.MarketHub
import app.dalkak.store.LoadResult
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import app.dalkak.health.DeviceNeeds
import app.dalkak.health.HealthCheck
import app.dalkak.health.HealthInput
import app.dalkak.health.HealthReport
import app.dalkak.macroYamlHash
import app.dalkak.actions.HandlerTransport
import app.dalkak.outbox.AndroidAlertPoster
import app.dalkak.outbox.AndroidAlertText
import app.dalkak.outbox.AndroidConnectivity
import app.dalkak.outbox.AndroidOutboxAlarm
import app.dalkak.outbox.DeliveryResult
import app.dalkak.outbox.DeliveryStore
import app.dalkak.outbox.DeliveryView
import app.dalkak.outbox.FailureAlerts
import app.dalkak.outbox.Outbox
import app.dalkak.outbox.admitsRun
import app.dalkak.outbox.OutboxStore
import app.dalkak.service.AndroidServicePort
import app.dalkak.service.ServiceStatus
import app.dalkak.service.ServiceSupervisor
import app.dalkak.store.BrokenReason
import app.dalkak.store.JsonRunStore
import app.dalkak.store.MacroListing
import app.dalkak.store.MacroStore
import app.dalkak.store.RunKind
import app.dalkak.store.RunPage
import app.dalkak.store.StoredMacro
import app.dalkak.store.StoredRun
import app.dalkak.summarizeActionInput
import app.dalkak.launchers.LauncherBindings
import app.dalkak.launchers.LauncherRuns
import app.dalkak.launchers.LauncherSource
import app.dalkak.launchers.LauncherState
import app.dalkak.launchers.LauncherSurfaces
import app.dalkak.launchers.LauncherTapper
import app.dalkak.launchers.TapResult
import app.dalkak.launchers.isLauncherSource
import app.dalkak.launchers.launcherState
import app.dalkak.triggers.AndroidAlarmPort
import app.dalkak.triggers.BootReceiver
import app.dalkak.triggers.DiskLedgerFile
import app.dalkak.triggers.FiringLedger
import app.dalkak.triggers.ProblemKind
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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
    // Nothing that goes wrong in one coroutine may end the process; it is logged and the next one goes on.
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, failure -> java.util.logging.Logger.getLogger("MacroRuntime").severe("잡히지 않은 예외: ${failure.javaClass.simpleName}") },
    )

    // A macro the market blocked cannot be turned on again, by any path: the store is where they all end.
    private val macros by lazy { MacroStore(File(app.filesDir, "macros"), blocked = { market.links.isDenied(it) }) }
    private val runs by lazy { JsonRunStore(File(app.filesDir, "runs"), protect = ::inLedger) }
    private val ledger by lazy { FiringLedger(DiskLedgerFile(File(app.filesDir, "firing-ledger"))) }
    private val uiPreferences = app.getSharedPreferences("run_ui", Application.MODE_PRIVATE)
    private val settings = app.getSharedPreferences("dalkak_settings", Application.MODE_PRIVATE)
    private val alarms by lazy { AndroidAlarmPort(app) }
    private val systemNotices = AndroidNotices(app, app.getSharedPreferences("notices", Application.MODE_PRIVATE))
    private val disk = Mutex()
    private val mutableSnapshot = MutableStateFlow(DalkakSnapshot())
    private val mutableHealth = MutableStateFlow(HealthReport.Empty)
    private val mutableIntentEnabled = MutableStateFlow(settings.getBoolean(INTENT_TRIGGERS, false))
    private val messages = Channel<Int>(Channel.BUFFERED)
    private val mutableFailureAlerts = MutableStateFlow(settings.getBoolean(FAILURE_ALERTS, true))
    private val mutableOutboxChanges = MutableStateFlow(0)
    private val connectivity by lazy { AndroidConnectivity(app) }
    private val outboxAlarm by lazy { AndroidOutboxAlarm(app) }
    private val noticeGate = DailyGate(
        { app.getSharedPreferences("notices", Application.MODE_PRIVATE).getLong(it, 0L) },
        { key, time -> app.getSharedPreferences("notices", Application.MODE_PRIVATE).edit { putLong(key, time) } },
        System::currentTimeMillis,
    )

    val failureAlertsEnabled: StateFlow<Boolean> = mutableFailureAlerts.asStateFlow()

    /** Counts up whenever the delivery queue changes, so an open run screen reads it again. */
    val outboxChanges: StateFlow<Int> = mutableOutboxChanges.asStateFlow()

    private val alerts by lazy {
        FailureAlerts(
            enabled = { mutableFailureAlerts.value },
            poster = AndroidAlertPoster(app),
            text = AndroidAlertText(app),
            nameOf = { id -> mutableSnapshot.value.macros.firstOrNull { it.document.metadata.id == id }?.document?.metadata?.name ?: id },
            dailyAllowed = noticeGate::allow,
        )
    }

    /** Runs the widget and the tile started that have no record yet. */
    val launcherRuns = LauncherRuns()
    val launcherBindings by lazy { LauncherBindings(app.getSharedPreferences("launchers", Application.MODE_PRIVATE)) }

    /** Requests that could not go out because the device was offline; sent when it can, at least once. */
    val outbox: Outbox by lazy {
        Outbox(
            store = OutboxStore(File(app.filesDir, "outbox")),
            // A late result never makes the record folder of a macro that is being deleted or is gone.
            results = DeliveryStore(File(app.filesDir, "runs")) { id ->
                id !in ledger.current()?.deleting?.keys.orEmpty() && macros.idsOnDisk()?.contains(id) != false
            },
            transport = HandlerTransport(AndroidActions.httpHandler(app, market = marketHttpPolicy)),
            connectivity = connectivity,
            scope = scope,
            clock = System::currentTimeMillis,
            alarm = { at ->
                try {
                    outboxAlarm.set(at)
                } catch (failure: SecurityException) {
                    java.util.logging.Logger.getLogger("MacroRuntime").warning("전송 알람을 걸지 못했습니다.")
                }
            },
            wake = CountedWake(AndroidWakeLock(app), WAKE_LIMIT_MILLIS),
            deleting = { ledger.current()?.deleting?.keys },
            // The run must still be alive in the ledger: one cut off by its macro's deletion (orphaned), or of an older
            // generation of the id, queues nothing, so the result of a send cannot bring a deleted macro's folder back.
            admits = { macroId, runId -> admitsRun(ledger.current(), macroId, runId) },
            onFailed = { result ->
                alerts.deliveryFailed(result)
                refreshUndelivered()
            },
            onChanged = {
                mutableOutboxChanges.update { it + 1 }
                triggers.updateService()
                refreshHealth()
            },
        )
    }

    // ---- market -------------------------------------------------------------------------------

    /** Macros that came from the market follow the stricter HTTP rules (their link file is what says so). */
    private val marketHttpPolicy by lazy {
        MarketHttpPolicy(isMarketMacro = { market.links.isMarketMacro(it) }, isDenied = { market.links.mayNotRun(it) })
    }

    /** What the market asks of the macro files. Reads go to the disk, not the snapshot: the sync may run before the screen's list is read. */
    private val marketHost = object : MarketHost {
        override fun macroIdsOnDisk(): Set<String>? = macros.idsOnDisk()

        override fun isEnabled(macroId: String): Boolean = macros.load(macroId)?.document?.metadata?.enabled == true

        override fun nameOf(macroId: String): String = macros.load(macroId)?.document?.metadata?.name ?: macroId

        override suspend fun disable(macroId: String): Boolean {
            triggers.awaitReady()
            return writeMacro(ids = listOf(macroId)) { macros.setEnabled(macroId, false) } != null
        }

        override fun dropQueued(macroId: String) {
            try {
                outbox.deleteMacro(macroId)
            } catch (_: IOException) {
                // The requests stay on disk, but the HTTP step refuses a denied macro, so none of them is sent.
                java.util.logging.Logger.getLogger("MacroRuntime").warning("차단된 매크로의 대기열을 비우지 못했습니다.")
            }
        }

        override fun runsBetween(macroId: String, fromMs: Long, toMs: Long): Int =
            runs.countStartedBetween(macroId, Instant.ofEpochMilli(fromMs), Instant.ofEpochMilli(toMs))

        override suspend fun takenIds(): Set<String>? {
            triggers.awaitReady()
            val onDisk = withContext(Dispatchers.IO) { macros.idsOnDisk() } ?: return null
            return onDisk + market.links.all().keys + market.links.unreadableIds + ledger.current()?.deleting?.keys.orEmpty()
        }

        override suspend fun saveNew(localId: String, yaml: String): Boolean =
            writeMacro(ids = listOf(localId)) { macros.save(yaml) } != null

        override suspend fun delete(localId: String) = this@MacroRuntime.delete(localId)

        override suspend fun yamlOf(localId: String): String? = withContext(Dispatchers.IO) { macros.load(localId)?.yaml }

        override suspend fun replace(localId: String, expected: String, yaml: String): Boolean =
            writeMacro(ids = listOf(localId)) {
                // Under the disk lock: an edit made since the update screen read the file is not overwritten.
                require(macros.load(localId)?.yaml == expected) { "매크로가 그사이 바뀌었습니다." }
                macros.save(yaml, localId)
            } != null
    }

    val market: MarketHub by lazy {
        MarketHub(
            filesDirectory = app.filesDir,
            // A release build connects over https only.
            config = MarketConfig(BuildConfig.MARKET_URL, BuildConfig.MARKET_ANON_KEY, allowCleartext = BuildConfig.DEBUG),
            transport = HttpMarketTransport(),
            isFullBuild = BuildConfig.IS_FULL,
            host = marketHost,
            notifier = AndroidMarketNotifier(app),
            schedule = { AndroidMarketAlarm(app).set(it) },
        )
    }

    /** The alarm of the daily sync went off. [done] is called when the sync has ended (the broadcast is held until then). */
    fun syncMarket(done: () -> Unit) {
        scope.launch {
            try {
                triggers.awaitReady()
                market.syncNow()
            } finally {
                done()
            }
        }
    }

    val snapshot: StateFlow<DalkakSnapshot> = mutableSnapshot.asStateFlow()
    val health: StateFlow<HealthReport> = mutableHealth.asStateFlow()
    val intentTriggersEnabled: StateFlow<Boolean> = mutableIntentEnabled.asStateFlow()
    val notices get() = messages.receiveAsFlow()

    private val pipeline by lazy {
        RunPipeline(
            scope = scope,
            macros = macros,
            runs = runs,
            ledger = ledger,
            executorFor = { lookup ->
                Executor(
                    AndroidActions(app, MacroSwitch { id, enabled -> switchMacro(id, enabled) }, outbox, connectivity, marketHttpPolicy), AndroidConditions(app),
                    macroLookup = lookup, summarizeActionInput = ::summarizeActionInput,
                )
            },
            messages = AndroidRunMessages(app),
            hashOf = ::macroYamlHash,
            onRecorded = ::afterRecorded,
            onRecordSaved = { record, kind, source ->
                // The source comes from the firing in the ledger, not from memory: a restart's recovered record keeps it.
                alerts.runRecorded(record, kind, startedAway = isLauncherSource(source))
                // The record is in the snapshot already (onRecorded came first): the widget and the tile show the result.
                if (launcherRuns.finish(record.id) != null) LauncherSurfaces.refresh(app)
            },
            deleteQueued = { outbox.deleteMacro(it) },
            marketDenied = { market.links.mayNotRun(it) },
            marketMacro = { market.links.isMarketMacro(it) },
            forgetLaunchers = {
                launcherBindings.forgetMacro(it)
                LauncherSurfaces.refresh(app)
            },
            onWriteFailed = { messages.trySend(R.string.run_record_write_failed) },
            wake = CountedWake(AndroidWakeLock(app), WAKE_LIMIT_MILLIS),
        )
    }

    /** The firing ledger, the plan and the alarms. The receivers talk to this directly. */
    val triggers: TriggerRuntime by lazy {
        TriggerRuntime(
            scope = scope, macros = macros, pipeline = pipeline, ledger = ledger, alarms = alarms,
            supervisor = ServiceSupervisor(AndroidServicePort(app), systemNotices, ServiceStatus.running),
            notices = systemNotices, messages = AndroidRunMessages(app), clock = AndroidClock(),
            docs = { mutableSnapshot.value.macros.map { it.document } },
            unreadableIds = { mutableSnapshot.value.broken.map { it.id }.toSet() },
            listingKnown = { listingRead },
            bootCount = { BootReceiver.bootCount(app) },
            intentEnabled = { mutableIntentEnabled.value },
            ownPackage = app.packageName,
            extraServiceNeed = { outbox.pending > 0 },
        )
    }

    /** Runs in flight or waiting. A run keeps the foreground service up. */
    val activeRuns: Int get() = triggers.activeRuns

    fun serviceRejected() = triggers.serviceRejected()

    /** A run id the ledger still holds: its record must not be pruned. Throws while the ledger is unknown (nothing is pruned then). */
    private fun inLedger(): (String) -> Boolean {
        val state = ledger.current() ?: throw IOException("발동 장부를 알 수 없습니다.")
        return { id -> id in state.firings || state.slots.values.any { it.firingId == id } }
    }

    /**
     * The order is the point. What a process that died left in the ledger is settled first. Then the
     * snapshot, then the plan is published, the slots are put in line and the boot is checked; only then do
     * this process's firings run ([TriggerRuntime.releaseStart]).
     */
    fun start() {
        scope.launch { ServiceStatus.running.collect { refreshHealth() } }
        scope.launch(Dispatchers.IO) {
            val initial = guarded(R.string.storage_read_failed) {
                // First thing after a start: deletions and firings a process that died left in the ledger.
                triggers.recoverStale(macros.idsOnDisk())
                // The folder is read after that, so a macro whose deletion just ended is not in the snapshot (nor in the first plan).
                // Throws when the folder cannot be listed: then nothing below runs and the start leaves alarms alone.
                val listing = macros.listAll().withoutDeleted()
                val onDisk = macros.idsOnDisk()
                // Cleanups that remove by absence run only when both the ledger and the macro folder are known.
                if (onDisk != null && triggers.ledgerKnown()) {
                    runs.deleteOrphans(onDisk)
                    outbox.deleteOrphans(onDisk)
                    removeOldLedgerFiles()
                }
                val ids = listing.macros.map { it.document.metadata.id }.toSet()
                DalkakSnapshot(
                    loading = false,
                    macros = listing.macros,
                    broken = listing.broken,
                    records = ids.flatMap { runs.listSummaries(it) }.sortedByDescending { it.startedAt },
                    unreviewedFailures = runs.listUnreviewedFailures(ids + listing.broken.map { it.id }, reviewedIds()),
                    todayCounts = countToday(ids),
                    undelivered = unreviewedDeliveries(ids),
                )
            }
            listingRead = initial != null
            mutableSnapshot.value = initial ?: DalkakSnapshot(loading = false)
            // An unreadable macro folder looks like "no macros": then only the plan is published (see listingKnown).
            triggers.releaseStart()
            // After the plan: the ledger is known now, so the queue can tell which macros are being deleted.
            outbox.start()
            refreshHealth()
            // Widgets drawn before the macros were read had only a remembered name.
            LauncherSurfaces.refresh(app)
            // The daily market sync: set again at every start (alarms are lost with the process' updates and reboots).
            market.scheduleNext()
            // A block whose macro could not be turned off before the process ended is applied now.
            market.reapplyDenied()
        }
    }

    /**
     * The files of the ledger before it was one file (arrival marks, schedule, state, run journal). The branch
     * that wrote them never shipped, so they are not converted: they go.
     */
    private fun removeOldLedgerFiles() {
        val folder = File(app.filesDir, "firing-ledger")
        listOf(File(app.filesDir, "run-journal"), File(folder, "arrived"), File(folder, "schedule.json"), File(folder, "state.json"),
            File(folder, "schedule.broken.json"), File(folder, "state.broken.json"))
            .forEach { if (!it.deleteRecursively()) java.util.logging.Logger.getLogger("MacroRuntime").warning("옛 장부 파일을 지우지 못했습니다: ${it.name}") }
    }

    @Volatile
    private var listingRead = true

    // ---- macros -------------------------------------------------------------------------------

    suspend fun save(editorId: String, yaml: String, previousId: String?): StoredMacro? =
        scope.async {
            val parsed = (MacroParser().parse(yaml) as? ParseResult.Success)?.document
            val id = parsed?.metadata?.id
            if (id != null && parsed.metadata.enabled && market.links.isDenied(id)) {
                messages.trySend(R.string.market_blocked_cannot_enable)
                return@async null
            }
            writeMacro(editorId, listOfNotNull(id)) { macros.save(yaml, previousId ?: mutableSnapshot.value.savedEditorIds[editorId]) }
        }.await()

    /**
     * A copy of a market macro is the user's own macro (no link, no strict checks) and starts off. A blocked macro, or
     * one the server does not know, is not copied: that would hand out what the market took away.
     */
    suspend fun duplicate(id: String, newId: String, newName: String): StoredMacro? {
        if (market.links.isDenied(id)) {
            messages.trySend(R.string.market_blocked_cannot_duplicate)
            return null
        }
        val fromMarket = market.links.isMarketMacro(id)
        val copy = writeMacro(ids = listOf(id, newId)) { macros.duplicate(id, newId, newName, off = fromMarket) }
        // The copy remembers which market macro it came from, so its upload can say `forked_from` (when it may).
        if (copy != null && fromMarket) withContext(Dispatchers.IO) { market.recordFork(newId, id) }
        return copy
    }

    fun setEnabled(id: String, enabled: Boolean) {
        if (enabled && market.links.isDenied(id)) {
            messages.trySend(R.string.market_blocked_cannot_enable)
            return
        }
        scope.launch { writeMacro(ids = listOf(id)) { macros.setEnabled(id, enabled) } }
    }

    private class SwitchRefused(val result: MacroSwitchResult) : RuntimeException()

    /**
     * What `macro.enable` and `macro.disable` call. It goes the same way as a save from the screen
     * ([writeMacro]: the disk lock, the ledger check, the plan applied afterwards). A macro that is missing,
     * being deleted or unreadable is refused with the reason. A run that disables its own macro goes on to its end.
     */
    private suspend fun switchMacro(id: String, enabled: Boolean): MacroSwitchResult {
        if (triggers.deletionPending(id)) return MacroSwitchResult.DELETING
        // The check under the lock can see a deletion that began after the first one above.
        var deleting = false
        val saved = try {
            writeMacro(ids = listOf(id), onBusy = { deleting = true }) {
                when (macros.loadResult(id)) {
                    is LoadResult.Loaded -> macros.setEnabled(id, enabled)
                    is LoadResult.Broken -> throw SwitchRefused(MacroSwitchResult.UNREADABLE)
                    LoadResult.Missing -> throw SwitchRefused(MacroSwitchResult.NOT_FOUND)
                }
            }
        } catch (refused: SwitchRefused) {
            return refused.result
        }
        return when {
            saved != null -> MacroSwitchResult.DONE
            deleting -> MacroSwitchResult.DELETING
            else -> MacroSwitchResult.WRITE_FAILED
        }
    }

    /**
     * The macro leaves the screen first (a plan made from then on does not see it), then the ledger takes the
     * deletion ([TriggerRuntime.deleteMacro]): from the moment that is written the macro is deleted for good, and
     * its file and records go, tried again until they do. When the deletion could not be written, nothing was
     * deleted and the screen reads the disk again.
     */
    fun delete(id: String) {
        scope.launch {
            disk.withLock {
                mutableSnapshot.update { state ->
                        state.copy(
                            macros = state.macros.filterNot { it.document.metadata.id == id },
                            broken = state.broken.filterNot { it.id == id },
                            records = state.records.filterNot { it.macroId == id },
                            unreviewedFailures = state.unreviewedFailures.filterNot { it.macroId == id },
                            todayCounts = state.todayCounts - id,
                            undelivered = state.undelivered.filterNot { it.macroId == id },
                            savedEditorIds = state.savedEditorIds.filterValues { it != id },
                        )
                    }
                var confirmed = false
                val deleted = try {
                    guarded(R.string.storage_delete_failed) { withContext(Dispatchers.IO) { triggers.deleteMacro(id) } }.also { confirmed = it != null }
                } catch (pending: RunPipeline.DeletionPending) {
                    // The macro is deleted; its file or records could not go yet. It ends by itself, and the id is not free until then.
                    messages.trySend(R.string.storage_delete_pending)
                    confirmed = true
                    null
                }
                // A macro from the market leaves a link marked "removed" that the next sync reports. Only a deletion that
                // is certain marks it (a deletion that did not begin leaves the macro and its link as they were). If the
                // mark cannot be written, the sync finds the macro gone from the disk.
                if (confirmed) withContext(Dispatchers.IO) {
                    try {
                        market.links.markRemoved(id)
                    } catch (_: IOException) {
                        java.util.logging.Logger.getLogger("MacroRuntime").warning("마켓 연결 정보를 지움 표시하지 못했습니다.")
                    }
                    market.forgetFork(id)
                }
                if (deleted == null) guarded(R.string.storage_read_failed) {
                    val listing = withContext(Dispatchers.IO) { macros.listAll().withoutDeleted() }
                    mutableSnapshot.update { it.copy(macros = listing.macros, broken = listing.broken) }
                }
            }
            syncPlan()
        }
    }

    /**
     * [ids] are the ids [write] touches. They are checked here, under the lock that [delete] holds for the whole
     * deletion, with the ledger read: an id whose deletion has begun and not ended (file or records may still be
     * there) is refused. A ledger that cannot be read cannot say, so nothing is written then.
     */
    private suspend fun writeMacro(
        editorId: String? = null,
        ids: List<String>,
        onBusy: () -> Unit = {},
        write: () -> StoredMacro,
    ): StoredMacro? = guarded(R.string.storage_write_failed) {
        writeThenSync(
            disk,
            free = { withContext(Dispatchers.IO) { triggers.idsFree(ids) } },
            busy = {
                messages.trySend(R.string.storage_id_being_deleted)
                onBusy()
            },
            write = { withContext(Dispatchers.IO) { write() } },
            record = { saved ->
                val listing = withContext(Dispatchers.IO) { macros.listAll().withoutDeleted() }
                listingRead = true
                mutableSnapshot.update { state ->
                    val editors = if (editorId == null) state.savedEditorIds else state.savedEditorIds + (editorId to saved.document.metadata.id)
                    state.copy(macros = listing.macros, broken = listing.broken, savedEditorIds = editors)
                }
            },
            sync = { syncPlan() },
        )
    }

    // ---- records ------------------------------------------------------------------------------

    private fun reviewedDeliveries() = uiPreferences.getStringSet(REVIEWED_DELIVERIES, null).orEmpty()

    private fun unreviewedDeliveries(macroIds: Collection<String>): List<DeliveryResult> = try {
        val reviewed = reviewedDeliveries()
        DeliveryStore(File(app.filesDir, "runs")).failed(macroIds).filter { it.id !in reviewed }
    } catch (failure: RuntimeException) {
        emptyList()
    }

    /** A queued request ended in failure: the home screen and the status check list it until its run is opened. */
    private fun refreshUndelivered() {
        scope.launch(Dispatchers.IO) {
            val ids = mutableSnapshot.value.macros.map { it.document.metadata.id }
            val failed = unreviewedDeliveries(ids)
            mutableSnapshot.update { it.copy(undelivered = failed) }
            refreshHealth()
        }
    }

    /** What a run's screen shows of its queued requests: waiting ones and ended ones, never their content. */
    suspend fun deliveries(macroId: String, runId: String): List<DeliveryView> =
        withContext(Dispatchers.IO) { outbox.viewsFor(macroId, runId) }

    fun setFailureAlertsEnabled(enabled: Boolean) {
        settings.edit { putBoolean(FAILURE_ALERTS, enabled) }
        mutableFailureAlerts.value = enabled
        refreshHealth()
    }

    fun markReviewed(record: RunRecord) {
        val seen = mutableSnapshot.value.undelivered.filter { it.runId == record.id }
        if (seen.isNotEmpty()) {
            uiPreferences.edit { putStringSet(REVIEWED_DELIVERIES, reviewedDeliveries() + seen.map { it.id }) }
            mutableSnapshot.update { state -> state.copy(undelivered = state.undelivered.filterNot { it.runId == record.id }) }
            refreshHealth()
        }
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
        // A record of the macro changes what its widget and the tile show (last result).
        LauncherSurfaces.refresh(app)
    }

    // ---- running ------------------------------------------------------------------------------

    /** A run the user asked for on screen. It shares the queue and the records with trigger runs. */
    fun submitManual(macro: StoredMacro, dryRun: Boolean, trigger: TriggerEvent = TriggerEvent("manual")) = scope.launch(Dispatchers.IO) {
        // Off the main thread: accepting the run writes the ledger.
        val id = macro.document.metadata.id
        // A dry run sends and changes nothing; a real run of a blocked macro is what the block is for.
        if (!dryRun && market.links.mayNotRun(id)) {
            messages.trySend(
                when {
                    market.links.isDenied(id) -> R.string.market_blocked_cannot_run
                    market.links.get(id)?.updateRequired == true -> R.string.market_waiting_update_cannot_run
                    else -> R.string.market_waiting_cannot_run
                },
            )
            return@launch
        }
        val accepted = triggers.submitManual(macro, dryRun, trigger) {
            mutableSnapshot.value.macros.any { it.document.metadata.id == id }
        }
        messages.trySend(
            when (accepted) {
                TriggerRuntime.Manual.REQUESTED -> R.string.run_requested
                TriggerRuntime.Manual.QUEUE_FULL -> R.string.run_queue_full
                TriggerRuntime.Manual.NOT_ACCEPTED -> R.string.run_not_accepted
            },
        )
    }

    // ---- widget and quick settings tile -------------------------------------------------------

    private val launcherTapper by lazy {
        LauncherTapper(
            // The one macro file that was chosen: the list of macros and the run history (slow on a first start) are not waited for.
            // A blocked macro is not found by a press on the widget or the tile.
            load = { id -> if (market.links.isDenied(id)) null else macros.load(id) },
            deleting = triggers::deletionPending,
            runs = launcherRuns,
            ledgerReady = {
                withTimeoutOrNull(LEDGER_WAIT_MILLIS) {
                    while (!triggers.canAccept()) delay(LEDGER_POLL_MILLIS)
                    true
                } == true
            },
            submit = { macro, event, runId ->
                val id = macro.document.metadata.id
                // The file read for this press is still the macro's file (a deletion and a new macro under the same id between would differ).
                triggers.submitManual(macro, false, event, runId) { macros.load(id)?.yaml == macro.yaml }
            },
        )
    }

    /**
     * A press on the widget or the tile. Reads the chosen macro's file and accepts the firing in the ledger like a run
     * from the screen does, without waiting for the macro list or the run history; the run itself waits for the start
     * in [TriggerRuntime]. A press that cannot be accepted by the deadline is noted ([launcherRefused]): the widget says
     * "could not run". Off the main thread: it reads the file and writes the ledger.
     */
    suspend fun tapLauncher(macroId: String, source: LauncherSource): TapResult = withContext(Dispatchers.IO) {
        launcherTapper.tap(macroId, source).also {
            LauncherSurfaces.refresh(app)
            when (it) {
                TapResult.STARTED, TapResult.QUEUE_FULL -> redrawLater(LauncherRuns.STALE_MILLIS)
                TapResult.NOT_ACCEPTED, TapResult.NOT_READY -> redrawLater(LauncherRuns.REFUSED_MILLIS)
                TapResult.NOT_FOUND -> Unit
            }
        }
    }

    /** A press that did not finish in time: the widget says it could not run (and is drawn again when that ends). */
    fun launcherRefused(macroId: String) {
        launcherRuns.refuse(macroId)
        LauncherSurfaces.refresh(app)
        redrawLater(LauncherRuns.REFUSED_MILLIS)
    }

    /** "Running" and "could not run" end by the clock: the surfaces are drawn again just after, so neither stays on for good. */
    private fun redrawLater(afterMillis: Long) {
        scope.launch {
            delay(afterMillis + 1_000L)
            LauncherSurfaces.refresh(app)
        }
    }

    /** What a widget or the tile shows now; null while the macros are not read yet. */
    fun launcherStateOf(macroId: String?, source: LauncherSource): LauncherState? {
        val snapshot = mutableSnapshot.value
        if (snapshot.loading) return null
        val deleting = ledger.current()?.deleting?.keys.orEmpty()
        return launcherState(
            macroId, source, snapshot.macros.map { it.document }, deleting, snapshot.records,
            running = macroId != null && launcherRuns.running(macroId),
            refused = macroId != null && launcherRuns.refused(macroId),
        )
    }

    // ---- triggers and service -----------------------------------------------------------------

    /** Puts alarms and the service in line with the enabled macros. Only what differs is touched. */
    fun syncTriggers() {
        scope.launch { syncPlan() }
    }

    private suspend fun syncPlan() {
        triggers.awaitReady()
        // The folder is read again at every chance (screen, save): a file that could not be read may be readable now
        // (its slots and provisional boot firings are settled by that), and a folder that could not be listed may list.
        // While it cannot be listed the plan is not applied and accepted firings wait.
        disk.withLock {
            val listing = guarded(R.string.storage_read_failed) { withContext(Dispatchers.IO) { macros.listAll().withoutDeleted() } }
            if (listing != null) mutableSnapshot.update { it.copy(macros = listing.macros, broken = listing.broken) }
            listingRead = listing != null
        }
        triggers.applyPlan()
        refreshHealth()
        // Every save, switch, delete and trigger change ends here: the widgets and the tile follow the macros.
        LauncherSurfaces.refresh(app)
    }

    fun setIntentTriggersEnabled(enabled: Boolean) {
        settings.edit { putBoolean(INTENT_TRIGGERS, enabled) }
        mutableIntentEnabled.value = enabled
        syncTriggers()
    }

    fun restartService() {
        scope.launch {
            triggers.awaitReady()
            triggers.updateService(force = true)
        }
    }

    // ---- health -------------------------------------------------------------------------------

    fun refreshHealth() {
        scope.launch(Dispatchers.IO) {
            if (!triggers.isReady) return@launch
            mutableHealth.value = computeHealth()
        }
    }

    // The permission name is only compared with the engine's list of what a macro needs; nothing here asks for it.
    @Suppress("InlinedApi")
    private fun computeHealth(): HealthReport {
        val snapshot = mutableSnapshot.value
        val current = triggers.plan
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
        val needs = DeviceNeeds.of(snapshot.macros.filter { it.document.metadata.enabled }.map { it.document })
        val (queued, _) = outbox.waitingSummary()
        val oldestUndelivered = snapshot.undelivered.minByOrNull { it.finishedAtMillis }
        val alertsNeeded = mutableFailureAlerts.value && snapshot.macros.any { it.document.metadata.enabled }
        val others = current.problems.filter { it.kind != ProblemKind.SSID_NOT_SUPPORTED }
        return HealthCheck.evaluate(
            HealthInput(
                opensScreens = needs.opensScreens,
                // Android 10 (API 29) is where the background start limit, and so this permission's use, begins.
                overlayAllowed = Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(app),
                openNoticeAllowed = canPostOpenNotice(app),
                usesSilentRinger = needs.mayBeSilent,
                policyAccessAllowed = app.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted,
                needsService = current.needsService || queued > 0,
                usesExactTime = current.usesExactTime,
                usesIntentTrigger = current.usesIntent,
                usesNotifications = notifies || alertsNeeded,
                serviceRunning = ServiceStatus.running.value,
                batteryOptimizationIgnored = app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName),
                canScheduleExactAlarms = alarms.canScheduleExact(),
                notificationsAllowed = app.getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
                intentTriggersEnabled = mutableIntentEnabled.value,
                systemIssuesLast24h = issues.size,
                latestIssueMacroId = issues.maxByOrNull { it.endedAt }?.macroId,
                usesNotificationTrigger = current.usesNotification,
                notificationAccessAllowed = app.packageName in NotificationManagerCompat.getEnabledListenerPackages(app),
                usesSmsReceive = BuildConfig.IS_FULL && current.usesSms,
                smsReceiveAllowed = app.checkSelfPermission(SmsPermissions.RECEIVE) == PackageManager.PERMISSION_GRANTED,
                usesSmsSend = BuildConfig.IS_FULL && needs.sendsSms,
                smsSendAllowed = app.checkSelfPermission(SmsPermissions.SEND) == PackageManager.PERMISSION_GRANTED,
                unsupportedSsidTriggers = current.problems.count { it.kind == ProblemKind.SSID_NOT_SUPPORTED },
                firstUnsupportedSsidMacroId = current.problems.firstOrNull { it.kind == ProblemKind.SSID_NOT_SUPPORTED }?.macroId,
                problemTriggers = others.size,
                firstProblemMacroId = others.firstOrNull()?.macroId,
                unreadableFiles = snapshot.broken.size,
                firstUnreadableId = snapshot.broken.firstOrNull()?.id,
                scheduleSaveFailed = triggers.scheduleSaveFailed,
                ledgerDamage = triggers.ledgerDamageLast24h(),
                ledgerUnreadable = triggers.ledgerUnreadable,
                unarmedAlarms = triggers.unarmedAlarms,
                pendingOutcomes = triggers.pendingOutcomes(),
                pendingDeletions = triggers.pendingDeletions(),
                undelivered = snapshot.undelivered.size,
                oldestUndeliveredHours = oldestUndelivered?.let { (System.currentTimeMillis() - it.finishedAtMillis).coerceAtLeast(0L) / 3_600_000L } ?: 0L,
                oldestUndeliveredMacroId = oldestUndelivered?.macroId,
                queuedDeliveries = queued,
            ),
        )
    }

    // ---- helpers ------------------------------------------------------------------------------

    /** A macro whose deletion has begun is deleted, whatever its file still says: it is not listed and not planned. */
    private fun MacroListing.withoutDeleted() = without(triggers::deletionPending)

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
        } catch (pending: RunPipeline.DeletionPending) {
            throw pending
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
        private const val FAILURE_ALERTS = "failure_alerts_enabled"
        private const val REVIEWED_DELIVERIES = "reviewed_deliveries"
        private const val WAKE_LIMIT_MILLIS = 10L * 60_000L
        // Less than the time a broadcast may be held ([LauncherTapReceiver]).
        private const val LEDGER_WAIT_MILLIS = 6_000L
        private const val LEDGER_POLL_MILLIS = 250L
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
    override fun notificationsTooOften(limit: Int) = app.getString(R.string.run_dropped_notifications_too_often, limit)
    override fun smsTooOften(limit: Int) = app.getString(R.string.run_dropped_sms_too_often, limit)
    override fun missedWhileOff() = app.getString(R.string.run_missed_while_off)
    override fun notStartedJournal() = app.getString(R.string.run_not_started_journal)
    override fun notStartedTriggerChanged() = app.getString(R.string.run_not_started_trigger_changed)
    override fun notStartedArrived() = app.getString(R.string.run_not_started_arrived)
    override fun unexpectedFailure() = app.getString(R.string.run_failed_unexpected)
    override fun detailLost() = app.getString(R.string.run_detail_lost)
    override fun notStartedBootUnreadable() = app.getString(R.string.run_not_started_boot_unreadable)
    override fun notStartedMarketDenied() = app.getString(R.string.market_blocked_cannot_run)
}

/**
 * The disk lock, the id check ([free], [busy] when it fails), the file write, the snapshot ([record]), then the plan
 * ([sync]). Waiting for the lock can be cancelled. From the write on nothing is: a step that times out or is
 * cancelled after the file changed must still bring the snapshot and the alarms in line with it. Null when refused.
 */
internal suspend fun <T : Any> writeThenSync(
    disk: Mutex,
    free: suspend () -> Boolean,
    busy: () -> Unit,
    write: suspend () -> T,
    record: suspend (T) -> Unit,
    sync: suspend () -> Unit,
): T? {
    val saved = disk.withLock {
        if (!free()) {
            busy()
            return@withLock null
        }
        withContext(NonCancellable) { write().also { record(it) } }
    }
    if (saved != null) withContext(NonCancellable) { sync() }
    return saved
}
