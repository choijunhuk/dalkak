package app.dalkak.outbox

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import app.dalkak.MainActivity
import app.dalkak.R
import app.dalkak.triggers.AlarmReceiver

/**
 * Offline means: no default network, or one that has not been checked as reaching the internet
 * (`NET_CAPABILITY_INTERNET` and `NET_CAPABILITY_VALIDATED`; a Wi-Fi without internet or a login page counts as offline).
 */
internal class AndroidConnectivity(context: Context) : Connectivity {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    override fun isOffline(): Boolean {
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork ?: return true) ?: return true
        return !(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
    }

    /** Calls [onOnline] on [handler] each time the default network can reach the internet. Close to stop. */
    fun watch(handler: Handler, onOnline: () -> Unit): AutoCloseable {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ) onOnline()
            }
        }
        manager.registerDefaultNetworkCallback(callback, handler)
        return AutoCloseable { runCatching { manager.unregisterNetworkCallback(callback) } }
    }
}

/** One inexact alarm (it works in doze) at the time the next request is due; it goes to the app's [AlarmReceiver]. */
internal class AndroidOutboxAlarm(private val context: Context) {
    private val manager = context.getSystemService(AlarmManager::class.java)

    private fun pending() = PendingIntent.getBroadcast(
        context, 0,
        Intent(context, AlarmReceiver::class.java).setAction(ACTION).setData(Uri.parse("dalkak-outbox://next")),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun set(atMillis: Long?) {
        if (atMillis == null) manager.cancel(pending())
        else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pending())
    }

    companion object {
        const val ACTION = "app.dalkak.action.OUTBOX"
    }
}

/** The failure notifications. Without the notification permission nothing is shown; the status check says so. */
internal class AndroidAlertPoster(private val app: Application) : AlertPoster {
    override fun post(tag: String, title: String, text: String, macroId: String, runId: String) {
        if (notificationPermissionRequired(Build.VERSION.SDK_INT) &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.alert_channel_name), NotificationManager.IMPORTANCE_DEFAULT),
        )
        // The data differs per run, so two runs never share a pending intent (and FLAG_UPDATE_CURRENT never rewrites another run's).
        val open = PendingIntent.getActivity(
            app, 0,
            Intent(app, MainActivity::class.java).setData(Uri.parse(alertTapUri(macroId, runId)))
                .putExtra(EXTRA_MACRO, macroId).putExtra(EXTRA_RUN, runId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            // The same tag is updated with a new count: that must not ring again each time.
            .setOnlyAlertOnce(true)
            .build()
        try {
            manager.notify(tag, ALERT_ID, notification)
        } catch (_: SecurityException) {
            // The permission was taken away between the check and the call.
        }
    }

    companion object {
        const val CHANNEL = "run_failures"
        const val EXTRA_MACRO = "open_macro"
        const val EXTRA_RUN = "open_run"
        private const val ALERT_ID = 3001
    }
}

internal class AndroidAlertText(private val app: Application) : AlertText {
    override fun runFailed(macroName: String, consecutive: Int) =
        if (consecutive > 1) app.getString(R.string.alert_run_failed_repeat, macroName, consecutive)
        else app.getString(R.string.alert_run_failed, macroName)

    override fun runFailedBody(reason: String?) = reason ?: app.getString(R.string.alert_run_failed_body)
    override fun dropped(macroName: String) = app.getString(R.string.alert_dropped, macroName)
    override fun droppedBody() = app.getString(R.string.alert_dropped_body)
    override fun deliveryFailed(macroName: String) = app.getString(R.string.alert_delivery_failed, macroName)
    override fun deliveryFailedBody(method: String, host: String, reason: FailReason?) = app.getString(
        if (reason == FailReason.EXPIRED) R.string.alert_delivery_expired else R.string.alert_delivery_rejected, method, host,
    )
}
