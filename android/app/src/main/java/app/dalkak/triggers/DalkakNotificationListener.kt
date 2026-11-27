package app.dalkak.triggers

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import app.dalkak.DalkakApplication

/**
 * The system binds this service once the user allows notification access to the app, and keeps it bound (the
 * process is started for it if need be). Not exported: the system server may bind a service that is not
 * exported, and the permission in the manifest keeps everything else out (the platform's own example declares it
 * that way). Callbacks come on the main thread, so this only reads the notification and hands it over: the
 * runtime decides and writes the ledger on an I/O thread ([app.dalkak.runtime.TriggerRuntime.receiveNotification]).
 *
 * Nothing of a notification's content is logged.
 */
class DalkakNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // Another app's extras can fail to unpack; that notification is skipped, not the service.
        val info = try {
            sbn?.toInfo()
        } catch (_: RuntimeException) {
            null
        } ?: return
        (application as DalkakApplication).runtime.triggers.receiveNotification(info)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        (application as DalkakApplication).runtime.triggers.notificationRemoved(key)
    }

    private fun StatusBarNotification.toInfo(): NotificationInfo? {
        val posted = notification ?: return null
        val extras = posted.extras
        // The expanded text is the whole message where the plain text is cut to one line.
        val text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras?.getCharSequence(Notification.EXTRA_TEXT)
        return NotificationInfo(
            key = key,
            packageName = packageName,
            title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            text = text?.toString().orEmpty(),
            postedAtMillis = postTime,
            ongoing = posted.flags and Notification.FLAG_ONGOING_EVENT != 0,
            groupSummary = posted.flags and Notification.FLAG_GROUP_SUMMARY != 0,
        )
    }
}
