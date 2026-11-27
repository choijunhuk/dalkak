package app.dalkak

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.MacroLookup
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.health.HealthReport
import app.dalkak.outbox.DeliveryResult
import app.dalkak.outbox.DeliveryView
import app.dalkak.store.BrokenMacro
import app.dalkak.store.RunPage
import app.dalkak.store.RunSummary
import app.dalkak.store.StoredMacro
import app.dalkak.store.StoredRun
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DalkakSnapshot(
    val loading: Boolean = true,
    val macros: List<StoredMacro> = emptyList(),
    /** Files in the macro folder that cannot run. They are listed so they are not lost. */
    val broken: List<BrokenMacro> = emptyList(),
    val records: List<RunSummary> = emptyList(),
    val unreviewedFailures: List<RunSummary> = emptyList(),
    val todayCounts: Map<String, Int> = emptyMap(),
    val savedEditorIds: Map<String, String> = emptyMap(),
    val explainNotifications: Boolean = false,
    /** Queued requests that could not be delivered and were not looked at yet. Never their content. */
    val undelivered: List<DeliveryResult> = emptyList(),
)

/**
 * What the screens see. The work itself (stores, queue, triggers) lives in [app.dalkak.runtime.MacroRuntime],
 * which belongs to the process, so a run goes on when this ViewModel is cleared.
 */
class DalkakState(private val app: Application) : AndroidViewModel(app) {
    private val runtime = (app as DalkakApplication).runtime
    private val preferences = app.getSharedPreferences("run_ui", Application.MODE_PRIVATE)
    private val pendingPermission = mutableListOf<ManualRun>()
    private var permissionPromptInFlight = false
    private val explain = MutableStateFlow(false)

    val snapshot: StateFlow<DalkakSnapshot> = combine(runtime.snapshot, explain) { snapshot, explainNow ->
        snapshot.copy(explainNotifications = explainNow)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, runtime.snapshot.value.copy(explainNotifications = false))
    val notices = runtime.notices
    val health: StateFlow<HealthReport> = runtime.health
    val intentTriggersEnabled: StateFlow<Boolean> = runtime.intentTriggersEnabled
    val failureAlertsEnabled: StateFlow<Boolean> = runtime.failureAlertsEnabled
    val outboxChanges: StateFlow<Int> = runtime.outboxChanges

    /** A notification asked to open this run (macro id, run id); the screen takes it and sets it back to null. */
    val openRunRequest = MutableStateFlow<Pair<String, String>?>(null)

    fun setFailureAlertsEnabled(enabled: Boolean) = runtime.setFailureAlertsEnabled(enabled)

    suspend fun deliveries(macroId: String, runId: String): List<DeliveryView> = runtime.deliveries(macroId, runId)

    suspend fun save(editorId: String, yaml: String, previousId: String?): StoredMacro? =
        runtime.save(editorId, yaml, previousId)

    suspend fun duplicate(id: String, newId: String, newName: String): StoredMacro? =
        runtime.duplicate(id, newId, newName)

    fun setEnabled(id: String, enabled: Boolean) = runtime.setEnabled(id, enabled)

    fun delete(id: String) {
        pendingPermission.removeAll { it.macro.document.metadata.id == id }
        if (pendingPermission.isEmpty()) explain.value = false
        runtime.delete(id)
    }

    fun markReviewed(record: RunRecord) = runtime.markReviewed(record)

    fun refreshTodayCounts() = runtime.refreshTodayCounts()

    fun refreshHealth() = runtime.refreshHealth()

    fun syncTriggers() = runtime.syncTriggers()

    fun restartService() = runtime.restartService()

    fun setIntentTriggersEnabled(enabled: Boolean) = runtime.setIntentTriggersEnabled(enabled)

    suspend fun loadRun(macroId: String, runId: String): StoredRun? = runtime.loadRun(macroId, runId)

    suspend fun history(macroId: String, offset: Int, limit: Int): RunPage = runtime.history(macroId, offset, limit)

    fun requestRun(macro: StoredMacro, dryRun: Boolean, trigger: TriggerEvent = TriggerEvent("manual")) {
        val document = macro.document
        val request = ManualRun(macro, RunContext(trigger, dryRun = dryRun))
        viewModelScope.launch {
            val availableMacros = runtime.snapshot.value.macros.associateBy { it.document.metadata.id }
            if (document.metadata.id !in availableMacros) return@launch
            val lookup = MacroLookup { availableMacros[it]?.document }
            val requiresPermission = !dryRun && document.metadata.enabled &&
                Build.VERSION.SDK_INT >= 33 &&
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !preferences.getBoolean(ASKED_NOTIFICATIONS, false) &&
                requiresNotifications(document, lookup)
            if (requiresPermission) {
                pendingPermission += request
                if (!permissionPromptInFlight) explain.value = true
            } else {
                enqueue(request)
            }
        }
    }

    fun startNotificationPermissionPrompt() {
        permissionPromptInFlight = true
        explain.value = false
    }

    fun notificationPermissionResult() {
        permissionPromptInFlight = false
        preferences.edit { putBoolean(ASKED_NOTIFICATIONS, true) }
        runtime.refreshHealth()
        deferNotificationPermission()
    }

    fun deferNotificationPermission() {
        explain.update { false }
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

    private fun enqueue(request: ManualRun) =
        runtime.submitManual(request.macro, request.context.dryRun, request.context.trigger)

    private data class ManualRun(val macro: StoredMacro, val context: RunContext)

    private companion object {
        const val ASKED_NOTIFICATIONS = "asked_notifications"
    }
}

internal fun macroYamlHash(yaml: String): String = MessageDigest.getInstance("SHA-256")
    .digest(yaml.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
