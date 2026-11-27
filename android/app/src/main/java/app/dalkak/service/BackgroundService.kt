package app.dalkak.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import app.dalkak.DalkakApplication
import app.dalkak.MainActivity
import app.dalkak.R
import app.dalkak.runtime.MacroRuntime
import app.dalkak.runtime.ServicePort
import app.dalkak.triggers.BatteryCrossing
import app.dalkak.triggers.TriggerEvents
import app.dalkak.triggers.TriggerPlan
import app.dalkak.triggers.TriggerSpec
import app.dalkak.triggers.WifiEvent
import app.dalkak.triggers.WifiWatcher
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * What the service says about itself. [running] becomes true only after the service is in the
 * foreground and its receivers are registered, and is false the moment it is gone or refused.
 * The screen and the status check observe it, so a service that starts late is still reflected.
 */
object ServiceStatus {
    private val mutableRunning = MutableStateFlow(false)
    val running: StateFlow<Boolean> = mutableRunning.asStateFlow()

    internal fun set(value: Boolean) {
        mutableRunning.value = value
    }
}

/** Asks Android for the service. [start] throws when Android refuses; the supervisor turns that into a status and a notice. */
class AndroidServicePort(private val context: Context) : ServicePort {
    override fun start() = ContextCompat.startForegroundService(context, Intent(context, BackgroundService::class.java))

    override fun stop() {
        context.stopService(Intent(context, BackgroundService::class.java))
    }

    override fun refresh() = BackgroundService.refresh()
}

/**
 * The foreground service. It keeps the process alive while an enabled macro waits for something that
 * needs a running app, and while any run is going on (even for macros that wait for nothing, like
 * `boot.completed`). It holds the receivers Android only delivers to a running app: battery level,
 * power connected/disconnected, the `intent.received` actions and the Wi-Fi network reports. Notifications come
 * through the system-bound listener service (triggers/DalkakNotificationListener). Alarms, boot and clock changes are
 * manifest receivers and work without it.
 *
 * The type is `specialUse` (see docs/DEVLOG.md M3a).
 */
class BackgroundService : Service() {
    private var scope: CoroutineScope? = null
    private var listeners: TriggerListeners? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val runtime = (application as DalkakApplication).runtime
        if (!promote(runtime.triggers.plan.waitingMacroCount, runtime.activeRuns)) {
            runtime.serviceRejected()
            stopSelf()
            return START_NOT_STICKY
        }
        scope?.launch {
            // A service the system brought back may be here before the plan is; it waits for it instead of reading an empty one.
            runtime.triggers.awaitReady()
            apply(runtime)
        }
        return START_STICKY
    }

    private fun apply(runtime: MacroRuntime) {
        val triggers = runtime.triggers
        if (ServiceStopGate.shouldStop({ triggers.plan.needsService || runtime.activeRuns > 0 || runtime.outbox.pending > 0 }, ServiceStatus::set)) {
            stopSelf()
            return
        }
        promote(triggers.plan.waitingMacroCount, runtime.activeRuns)
        synchronized(this) {
            val current = listeners ?: TriggerListeners(this, runtime, requireNotNull(scope)).also { listeners = it }
            current.refresh(triggers.plan, runtime.intentTriggersEnabled.value)
        }
        ServiceStatus.set(true)
    }

    /** True when the service is in the foreground. */
    private fun promote(waiting: Int, running: Int): Boolean = try {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.service_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = when {
            waiting > 0 -> getString(R.string.service_notification_waiting, waiting)
            running > 0 -> getString(R.string.service_notification_running)
            else -> getString(R.string.service_notification_starting)
        }
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (failure: RuntimeException) {
        // ForegroundServiceStartNotAllowedException (an IllegalStateException), SecurityException and the like.
        false
    }

    override fun onDestroy() {
        ServiceStatus.set(false)
        synchronized(this) {
            listeners?.close()
            listeners = null
        }
        scope?.cancel()
        scope = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "background_status"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        private var instance: BackgroundService? = null

        /** Makes a running service read the plan again. */
        fun refresh() {
            val service = instance ?: return
            val runtime = (service.application as DalkakApplication).runtime
            service.scope?.launch {
                runtime.triggers.awaitReady()
                service.apply(runtime)
            }
        }
    }
}

/**
 * The receivers that need a running app. They only decide what happened; the runtime makes the runs.
 * Which of them exist follows the plan, so a device with no battery macro registers no battery receiver.
 * A refresh changes only the receivers whose registration differs, so the battery baseline survives it.
 */
