package app.dalkak.triggers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.dalkak.DalkakApplication

/** An alarm of `time.at` or `time.every` went off. Not exported: only this app's own alarms reach it. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AlarmScheduler.ACTION_ALARM) return
        val key = AlarmScheduler.keyOf(intent) ?: return
        val pending = goAsync()
        (context.applicationContext as DalkakApplication).runtime.onAlarm(key) { pending.finish() }
    }
}

/**
 * The device started, the app was replaced (which clears alarms and stops the service) or the user
 * changed the exact alarm permission (exact alarms are then set again). Needed
 * for every macro with a background trigger, not only those with `boot.completed`. Not exported:
 * the system sends these broadcasts to the app.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val isBoot = intent.action == Intent.ACTION_BOOT_COMPLETED
        if (!isBoot && intent.action !in setOf(Intent.ACTION_MY_PACKAGE_REPLACED, ACTION_EXACT_ALARM_STATE_CHANGED)) return
        val pending = goAsync()
        (context.applicationContext as DalkakApplication).runtime.onSystemStart(isBoot) { pending.finish() }
    }

    private companion object {
        const val ACTION_EXACT_ALARM_STATE_CHANGED = "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
    }
}
