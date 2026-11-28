package app.dalkak.triggers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import app.dalkak.DalkakApplication

/**
 * An alarm of `time.at` or `time.every` went off. Not exported: only this app's own alarms reach it.
 * The arrival is committed to the ledger (on an I/O thread) before anything else is done with it, and the
 * broadcast is held open until the run is queued in the ledger (or a few seconds after receipt pass).
 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val runtime = (context.applicationContext as DalkakApplication).runtime
        if (intent.action == app.dalkak.outbox.AndroidOutboxAlarm.ACTION) {
            // The delivery queue's alarm: send what is due. Nothing here touches the disk on the main thread (the queue
            // reads its folder in the background). The alarm that wakes the process again is set before the send
            // starts, and the broadcast is held open until the send ends, so the system does not take the process away
            // in between (a foreground service cannot be started from here on Android 12 and later).
            val pending = goAsync()
            val finished = java.util.concurrent.atomic.AtomicBoolean()
            val finish = { if (finished.compareAndSet(false, true)) pending.finish() }
            // A broadcast held for more than about a minute is an "application not responding"; the recovery alarm covers the rest.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(finish, BROADCAST_HOLD_MILLIS)
            runtime.outbox.kickFromAlarm { finish() }
            return
        }
        if (intent.action == app.dalkak.market.AndroidMarketAlarm.ACTION) {
            // The daily market sync. The broadcast is held open until it ends (like the queue's alarm), and the next alarm
            // is set when it does; the hold is cut short after a while so a slow network is not an "application not responding".
            val pending = goAsync()
            val finished = java.util.concurrent.atomic.AtomicBoolean()
            val finish = { if (finished.compareAndSet(false, true)) pending.finish() }
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(finish, BROADCAST_HOLD_MILLIS)
            runtime.syncMarket { finish() }
            return
        }
        val firing = AndroidAlarmPort.firingOf(intent) ?: return
        // The time limit of the broadcast is counted from here; the ledger write happens off the main thread.
        val received = android.os.SystemClock.elapsedRealtime()
        val pending = goAsync()
        runtime.triggers.receiveAlarm(firing, received) { pending.finish() }
    }

    private companion object {
        const val BROADCAST_HOLD_MILLIS = 45_000L
    }
}

/**
 * The device started, the app was replaced (which clears alarms and stops the service), the exact
 * alarm permission changed, or the clock or time zone changed. These are the broadcasts a manifest
 * receiver may still get: the Android 8 limit on implicit broadcasts exempts `BOOT_COMPLETED`,
 * `TIME_SET` and `TIMEZONE_CHANGED`, and `MY_PACKAGE_REPLACED` is sent to this package only. Not
 * exported: the system sends them.
 *
 * `BOOT_COMPLETED` is also sent on Android 15 when a force-stopped app is opened again, so
 * `boot.completed` runs only when the device's boot counter is new. Every other case only puts the
 * alarms back.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action !in HANDLED) return
        val triggers = (context.applicationContext as DalkakApplication).runtime.triggers
        // Every one of these also compares the boot counter with the ledger, so a boot is handled whichever comes.
        val pending = goAsync()
        triggers.afterSystemStart(clockChanged = action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED) {
            pending.finish()
        }
    }

    companion object {
        private const val ACTION_EXACT_ALARM_STATE_CHANGED = "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
        private val HANDLED = setOf(
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, ACTION_EXACT_ALARM_STATE_CHANGED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
        )

        /** `Settings.Global.BOOT_COUNT` (API 24): how many times the device has started since a factory reset. */
        fun bootCount(context: Context): Int? = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
        } catch (_: Settings.SettingNotFoundException) {
            null
        }
    }
}
