package app.dalkak.actions

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import app.dalkak.BuildConfig
import app.dalkak.R
import app.dalkak.engine.spi.ActionFailure
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.outbox.Connectivity
import app.dalkak.outbox.Outbox

private const val CHANNEL_ID = "macro_notifications"

private typealias AndroidAction = suspend AndroidActions.(Map<String, Any?>) -> Map<String, Any?>

private fun action(run: AndroidAction): AndroidAction = run

/** The one place that says which actions the app runs and how. [AndroidActions] runs exactly these. */
private val ACTIONS: Map<String, AndroidAction> = mapOf(
    "notify" to action { notify(it) },
    "http.request" to action { http.execute("http.request", it) },
    "app.open" to action { device.appOpen(it) },
    "url.open" to action { device.urlOpen(it) },
    "settings.open_panel" to action { device.settingsOpenPanel(it) },
    "clipboard.set" to action { device.clipboardSet(it) },
    "flashlight.set" to action { device.flashlightSet(it) },
    "volume.set" to action { device.volumeSet(it) },
    "ringer.set" to action { device.ringerSet(it) },
    "tts.speak" to action { device.ttsSpeak(it) },
    "macro.enable" to action { device.macroSwitch(it, enabled = true) },
    "macro.disable" to action { device.macroSwitch(it, enabled = false) },
    "vibrate" to action { vibration.vibrate(it) },
) + if (BuildConfig.IS_FULL) {
    // The `play` build has no `sms.send`: it is not in this map, so a step that names it fails with "unavailable".
    mapOf("sms.send" to action { sms!!.send(it) })
} else emptyMap()

/** Actions [AndroidActions] runs. The editor marks every other action "아직 실행되지 않아요". */
val ANDROID_ACTION_IDS: Set<String> = ACTIONS.keys

class AndroidActions(
    private val context: Context,
    macros: MacroSwitch,
    outbox: Outbox? = null,
    connectivity: Connectivity? = null,
    market: MarketHttpPolicy? = null,
) : ActionHandler {
    internal val http = httpHandler(context, outbox, connectivity, market)

    internal val device = DeviceActions(
        AndroidFailureText(context), AndroidScreenPort(context), AndroidClipboardPort(context), AndroidTorchPort(context),
        AndroidVolumePort(context), AndroidRingerPort(context), AndroidSpeechPort(context), macros,
    )

    internal val vibration = VibrateActions(AndroidFailureText(context), AndroidVibratorPort(context))

    /** Null in the `play` build. */
    internal val sms: SmsActions? = SmsPlatform.port(context)?.let { SmsActions(AndroidFailureText(context), it) }

    override suspend fun execute(typeId: String, parameters: Map<String, Any?>): Map<String, Any?> =
        ACTIONS[typeId]?.invoke(this, parameters) ?: throw ActionFailure(context.getString(R.string.action_unavailable, typeId))

    companion object {
        /** The one HTTP handler, with its messages. [outbox] and [connectivity] are given where a step may queue offline. */
        fun httpHandler(
            context: Context, outbox: Outbox? = null, connectivity: Connectivity? = null, market: MarketHttpPolicy? = null,
        ) = HttpRequestHandler(
            context.getString(R.string.http_invalid_url),
            context.getString(R.string.http_request_failed),
            context.getString(R.string.http_method_body_unsupported),
            context.getString(R.string.http_connection_failed),
            context.getString(R.string.http_timeout),
            outbox, connectivity,
            context.getString(R.string.http_queue_too_large),
            context.getString(R.string.http_queue_full),
            context.getString(R.string.http_queue_failed),
            market,
            context.getString(R.string.http_private_address),
            context.getString(R.string.market_blocked_cannot_run),
        )
    }

    internal fun notify(parameters: Map<String, Any?>): Map<String, Any?> {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            throw ActionFailure(context.getString(R.string.notification_permission_denied))
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(parameters.getValue("title") as String)
            .setContentText(parameters.getValue("text") as String)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify((System.nanoTime() and 0x7fffffff).toInt(), notification)
        } catch (_: SecurityException) {
            throw ActionFailure(context.getString(R.string.notification_permission_denied))
        }
        return emptyMap()
    }
}
