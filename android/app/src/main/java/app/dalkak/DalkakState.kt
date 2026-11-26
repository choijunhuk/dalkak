package app.dalkak

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.dalkak.actions.AndroidActions
import app.dalkak.actions.AndroidConditions
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.MacroLookup
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.store.JsonRunStore
import app.dalkak.store.MacroStore
import app.dalkak.store.RunPage
import app.dalkak.store.RunSummary
import app.dalkak.store.StoredMacro
import app.dalkak.store.StoredRun
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class DalkakSnapshot(
    val loading: Boolean = true,
    val macros: List<StoredMacro> = emptyList(),
    val records: List<RunSummary> = emptyList(),
    val unreviewedFailures: List<RunSummary> = emptyList(),
    val todayCounts: Map<String, Int> = emptyMap(),
    val savedEditorIds: Map<String, String> = emptyMap(),
    val explainNotifications: Boolean = false,
)

class DalkakState(private val app: Application) : AndroidViewModel(app) {
    private val macros by lazy { MacroStore(File(app.filesDir, "macros")) }
    private val runs by lazy { JsonRunStore(File(app.filesDir, "runs")) }
    private val preferences = app.getSharedPreferences("run_ui", Application.MODE_PRIVATE)
    private val disk = Mutex()
    private val queues = mutableMapOf<String, Mutex>()
    private val pendingPermission = mutableListOf<ManualRun>()
    private var permissionPromptInFlight = false
    private val mutableSnapshot = MutableStateFlow(DalkakSnapshot())
    val snapshot = mutableSnapshot.asStateFlow()
    private val messages = Channel<Int>(Channel.BUFFERED)
    val notices = messages.receiveAsFlow()

    init {
        viewModelScope.launch {
            val initial = guarded(R.string.storage_read_failed) {
                withContext(Dispatchers.IO) {
                    val stored = macros.list()
                    val ids = stored.map { it.document.metadata.id }.toSet()
                    // Skip the cleanup when the macro directory could not be read.
                    macros.idsOnDisk()?.let(runs::deleteOrphans)
                    DalkakSnapshot(
                        loading = false,
                        macros = stored,
                        records = ids.flatMap { runs.listSummaries(it) }.sortedByDescending { it.startedAt },
                        unreviewedFailures = runs.listUnreviewedFailures(ids, reviewedIds()),
                        todayCounts = countToday(ids),
                    )
                }
            }
            mutableSnapshot.value = initial ?: DalkakSnapshot(loading = false)
        }
    }

    suspend fun save(editorId: String, yaml: String, previousId: String?): StoredMacro? =
        viewModelScope.async {
            writeMacro(editorId) {
                macros.save(yaml, previousId ?: snapshot.value.savedEditorIds[editorId])
            }
        }.await()

    suspend fun duplicate(id: String, newId: String, newName: String): StoredMacro? =
        writeMacro { macros.duplicate(id, newId, newName) }

