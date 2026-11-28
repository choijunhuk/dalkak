package app.dalkak.actions

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import app.dalkak.R
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

private const val OPEN_CHANNEL_ID = "open_screen"

// Creating a channel that exists changes nothing the user set, so this is safe to call at every check.
private fun ensureOpenChannel(context: Context, manager: NotificationManager) = manager.createNotificationChannel(
    NotificationChannel(OPEN_CHANNEL_ID, context.getString(R.string.open_channel_name), NotificationManager.IMPORTANCE_HIGH),
)

/**
 * A notice that opens the screen can be shown: the app's notifications are on and the user has not turned the
 * channel off. The step and the health check both ask this.
 */
internal fun canPostOpenNotice(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled()) return false
    ensureOpenChannel(context, manager)
    return manager.getNotificationChannel(OPEN_CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
}

/** Counts the started activities: above zero the app has a window on screen. Registered once by the application. */
object AppVisibility : Application.ActivityLifecycleCallbacks {
    private val started = AtomicInteger()
    val visible: Boolean get() = started.get() > 0

    override fun onActivityStarted(activity: Activity) { started.incrementAndGet() }
    override fun onActivityStopped(activity: Activity) { started.decrementAndGet() }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

internal class AndroidFailureText(private val context: Context) : FailureText {
    override fun counted(failure: Failure, first: Int, second: Int): String = when (failure) {
        Failure.SMS_PARTIAL -> context.getString(R.string.fail_sms_partial_counted, first, second)
        else -> of(failure)
    }

    override fun of(failure: Failure): String = context.getString(
        when (failure) {
            Failure.APP_NOT_INSTALLED -> R.string.fail_app_not_installed
            Failure.URL_INVALID -> R.string.fail_url_invalid
            Failure.OPEN_FAILED -> R.string.fail_open_failed
            Failure.OPEN_BLOCKED -> R.string.fail_open_blocked
            Failure.CLIPBOARD_FAILED -> R.string.fail_clipboard_failed
            Failure.FLASH_NONE -> R.string.fail_flash_none
            Failure.FLASH_IN_USE -> R.string.fail_flash_in_use
            Failure.FLASH_DISABLED -> R.string.fail_flash_disabled
            Failure.FLASH_FAILED -> R.string.fail_flash_failed
            Failure.VOLUME_FIXED -> R.string.fail_volume_fixed
            Failure.VOLUME_DND -> R.string.fail_volume_dnd
            Failure.VOLUME_FAILED -> R.string.fail_volume_failed
            Failure.DEVICE_REFUSED -> R.string.fail_device_refused
            Failure.RINGER_POLICY -> R.string.fail_ringer_policy
            Failure.RINGER_NO_VIBRATOR -> R.string.fail_ringer_no_vibrator
            Failure.RINGER_FAILED -> R.string.fail_ringer_failed
            Failure.TTS_INIT -> R.string.fail_tts_init
            Failure.TTS_LANGUAGE -> R.string.fail_tts_language
            Failure.TTS_FAILED -> R.string.fail_tts_failed
            Failure.MACRO_ID_INVALID -> R.string.fail_macro_id_invalid
            Failure.MACRO_NOT_FOUND -> R.string.fail_macro_not_found
            Failure.MACRO_DELETING -> R.string.fail_macro_deleting
            Failure.MACRO_UNREADABLE -> R.string.fail_macro_unreadable
            Failure.MACRO_WRITE_FAILED -> R.string.fail_macro_write_failed
            Failure.WIFI_UNREADABLE -> R.string.fail_wifi_unreadable
            Failure.WIFI_SSID_UNSUPPORTED -> R.string.fail_wifi_ssid_unsupported
            Failure.VIBRATE_NONE -> R.string.fail_vibrate_none
            Failure.VIBRATE_DURATION_INVALID -> R.string.fail_vibrate_duration_invalid
            Failure.SMS_PARTIAL -> R.string.fail_sms_partial
            Failure.SMS_RATE_LIMITED -> R.string.fail_sms_rate_limited
            Failure.SMS_NUMBER_INVALID -> R.string.fail_sms_number_invalid
            Failure.SMS_TEXT_EMPTY -> R.string.fail_sms_text_empty
            Failure.SMS_TOO_LONG -> R.string.fail_sms_too_long
            Failure.SMS_NO_PERMISSION -> R.string.fail_sms_no_permission
            Failure.SMS_RADIO_OFF -> R.string.fail_sms_radio_off
            Failure.SMS_NO_SERVICE -> R.string.fail_sms_no_service
            Failure.SMS_REFUSED -> R.string.fail_sms_refused
            Failure.SMS_FAILED -> R.string.fail_sms_failed
            Failure.SMS_UNKNOWN -> R.string.fail_sms_unknown
        },
    )
}

internal class AndroidScreenPort(private val context: Context) : ScreenPort {
    override fun isAppLaunchable(packageName: String) = context.packageManager.getLaunchIntentForPackage(packageName) != null

