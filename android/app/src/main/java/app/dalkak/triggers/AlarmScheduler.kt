package app.dalkak.triggers

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import java.time.Instant
import java.time.ZoneId

/** A run that was due while the device was off. */
data class MissedRun(val registration: Registration, val dueMillis: Long)

/**
 * Sets the alarms of `time.at` and `time.every`. Exact alarms are used for `time.at` when the user
 * has allowed them; without that permission the alarm is inexact (it can be late by minutes) and the
 * status check says so. `time.every` is always inexact: it has a 15 minute floor and does not need
 * to be on the minute.
 *
 * Alarms do not survive a restart, so the due time of every alarm is kept in [prefs]. After a restart
 * a saved time that is already behind is a run that never happened: [schedule] returns it.
 */
class AlarmScheduler(private val context: Context, private val prefs: SharedPreferences) {
    private val manager = context.getSystemService(AlarmManager::class.java)

    fun canScheduleExact(): Boolean = Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()

    /** Replaces every alarm with the ones [plan] needs. Returns the runs missed while the device was off. */
    @Synchronized
    fun schedule(plan: TriggerPlan, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): List<MissedRun> {
        val timed = plan.registrations.filter { it.spec is TriggerSpec.At || it.spec is TriggerSpec.Every }
        val nowMillis = now.toEpochMilli()
        val rebooted = bootCount()?.let { it != prefs.getInt(BOOT_COUNT, it) } ?: false
        val saved = dueTimes()
        val missed = if (rebooted) timed.mapNotNull { reg ->
            saved[reg.key]?.takeIf { TriggerTime.missedWhileOff(it, nowMillis) }?.let { MissedRun(reg, it) }
        } else emptyList()

        (saved.keys - timed.map { it.key }.toSet()).forEach { key -> cancel(key) }
        val due = HashMap<String, Long>()
        timed.forEach { reg ->
            val millis = when (val spec = reg.spec) {
                is TriggerSpec.At -> TriggerTime.nextAt(now, zone, spec.hour, spec.minute).toEpochMilli()
                is TriggerSpec.Every -> TriggerTime.nextEvery(saved[reg.key].takeUnless { rebooted }, nowMillis, spec.intervalMillis)
                else -> return@forEach
            }
            set(reg, millis)
            due[reg.key] = millis
        }
        prefs.edit {
            putString(DUE, encode(due))
            bootCount()?.let { putInt(BOOT_COUNT, it) }
        }
        return missed
    }

    /** Sets the alarm after [registration] has fired (or been refused). */
    @Synchronized
    fun scheduleNext(registration: Registration, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()) {
        val millis = when (val spec = registration.spec) {
            is TriggerSpec.At -> TriggerTime.nextAt(now, zone, spec.hour, spec.minute).toEpochMilli()
            is TriggerSpec.Every -> now.toEpochMilli() + spec.intervalMillis
            else -> return
        }
        set(registration, millis)
        val due = dueTimes().toMutableMap()
        due[registration.key] = millis
        prefs.edit { putString(DUE, encode(due)) }
    }

    @Synchronized
    fun cancelAll() {
        dueTimes().keys.forEach { cancel(it) }
        prefs.edit { remove(DUE) }
    }

    private fun set(registration: Registration, millis: Long) {
        val pending = pendingIntent(registration.key)
        val exact = registration.spec is TriggerSpec.At && canScheduleExact()
        try {
            if (exact) manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pending)
            else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pending)
        } catch (_: SecurityException) {
            // The exact alarm permission was taken away between the check and the call.
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pending)
        }
    }

    private fun cancel(key: String) = manager.cancel(pendingIntent(key))

    private fun pendingIntent(key: String): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java)
            .setAction(ACTION_ALARM)
            .setData(Uri.Builder().scheme("dalkak-alarm").authority("alarm").appendPath(key).build())
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun dueTimes(): Map<String, Long> = prefs.getString(DUE, null).orEmpty().lineSequence()
        .mapNotNull { line -> line.substringBefore('=', "").takeIf { it.isNotEmpty() }?.let { it to line.substringAfter('=').toLongOrNull() } }
        .mapNotNull { (key, value) -> value?.let { key to it } }
        .toMap()

    private fun encode(due: Map<String, Long>): String = due.entries.joinToString("\n") { "${it.key}=${it.value}" }

    private fun bootCount(): Int? = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
    } catch (_: Settings.SettingNotFoundException) {
        null
    }

    companion object {
        const val ACTION_ALARM = "app.dalkak.action.ALARM"
        private const val DUE = "alarm_due"
        private const val BOOT_COUNT = "boot_count"

        /** The registration key an alarm intent carries: "<macroId>#<index>". */
        fun keyOf(intent: Intent): String? = intent.data?.takeIf { it.scheme == "dalkak-alarm" }?.lastPathSegment
    }
}
