package app.dalkak.runtime

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.edit
import app.dalkak.R
import java.time.Instant

internal class AndroidClock : Clock {
    override fun now(): Instant = Instant.now()
    override fun elapsedMillis(): Long = SystemClock.elapsedRealtime()
}

/**
 * A partial wake lock, so the CPU does not sleep in the middle of a `wait` on a device whose screen is
 * off. Every acquire has a time limit; [CountedWake] renews it while runs remain and lets go when the last run ends.
 */
internal class AndroidWakeLock(app: Application) : RawWakeLock {
    private val lock = app.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dalkak:run").apply { setReferenceCounted(false) }

    override fun acquire(timeoutMillis: Long) = lock.acquire(timeoutMillis)

    override fun release() {
        if (lock.isHeld) lock.release()
    }
}

/**
 * Plain system notifications for what must reach the user even when no screen is open. A lasting problem
 * (unreadable ledger, schedule not saved) is told at most once a day, not at every process start.
 */
internal class AndroidNotices(private val app: Application, preferences: SharedPreferences) : Notices {
    private val daily = DailyGate(
        { preferences.getLong(it, 0L) }, { key, time -> preferences.edit { putLong(key, time) } }, System::currentTimeMillis,
    )

    override fun runRecordLost() = post(RECORD_LOST_ID, R.string.notice_run_record_lost, R.string.notice_run_record_lost_body)

    override fun serviceStartFailed() = post(SERVICE_FAILED_ID, R.string.notice_service_start_failed, null)

    override fun scheduleSaveFailed() {
        if (daily.allow("schedule_save_failed")) post(SCHEDULE_FAILED_ID, R.string.notice_schedule_save_failed, R.string.notice_schedule_save_failed_body)
    }

    override fun ledgerUnreadable() {
        if (daily.allow("ledger_unreadable")) post(LEDGER_UNREADABLE_ID, R.string.notice_ledger_unreadable, R.string.notice_ledger_unreadable_body)
    }

    override fun intakeDropped() {
        if (daily.allow("intake_dropped")) post(INTAKE_DROPPED_ID, R.string.notice_intake_dropped, R.string.notice_intake_dropped_body)
    }

    override fun ledgerDamaged() = post(LEDGER_DAMAGED_ID, R.string.notice_ledger_damaged, R.string.notice_ledger_damaged_body)

    private fun post(id: Int, title: Int, body: Int?) {
        // Without the notification permission nothing can be shown; the status check still tells the story.
        if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.notice_channel_name), NotificationManager.IMPORTANCE_HIGH),
        )
        val builder = Notification.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(app.getString(title))
            .setAutoCancel(true)
        body?.let { builder.setContentText(app.getString(it)) }
        manager.notify(id, builder.build())
    }

    private companion object {
        const val CHANNEL = "notices"
        const val RECORD_LOST_ID = 2001
        const val SERVICE_FAILED_ID = 2002
        const val SCHEDULE_FAILED_ID = 2003
        const val LEDGER_DAMAGED_ID = 2004
        const val INTAKE_DROPPED_ID = 2005
        const val LEDGER_UNREADABLE_ID = 2005
    }
}