    // Android 10 (API 29) added the limit on starting activities from the background.
    override fun backgroundStartsRestricted() = Build.VERSION.SDK_INT >= 29
    override fun appVisible() = AppVisibility.visible
    override fun canDrawOverApps() = Settings.canDrawOverlays(context)
    override fun canNotify() = canPostOpenNotice(context)

    override fun open(target: ScreenTarget) {
        val intent = intentFor(target) ?: throw OpenRefused()
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            throw OpenRefused()
        } catch (_: SecurityException) {
            throw OpenRefused()
        }
    }

    override fun notifyToOpen(target: ScreenTarget) {
        val intent = intentFor(target) ?: throw SecurityException()
        val manager = context.getSystemService(NotificationManager::class.java)
        ensureOpenChannel(context, manager)
        val tap = PendingIntent.getActivity(
            context, (System.nanoTime() and 0x7fffffff).toInt(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
        )
        val notification = android.app.Notification.Builder(context, OPEN_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(context.getString(R.string.open_notification_title))
            .setContentText(context.getString(R.string.open_notification_text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        manager.notify((System.nanoTime() and 0x7fffffff).toInt(), notification)
    }

    private fun intentFor(target: ScreenTarget): Intent? = when (target) {
        is ScreenTarget.App -> context.packageManager.getLaunchIntentForPackage(target.packageName)
        is ScreenTarget.Url -> Intent(Intent.ACTION_VIEW, Uri.parse(target.url)).addCategory(Intent.CATEGORY_BROWSABLE)
        is ScreenTarget.Panel -> Intent(panelAction(target.panel))
    }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // The Settings.Panel screens came with Android 10 (API 29); before that the full settings page opens.
    @Suppress("InlinedApi")
    private fun panelAction(panel: String): String = if (Build.VERSION.SDK_INT >= 29) {
        when (panel) {
            "internet_connectivity" -> Settings.Panel.ACTION_INTERNET_CONNECTIVITY
            "nfc" -> Settings.Panel.ACTION_NFC
            "volume" -> Settings.Panel.ACTION_VOLUME
            else -> Settings.Panel.ACTION_WIFI
        }
    } else {
        when (panel) {
            "internet_connectivity" -> Settings.ACTION_WIRELESS_SETTINGS
            "nfc" -> Settings.ACTION_NFC_SETTINGS
            "volume" -> Settings.ACTION_SOUND_SETTINGS
            else -> Settings.ACTION_WIFI_SETTINGS
        }
    }
}

internal class AndroidClipboardPort(private val context: Context) : ClipboardPort {
    override fun set(text: String, sensitive: Boolean) {
        val clip = ClipData.newPlainText("", text)
        // Android 13 (API 33) added the flag that hides the clip's preview.
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }
}

internal class AndroidTorchPort(private val context: Context) : TorchPort {
    override fun set(enabled: Boolean): TorchResult {
        val manager = context.getSystemService(CameraManager::class.java)
        return try {
            val id = manager.cameraIdList.firstOrNull { camera ->
                manager.getCameraCharacteristics(camera).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return TorchResult.NO_FLASH
            manager.setTorchMode(id, enabled)
            TorchResult.DONE
        } catch (failure: CameraAccessException) {
            when (failure.reason) {
                CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE -> TorchResult.IN_USE
                CameraAccessException.CAMERA_DISABLED -> TorchResult.DISABLED
                else -> TorchResult.FAILED
            }
        } catch (_: IllegalArgumentException) {
            TorchResult.NO_FLASH
        }
    }
}

internal class AndroidVolumePort(private val context: Context) : VolumePort {
    private val audio get() = context.getSystemService(AudioManager::class.java)

    private fun streamType(stream: String) = when (stream) {
        "voice_call" -> AudioManager.STREAM_VOICE_CALL
        "system" -> AudioManager.STREAM_SYSTEM
        "ring" -> AudioManager.STREAM_RING
        "alarm" -> AudioManager.STREAM_ALARM
        "notification" -> AudioManager.STREAM_NOTIFICATION
        "dtmf" -> AudioManager.STREAM_DTMF
        else -> AudioManager.STREAM_MUSIC
    }

    override fun range(stream: String): IntRange? {
        if (audio.isVolumeFixed) return null
        val type = streamType(stream)
        // getStreamMinVolume is API 28; before that every stream starts at 0 (the system lifts a step it does not allow).
        val min = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(type) else 0
        return min..audio.getStreamMaxVolume(type)
    }

    override fun set(stream: String, step: Int) = audio.setStreamVolume(streamType(stream), step, 0)
    override fun read(stream: String) = audio.getStreamVolume(streamType(stream))
}

internal class AndroidRingerPort(private val context: Context) : RingerPort {
    override fun policyAccessGranted() = context.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted

    // Vibrator.hasVibrator is deprecated only in favor of VibratorManager from API 31; the plain service works on all levels.
    @Suppress("DEPRECATION")
    override fun hasVibrator() = context.getSystemService(Vibrator::class.java)?.hasVibrator() == true

    override fun volumeFixed() = context.getSystemService(AudioManager::class.java).isVolumeFixed

    override fun set(mode: String) {
        context.getSystemService(AudioManager::class.java).ringerMode = when (mode) {
            "silent" -> AudioManager.RINGER_MODE_SILENT
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            else -> AudioManager.RINGER_MODE_NORMAL
        }
    }

    override fun mode() = when (context.getSystemService(AudioManager::class.java).ringerMode) {
        AudioManager.RINGER_MODE_SILENT -> "silent"
        AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
        else -> "normal"
    }
}

// VibratorManager is API 31; the plain Vibrator service (deprecated from 31 only as an entry point) serves older devices.
internal class AndroidVibratorPort(private val context: Context) : VibratorPort {
    @Suppress("DEPRECATION")
    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else context.getSystemService(Vibrator::class.java)
    }

    override fun available() = vibrator?.hasVibrator() == true
    // Vibrator documentation: "The app should be in the foreground for the vibration to happen. Background apps should
    // specify a ringtone, notification or alarm usage in order to vibrate." Macros run in the background, so every
    // vibration says it is a notification (VibrationAttributes from API 33, AudioAttributes below that).
    @Suppress("DEPRECATION")
    override fun start(millis: Long) {
        val effect = VibrationEffect.createOneShot(millis, VibrationEffect.DEFAULT_AMPLITUDE)
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator?.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
        } else {
            vibrator?.vibrate(
                effect,
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build(),
            )
        }
    }

    override fun cancel() {
        vibrator?.cancel()
    }
}

internal class AndroidNetworkPort(private val context: Context) : NetworkPort {
    override fun wifiActive(): Boolean? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }
}

/** The platform engine is created for each speech and released when it ends, fails or is cancelled. */
internal class AndroidSpeechPort(private val context: Context) : SpeechPort {
    override suspend fun speak(text: String) = speakWith(text, { onReady -> AndroidSpeechEngine(context, onReady) })
}

private class AndroidSpeechEngine(context: Context, onReady: (Failure?) -> Unit) : SpeechEngine {
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(context) { status ->
            val engine = tts
            if (status != TextToSpeech.SUCCESS || engine == null) return@TextToSpeech onReady(Failure.TTS_INIT)
            val language = engine.setLanguage(Locale.getDefault())
            onReady(if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) Failure.TTS_LANGUAGE else null)
        }
    }

    override fun speak(text: String, onEnd: (Failure?) -> Unit): Boolean {
        val engine = tts ?: return false
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = onEnd(null)

            // Another speech or a stop cut this one short: that is an end, not a failure.
            override fun onStop(utteranceId: String?, interrupted: Boolean) = onEnd(null)

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = onEnd(Failure.TTS_FAILED)
        })
        return engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "dalkak-${System.nanoTime()}") == TextToSpeech.SUCCESS
    }

    override fun stop() { tts?.stop() }
    override fun shutdown() { tts?.shutdown() }
}
