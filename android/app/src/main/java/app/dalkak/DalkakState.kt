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
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.MacroLookup
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.store.JsonRunStore
import app.dalkak.store.MacroStore
import app.dalkak.store.StoredMacro
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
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
    val records: List<RunRecord> = emptyList(),
    val reviewedFailures: Set<String> = emptySet(),
    val explainNotifications: Boolean = false,
)

class DalkakState(private val app: Application) : AndroidViewModel(app) {
    private val macros by lazy { MacroStore(File(app.filesDir, "macros")) }
    private val runs by lazy { JsonRunStore(File(app.filesDir, "runs")) }
    private val preferences = app.getSharedPreferences("run_ui", Application.MODE_PRIVATE)
    private val disk = Mutex()
    private val queues = mutableMapOf<String, Mutex>()
    private val pendingPermission = mutableListOf<ManualRun>()
    private val mutableSnapshot = MutableStateFlow(DalkakSnapshot())
    val snapshot = mutableSnapshot.asStateFlow()
    private val messages = Channel<Int>(Channel.BUFFERED)
    val notices = messages.receiveAsFlow()

    init {
        viewModelScope.launch {
            val initial = guarded(R.string.storage_read_failed) {
                withContext(Dispatchers.IO) {
                    DalkakSnapshot(
                        loading = false,
                        macros = macros.list(),
                        records = runs.list(),
                        reviewedFailures = preferences.getStringSet(REVIEWED_FAILURES, null).orEmpty().toSet(),
                    )
                }
            }
            mutableSnapshot.value = initial ?: DalkakSnapshot(loading = false)
        }
    }

    suspend fun save(yaml: String, previousId: String?): StoredMacro? =
        writeMacro(previousId) { macros.save(yaml, previousId) }

    suspend fun duplicate(id: String, newId: String, newName: String): StoredMacro? =
        writeMacro(null) { macros.duplicate(id, newId, newName) }

    fun setEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch { writeMacro(id) { macros.setEnabled(id, enabled) } }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            disk.withLock {
                guarded(R.string.storage_delete_failed) {
                    withContext(Dispatchers.IO) { macros.delete(id) }
                    mutableSnapshot.update { it.copy(macros = it.macros.filterNot { macro -> macro.document.metadata.id == id }) }
                }
            }
        }
    }

    private suspend fun writeMacro(previousId: String?, write: () -> StoredMacro): StoredMacro? =
        disk.withLock {
            guarded(R.string.storage_write_failed) {
                val saved = withContext(Dispatchers.IO) { write() }
                mutableSnapshot.update { state ->
                    val remaining = state.macros.filterNot {
                        it.document.metadata.id == previousId || it.document.metadata.id == saved.document.metadata.id
                    }
                    state.copy(macros = (remaining + saved).sortedBy { it.document.metadata.name })
                }
                saved
            }
        }

    fun markReviewed(record: RunRecord) {
        val current = snapshot.value
        val retained = current.records.asSequence().map { it.id }.toSet()
        val reviewed = (current.reviewedFailures + record.id).intersect(retained)
        if (reviewed == current.reviewedFailures) return
        preferences.edit { putStringSet(REVIEWED_FAILURES, reviewed) }
        mutableSnapshot.update { it.copy(reviewedFailures = reviewed) }
    }

    fun requestRun(document: MacroDoc, dryRun: Boolean, trigger: TriggerEvent = TriggerEvent("manual")) {
        val request = ManualRun(document, RunContext(trigger, dryRun = dryRun))
        viewModelScope.launch {
            val availableMacros = snapshot.value.macros.associateBy { it.document.metadata.id }
            val lookup = MacroLookup { availableMacros[it]?.document }
            val requiresPermission = !dryRun && document.metadata.enabled &&
                Build.VERSION.SDK_INT >= 33 &&
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !preferences.getBoolean(ASKED_NOTIFICATIONS, false) &&
                requiresNotifications(document, lookup)
            if (requiresPermission) {
                pendingPermission += request
                mutableSnapshot.update { it.copy(explainNotifications = true) }
            } else {
                enqueue(request)
            }
        }
    }

    fun dismissNotificationExplanation() {
        mutableSnapshot.update { it.copy(explainNotifications = false) }
    }

    fun resumeRunsAfterPermission() {
        dismissNotificationExplanation()
        if (pendingPermission.isEmpty()) return
        preferences.edit { putBoolean(ASKED_NOTIFICATIONS, true) }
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
        val id = request.document.metadata.id
        val queue = queues.getOrPut(id, ::Mutex)
        messages.trySend(R.string.run_requested)
        viewModelScope.launch {
            queue.withLock {
                val availableMacros = snapshot.value.macros.associateBy { it.document.metadata.id }
                val executor = Executor(
                    AndroidActions(app),
                    AndroidConditions(app),
                    macroLookup = MacroLookup { availableMacros[it]?.document },
                )
                val updated = guarded(R.string.run_record_write_failed) {
                    withContext(Dispatchers.IO) {
                        // The callback also receives the engine's redacted record on cancellation.
                        executor.run(request.document, request.context) { record ->
                            runs.save(record.withoutHttpRequestPayloads())
                        }
                        runs.list(id)
                    }
                }
                if (updated != null) {
                    mutableSnapshot.update { state ->
                        val records = state.records.filterNot { it.macroId == id } + updated
                        state.copy(records = records.sortedByDescending { it.startedAt })
                    }
                    messages.trySend(R.string.run_record_saved)
                }
            }
        }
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

    private data class ManualRun(val document: MacroDoc, val context: RunContext)

    private companion object {
        const val REVIEWED_FAILURES = "reviewed_failures"
        const val ASKED_NOTIFICATIONS = "asked_notifications"
    }
}

internal fun RunRecord.withoutHttpRequestPayloads(): RunRecord =
    copy(steps = steps.map { step ->
        // Literal credentials need the same protection as declared secret variables.
        if (step.typeId == "http.request") step.copy(input = step.input - setOf("headers", "body")) else step
    })
