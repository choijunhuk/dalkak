package app.dalkak.triggers

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import app.dalkak.runtime.AlarmFiring
import app.dalkak.runtime.AlarmPort

/**
 * Sets the alarms of `time.at` and `time.every` for the slots the ledger keeps on disk. Exact alarms
 * are used for `time.at` when the user has allowed them; without that permission the alarm is inexact
 * (it can be late) and the status check says so. `time.every` is always inexact: it has a 15 minute
 * floor and does not need to be on the minute.
 *
 * The alarm intent carries the firing id, the macro, the trigger position and the trigger's revision,
 * so the receiver knows what the alarm was for without asking a plan that may not exist yet.
 */
class AndroidAlarmPort(private val context: Context) : AlarmPort {
    private val manager = context.getSystemService(AlarmManager::class.java)

    override fun canScheduleExact(): Boolean = Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()

    override fun set(slot: AlarmSlot, retry: Boolean) {
        val pending = pendingIntent(slot.key, slot, retry)
            ?: return
        try {
            if (slot.exact && canScheduleExact()) manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, slot.dueMillis, pending)
            else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, slot.dueMillis, pending)
        } catch (_: SecurityException) {
            // The exact alarm permission was taken away between the check and the call.
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, slot.dueMillis, pending)
        }
    }

    /** Both alarms of the slot: its own and a retry that may be waiting beside it. */
    override fun cancel(key: String) {
        pendingIntent(key, null)?.let(manager::cancel)
        pendingIntent(key, null, retry = true)?.let(manager::cancel)
    }

    /** The data URI is the alarm's identity: one regular alarm per slot key, and a retry alarm beside it that never replaces it. */
    private fun pendingIntent(key: String, slot: AlarmSlot?, retry: Boolean = false): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java)
            .setAction(ACTION_ALARM)
            .setData(Uri.Builder().scheme("dalkak-alarm").authority(if (retry) "retry" else "alarm").appendPath(key).build())
        slot?.let {
            intent.putExtra(EXTRA_FIRING, it.firingId).putExtra(EXTRA_MACRO, it.macroId).putExtra(EXTRA_INDEX, it.index)
                .putExtra(EXTRA_REVISION, it.revision).putExtra(EXTRA_TYPE, it.typeId).putExtra(EXTRA_VERSION, it.macroVersion)
        }
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val ACTION_ALARM = "app.dalkak.action.ALARM"
        private const val EXTRA_FIRING = "firing"
        private const val EXTRA_MACRO = "macro"
        private const val EXTRA_INDEX = "index"
        private const val EXTRA_REVISION = "revision"
        private const val EXTRA_TYPE = "type"
        private const val EXTRA_VERSION = "version"

        /** What an alarm intent says it was set for, or null when it is not one of this app's. */
        fun firingOf(intent: Intent): AlarmFiring? {
            if (intent.action != ACTION_ALARM || intent.data?.scheme != "dalkak-alarm") return null
            return AlarmFiring(
                intent.getStringExtra(EXTRA_FIRING) ?: return null,
                intent.getStringExtra(EXTRA_MACRO) ?: return null,
                intent.getIntExtra(EXTRA_INDEX, -1).takeIf { it >= 0 } ?: return null,
                intent.getStringExtra(EXTRA_REVISION) ?: return null,
                intent.getStringExtra(EXTRA_TYPE) ?: return null,
                intent.getStringExtra(EXTRA_VERSION) ?: "?",
            )
        }
    }
}
