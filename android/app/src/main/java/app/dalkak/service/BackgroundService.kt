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
import app.dalkak.triggers.BatteryCrossing
import app.dalkak.triggers.TriggerEvents
import app.dalkak.triggers.TriggerPlan
import app.dalkak.triggers.TriggerSpec
import java.time.Instant
import kotlinx.coroutines.launch

/**
 * Starts and stops the foreground service to match the plan: it runs while an enabled macro waits
 * for something that needs it, and not otherwise.
 */
class BackgroundController(private val context: Context) {
    /** Starts the service when the plan needs it (again, to refresh it) and stops it when it does not. */
    fun apply(plan: TriggerPlan, force: Boolean = false) {
        val intent = Intent(context, BackgroundService::class.java)
        if (!plan.needsService) {
            context.stopService(intent)
            return
        }
        if (BackgroundService.running && !force) {
            // Already up: tell it to read the new plan.
            BackgroundService.refresh(plan)
            return
        }
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (_: IllegalStateException) {
            // Android refuses to start a foreground service from the background in some situations.
            // The status check shows the service as stopped and offers to start it from the screen.
        } catch (_: SecurityException) {
            // Same: the status check shows the service as stopped.
        }
    }
}

/**
 * The foreground service. It keeps the process alive and holds the receivers that Android only
 * delivers to a running app: battery level, power connected/disconnected, clock changes and the
 * `intent.received` actions. Alarms and boot are manifest receivers and work without it.
 *
 * The type is `specialUse` (see docs/DEVLOG.md M3a).
 */
class BackgroundService : Service() {
    private var listeners: TriggerListeners? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val runtime = (application as DalkakApplication).runtime
        promote(runtime.plan.waitingMacroCount)
        runtime.scope.launch {
            runtime.awaitLoaded()
            applyPlan(runtime, startId)
        }
        // A system kill restarts the service with a null intent; the plan is read from disk then.
        return START_STICKY
    }

    private fun applyPlan(runtime: MacroRuntime, startId: Int) {
        val plan = runtime.plan
        if (!plan.needsService) {
            if (startId >= 0) stopSelf(startId) else stopSelf()
            return
        }
        promote(plan.waitingMacroCount)
        synchronized(this) {
            val current = listeners ?: TriggerListeners(this, runtime).also { listeners = it }
            current.refresh(plan, runtime.intentTriggersEnabled.value)
        }
    }

    private fun promote(waiting: Int) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.service_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(
                if (waiting > 0) getString(R.string.service_notification_waiting, waiting)
                else getString(R.string.service_notification_starting),
            )
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        synchronized(this) {
            listeners?.close()
            listeners = null
        }
        running = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "background_status"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var running = false
            private set

        @Volatile
        private var instance: BackgroundService? = null

        /** Makes a running service read [plan] again. */
        fun refresh(plan: TriggerPlan) {
            val service = instance ?: return
            val runtime = (service.application as DalkakApplication).runtime
            service.applyPlan(runtime, startId = -1)
        }
    }
}

/**
 * The receivers that need a running app. They only decide what happened; the runtime makes the runs.
 * Which of them exist follows the plan, so a device with no battery macro registers no battery receiver.
 */
internal class TriggerListeners(private val context: Context, private val runtime: MacroRuntime) {
    private val registered = mutableListOf<BroadcastReceiver>()
    private var lastLevel: Int? = null

    @Synchronized
    fun refresh(plan: TriggerPlan, intentTriggersEnabled: Boolean) {
        close()
        if (plan.matching { it is TriggerSpec.BatteryLevel }.isNotEmpty()) {
            lastLevel = null
            register(IntentFilter(Intent.ACTION_BATTERY_CHANGED), exported = false, receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = onBattery(intent)
            })
        }
        if (plan.matching { it == TriggerSpec.PowerConnected || it == TriggerSpec.PowerDisconnected }.isNotEmpty()) {
            val filter = IntentFilter(Intent.ACTION_POWER_CONNECTED).apply { addAction(Intent.ACTION_POWER_DISCONNECTED) }
            register(filter, exported = false, receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val spec = if (intent.action == Intent.ACTION_POWER_CONNECTED) TriggerSpec.PowerConnected else TriggerSpec.PowerDisconnected
                    val now = Instant.now()
                    runtime.fireAll({ it == spec }) { TriggerEvents.power(spec, null, now) }
                }
            })
        }
        if (plan.matching { it is TriggerSpec.At }.isNotEmpty()) {
            val filter = IntentFilter(Intent.ACTION_TIME_CHANGED).apply { addAction(Intent.ACTION_TIMEZONE_CHANGED) }
            register(filter, exported = false, receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = runtime.onClockChanged()
            })
        }
        val actions = plan.registrations.mapNotNull { (it.spec as? TriggerSpec.IntentReceived)?.action }.toSet()
        if (intentTriggersEnabled && actions.isNotEmpty()) {
            val filter = IntentFilter().apply { actions.forEach(::addAction) }
            // Exported on purpose: `adb shell am broadcast` and other apps are the senders. Only the exact
            // actions macros ask for are registered, and only while the developer setting is on.
            register(filter, exported = true, receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val action = intent.action ?: return
                    runtime.fireIntent(action, readExtras(intent))
                }
            })
        }
    }

    private fun onBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return
        val percent = level * 100 / scale
        val previous = lastLevel
        lastLevel = percent
        val now = Instant.now()
        runtime.plan.registrations.forEach { registration ->
            val spec = registration.spec as? TriggerSpec.BatteryLevel ?: return@forEach
            if (BatteryCrossing.crossed(previous, percent, spec.percent)) {
                runtime.fire(registration, TriggerEvents.battery(spec, percent, now))
            }
        }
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

    private fun register(filter: IntentFilter, exported: Boolean, receiver: BroadcastReceiver) {
        ContextCompat.registerReceiver(
            context, receiver, filter,
            if (exported) ContextCompat.RECEIVER_EXPORTED else ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registered += receiver
    }

    @Synchronized
    fun close() {
        registered.forEach { runCatching { context.unregisterReceiver(it) } }
        registered.clear()
    }
}
