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

    /**
     * The notifications showing now are noted without starting anything: after a new process or a reconnect the
     * sender may post the same one again, and that is a repeat, not a new message. A failure here only means
     * that such a repeat can start a macro once.
     */
    override fun onListenerConnected() {
        val showing = try {
            activeNotifications.orEmpty().mapNotNull { sbn ->
                try {
                    sbn.toInfo()
                } catch (_: RuntimeException) {
                    null
                }
            }
        } catch (_: RuntimeException) {
            return
        }
        (application as DalkakApplication).runtime.triggers.notificationsShowing(showing)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        (application as DalkakApplication).runtime.triggers.notificationRemoved(key)
    }

    private fun StatusBarNotification.toInfo(): NotificationInfo? {
        val posted = notification ?: return null
        val extras = posted.extras
        // The expanded text is the whole message where the plain text is cut to one line: big text, or the lines of an inbox style.
        val plain = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val lines = extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n").orEmpty()
        val expanded = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty().ifEmpty { lines }
        return NotificationInfo(
            key = key,
            packageName = packageName,
            title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            text = expanded.ifEmpty { plain },
            shortText = plain,
            postedAtMillis = postTime,
            ongoing = posted.flags and Notification.FLAG_ONGOING_EVENT != 0,
            groupSummary = posted.flags and Notification.FLAG_GROUP_SUMMARY != 0,
        )
    }
}