internal class TriggerListeners(
    private val context: Context,
    private val runtime: MacroRuntime,
    private val scope: CoroutineScope,
) {
    private class Registered(val signature: Any, val close: () -> Unit)

    private val registered = HashMap<String, Registered>()

    /** The receivers run here, not on the main thread: each broadcast writes the ledger once (and `fsync`s). */
    private val thread = android.os.HandlerThread("dalkak-triggers").apply { start() }
    private val handler = android.os.Handler(thread.looper)
    private var lastLevel: Int? = null

    @Synchronized
    fun refresh(plan: TriggerPlan, intentTriggersEnabled: Boolean) {
        val triggers = runtime.triggers
        keep("battery", if (plan.matching { it is TriggerSpec.BatteryLevel }.isNotEmpty()) true else null) {
            lastLevel = null
            register(IntentFilter(Intent.ACTION_BATTERY_CHANGED), exported = false, receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = onBattery(intent)
            })
        }
        keep("power", if (plan.matching { it == TriggerSpec.PowerConnected || it == TriggerSpec.PowerDisconnected }.isNotEmpty()) true else null) {
            val filter = IntentFilter(Intent.ACTION_POWER_CONNECTED).apply { addAction(Intent.ACTION_POWER_DISCONNECTED) }
            register(filter, exported = false, receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val spec = if (intent.action == Intent.ACTION_POWER_CONNECTED) TriggerSpec.PowerConnected else TriggerSpec.PowerDisconnected
                    val now = Instant.now()
                    triggers.fireAll({ it == spec }) { TriggerEvents.power(spec, null, now) }
                }
            })
        }
        // The watcher keeps its own baseline, so a refresh that leaves Wi-Fi triggers in the plan leaves it alone too.
        try {
            keep("wifi", if (plan.usesWifi) true else null) {
                val watcher = WifiWatcher(AndroidWifiPort(context, handler), HandlerWifiDelay(handler)) { event ->
                    val spec = if (event == WifiEvent.CONNECTED) TriggerSpec.WifiConnected else TriggerSpec.WifiDisconnected
                    val now = Instant.now()
                    triggers.fireAll({ it == spec }) { TriggerEvents.wifi(spec, now) }
                }
                try {
                    watcher.start()
                } catch (failure: RuntimeException) {
                    watcher.close()
                    throw failure
                }
                Registered(Unit, watcher::close)
            }
        } catch (failure: RuntimeException) {
            // Android refused the callback (too many registered, or no permission): the next refresh tries again.
            java.util.logging.Logger.getLogger("TriggerListeners").warning("Wi-Fi 감시를 등록하지 못했습니다: ${failure.javaClass.simpleName}")
        }
        // While requests wait in the delivery queue, the default network is watched: when it can reach the internet they go.
        try {
            keep("outbox", if (runtime.outbox.pending > 0) true else null) {
                val watch = app.dalkak.outbox.AndroidConnectivity(context).watch(handler) { runtime.outbox.kick() }
                Registered(Unit, watch::close)
            }
        } catch (failure: RuntimeException) {
            java.util.logging.Logger.getLogger("TriggerListeners").warning("네트워크 감시를 등록하지 못했습니다: ${failure.javaClass.simpleName}")
        }
        val actions = plan.registrations.mapNotNull { (it.spec as? TriggerSpec.IntentReceived)?.action }.toSet()
        keep("intent", if (intentTriggersEnabled && actions.isNotEmpty()) actions else null) {
            val filter = IntentFilter().apply { actions.forEach(::addAction) }
            // Only a sender that holds android.permission.DUMP may reach this receiver: the adb shell has it,
            // an ordinary app cannot get it (protection level signature|privileged|development).
            // Where Android tells the receiver who sent the broadcast (API 34, if the sender shares it), that is checked too.
            register(filter, exported = true, permission = SENDER_PERMISSION, receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val action = intent.action ?: return
                    val trusted = senderIsShell(this)
                    val extras = readExtras(intent)
                    scope.launch { triggers.onIntent(action, extras, trusted) }
                }
            })
        }
    }

    /** Registers [make] when [signature] is new or different, unregisters when it is null, and otherwise leaves the receiver alone. */
    private fun keep(name: String, signature: Any?, make: () -> Registered) {
        val current = registered[name]
        if (signature == null) {
            current?.let { unregister(it) }
            registered.remove(name)
            return
        }
        if (current != null && current.signature == signature) return
        current?.let { unregister(it) }
        val created = make()
        registered[name] = Registered(signature, created.close)
    }

    private fun onBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return
        val percent = level * 100 / scale
        val previous = lastLevel
        lastLevel = percent
        val now = Instant.now()
        // Every macro this reading starts, from one plan, in one ledger write.
        val fired = runtime.triggers.plan.registrations.mapNotNull { registration ->
            val spec = registration.spec as? TriggerSpec.BatteryLevel ?: return@mapNotNull null
            if (BatteryCrossing.crossed(previous, percent, spec.percent)) registration to TriggerEvents.battery(spec, percent, now) else null
        }
        if (fired.isNotEmpty()) runtime.triggers.fireMany(fired)
    }

    private fun senderIsShell(receiver: BroadcastReceiver): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val uid = receiver.sentFromUid
        // -1 means the sender did not share who it is; the permission above is then all there is.
        return uid == -1 || uid == SHELL_UID || uid == ROOT_UID
    }

    @Suppress("DEPRECATION")
    private fun readExtras(intent: Intent): Map<String, Any?> {
        val bundle = intent.extras ?: return emptyMap()
        val values = LinkedHashMap<String, Any?>()
        try {
            for (key in bundle.keySet()) {
                // Only simple values are read; a sender cannot make the app load its classes.
                val value = bundle.get(key)
                if (value is String || value is Number || value is Boolean) values[key] = value
            }
        } catch (_: RuntimeException) {
            // A sender can put in values this app cannot unpack. Those are ignored.
        }
        return values
    }

    private fun register(filter: IntentFilter, exported: Boolean, receiver: BroadcastReceiver, permission: String? = null): Registered {
        ContextCompat.registerReceiver(
            context, receiver, filter, permission, handler,
            if (exported) ContextCompat.RECEIVER_EXPORTED else ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        return Registered(Unit) { runCatching { context.unregisterReceiver(receiver) } }
    }

    private fun unregister(entry: Registered) = entry.close()

    @Synchronized
    fun close() {
        registered.values.forEach { unregister(it) }
        registered.clear()
        thread.quitSafely()
    }

    private companion object {
        const val SENDER_PERMISSION = "android.permission.DUMP"
        const val SHELL_UID = 2000
        const val ROOT_UID = 0
    }
}