    fun setEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch { writeMacro { macros.setEnabled(id, enabled) } }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            disk.withLock {
                guarded(R.string.storage_delete_failed) {
                    withContext(Dispatchers.IO) { macros.delete(id) }
                    queues.remove(id)
                    pendingPermission.removeAll { it.macro.document.metadata.id == id }
                    mutableSnapshot.update { state ->
                        state.copy(
                            macros = state.macros.filterNot { it.document.metadata.id == id },
                            records = state.records.filterNot { it.macroId == id },
                            unreviewedFailures = state.unreviewedFailures.filterNot { it.macroId == id },
                            todayCounts = state.todayCounts - id,
                            savedEditorIds = state.savedEditorIds.filterValues { it != id },
                            explainNotifications = state.explainNotifications && pendingPermission.isNotEmpty(),
                        )
                    }
                    withContext(Dispatchers.IO) { runs.deleteMacro(id) }
                }
            }
        }
    }

    private suspend fun writeMacro(editorId: String? = null, write: () -> StoredMacro): StoredMacro? =
        disk.withLock {
            guarded(R.string.storage_write_failed) {
                val saved = withContext(Dispatchers.IO) {
                    write()
                }
                mutableSnapshot.update { state ->
                    val id = saved.document.metadata.id
                    val remaining = state.macros.filterNot { it.document.metadata.id == id }
                    val editors = if (editorId == null) state.savedEditorIds else state.savedEditorIds + (editorId to id)
                    state.copy(macros = (remaining + saved).sortedBy { it.document.metadata.name }, savedEditorIds = editors)
                }
                saved
            }
        }

    fun markReviewed(record: RunRecord) {
        if (record.status != RunStatus.FAILED) return
        val reviewed = reviewedIds() + record.id
        preferences.edit { putStringSet(REVIEWED_FAILURES, reviewed) }
        mutableSnapshot.update { state ->
            state.copy(unreviewedFailures = state.unreviewedFailures.filterNot { it.id == record.id })
        }
        viewModelScope.launch {
            disk.withLock {
                if (snapshot.value.macros.none { it.document.metadata.id == record.macroId }) return@withLock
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
        viewModelScope.launch {
            disk.withLock {
                val ids = snapshot.value.macros.map { it.document.metadata.id }.toSet()
                val counts = withContext(Dispatchers.IO) { countToday(ids) }
                mutableSnapshot.update { it.copy(todayCounts = counts) }
            }
        }
    }

    suspend fun loadRun(macroId: String, runId: String): StoredRun? =
        withContext(Dispatchers.IO) { runs.load(macroId, runId) }

    suspend fun history(macroId: String, offset: Int, limit: Int): RunPage =
        withContext(Dispatchers.IO) { runs.history(macroId, offset, limit) }

    fun requestRun(macro: StoredMacro, dryRun: Boolean, trigger: TriggerEvent = TriggerEvent("manual")) {
        val document = macro.document
        val request = ManualRun(macro, RunContext(trigger, dryRun = dryRun))
        viewModelScope.launch {
            val availableMacros = snapshot.value.macros.associateBy { it.document.metadata.id }
            if (document.metadata.id !in availableMacros) return@launch
            val lookup = MacroLookup { availableMacros[it]?.document }
            val requiresPermission = !dryRun && document.metadata.enabled &&
                Build.VERSION.SDK_INT >= 33 &&
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !preferences.getBoolean(ASKED_NOTIFICATIONS, false) &&
                requiresNotifications(document, lookup)
            if (requiresPermission) {
                pendingPermission += request
                if (!permissionPromptInFlight) mutableSnapshot.update { it.copy(explainNotifications = true) }
            } else {
                enqueue(request)
            }
        }
    }

    fun startNotificationPermissionPrompt() {
        permissionPromptInFlight = true
        mutableSnapshot.update { it.copy(explainNotifications = false) }
    }

    fun notificationPermissionResult() {
        permissionPromptInFlight = false
        preferences.edit { putBoolean(ASKED_NOTIFICATIONS, true) }
        deferNotificationPermission()
    }

    fun deferNotificationPermission() {
        mutableSnapshot.update { it.copy(explainNotifications = false) }
        val requests = pendingPermission.toList()
        pendingPermission.clear()
        requests.forEach(::enqueue)
    }

    @RequiresApi(33)
    private suspend fun requiresNotifications(document: MacroDoc, lookup: MacroLookup): Boolean {
        val permissions = try {
            MacroValidator.permissions(document, lookup)
        } catch (_: IllegalArgumentException) {
            MacroValidator.permissions(document)
        }
        return Manifest.permission.POST_NOTIFICATIONS in permissions
    }

    private fun enqueue(request: ManualRun) {
        val id = request.macro.document.metadata.id
        if (snapshot.value.macros.none { it.document.metadata.id == id }) return
        val queue = queues.getOrPut(id, ::Mutex)
        messages.trySend(R.string.run_requested)
        viewModelScope.launch {
            queue.withLock {
                if (queues[id] !== queue) return@withLock
                val availableMacros = snapshot.value.macros.associateBy { it.document.metadata.id }
                val executor = Executor(
                    AndroidActions(app),
                    AndroidConditions(app),
                    macroLookup = MacroLookup { availableMacros[it]?.document },
                    summarizeActionInput = ::summarizeActionInput,
                )
                var completed: RunRecord? = null
                try {
                    withContext(Dispatchers.IO) {
                        // The callback also receives the engine's redacted record on cancellation.
                        executor.run(request.macro.document, request.context) { completed = it }
                    }
                } finally {
                    completed?.let { record ->
                        withContext(NonCancellable) { persistRun(id, queue, record, request.macro) }
                    }
                }
            }
        }
    }

    private suspend fun persistRun(id: String, queue: Mutex, record: RunRecord, macro: StoredMacro) {
        disk.withLock {
            if (queues[id] !== queue) return
            guarded(R.string.run_record_write_failed) {
                val (recent, failures, today) = withContext(Dispatchers.IO) {
                    runs.save(record.withoutHttpRequestPayloads(), macroYamlHash(macro.yaml))
                    val onlyThisMacro = setOf(id)
                    Triple(runs.listSummaries(id), runs.listUnreviewedFailures(onlyThisMacro, reviewedIds()), countToday(onlyThisMacro))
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
                messages.trySend(R.string.run_record_saved)
            }
        }
    }

    private fun reviewedIds() = preferences.getStringSet(REVIEWED_FAILURES, null).orEmpty()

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

    private data class ManualRun(val macro: StoredMacro, val context: RunContext)

    private companion object {
        const val REVIEWED_FAILURES = "reviewed_failures"
        const val ASKED_NOTIFICATIONS = "asked_notifications"
    }
}

internal fun macroYamlHash(yaml: String): String = MessageDigest.getInstance("SHA-256")
    .digest(yaml.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
