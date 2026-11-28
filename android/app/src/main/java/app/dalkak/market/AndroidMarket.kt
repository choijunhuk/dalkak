package app.dalkak.market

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
import android.net.Uri
import android.os.Build
import app.dalkak.MainActivity
import app.dalkak.R
import app.dalkak.triggers.AlarmReceiver

/** The daily sync's alarm: one inexact alarm (it works in doze) that goes to the app's [AlarmReceiver], like the delivery queue's. */
internal class AndroidMarketAlarm(private val context: Context) {
    private val manager = context.getSystemService(AlarmManager::class.java)

    fun set(atMillis: Long) {
        val pending = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, AlarmReceiver::class.java).setAction(ACTION).setData(Uri.parse("dalkak-market://sync")),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pending)
    }

    companion object {
        const val ACTION = "app.dalkak.action.MARKET_SYNC"
    }
}

/**
 * What the sync tells the user. The text names the macro and the server's reason only: never a token, an install id or
 * request data. Without the notification permission nothing is shown (the macro is off all the same, and its card says why).
 */
internal class AndroidMarketNotifier(private val app: Application) : MarketNotifier {
    override fun blocked(macroId: String, name: String, reason: String?) = post(
        "blocked:$macroId", app.getString(R.string.market_notice_blocked, name),
        reason?.let { app.getString(R.string.market_notice_blocked_reason, it) } ?: app.getString(R.string.market_notice_blocked_body),
    )

    override fun notFound(macroId: String, name: String) =
        post("not-found:$macroId", app.getString(R.string.market_notice_not_found, name), app.getString(R.string.market_notice_not_found_body))

    override fun staleDisabled(macroId: String, name: String) =
        post("stale:$macroId", app.getString(R.string.market_notice_stale, name), app.getString(R.string.market_notice_stale_body))

    private fun post(tag: String, title: String, text: String) {
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, app.getString(R.string.market_notice_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert).setContentTitle(title).setContentText(text)
            .setContentIntent(open).setAutoCancel(true).build()
        try {
            // Tag per macro and kind: one notice each, 4001 is clear of the other ids (2001..2006 notices, 3001 failure alerts).
            manager.notify(tag, NOTICE_ID, notification)
        } catch (_: SecurityException) {
            // The permission was taken away between the check and the call.
        }
    }

    private companion object {
        const val CHANNEL = "market"
        const val NOTICE_ID = 4001
    }
}
