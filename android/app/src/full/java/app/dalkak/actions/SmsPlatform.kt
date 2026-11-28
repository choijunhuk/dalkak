package app.dalkak.actions

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** The `full` build's SMS: the port `sms.send` runs through. The `play` build has a file of the same name that returns null. */
internal object SmsPlatform {
    fun port(context: Context): SmsPort? = AndroidSmsPort(context)
}

internal class AndroidSmsPort(private val context: Context) : SmsPort {
    override fun permissionGranted() = context.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    // getDefault() is deprecated from API 31 in favor of the system service; older devices only have it.
    @Suppress("DEPRECATION")
    private fun manager(): SmsManager = (if (Build.VERSION.SDK_INT >= 31) context.getSystemService(SmsManager::class.java) else SmsManager.getDefault())
        ?: throw IllegalStateException()

    override fun split(text: String): List<String> = manager().divideMessage(text)

    // The result codes added in API 30 are plain ints the system sends; naming them here costs nothing on older devices.
    @Suppress("InlinedApi")
    override fun send(to: String, parts: List<String>, onResult: (Int, SmsPartResult) -> Unit): AutoCloseable {
        val action = "app.dalkak.SMS_SENT.${UUID.randomUUID()}"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val index = intent.getIntExtra(EXTRA_PART, -1)
                onResult(
                    index,
                    when (resultCode) {
                        Activity.RESULT_OK -> SmsPartResult.SENT
                        SmsManager.RESULT_ERROR_RADIO_OFF, SmsManager.RESULT_RADIO_NOT_AVAILABLE -> SmsPartResult.RADIO_OFF
                        SmsManager.RESULT_ERROR_NO_SERVICE -> SmsPartResult.NO_SERVICE
                        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED, SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE,
                        SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED, SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED -> SmsPartResult.REFUSED
                        else -> SmsPartResult.FAILED
                    },
                )
            }
        }
        // Only this app's own pending intents (explicit package, immutable) can reach it.
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val handle = AutoCloseable {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
                // Already gone.
            }
        }
        try {
            val sent = ArrayList<PendingIntent>(parts.indices.map { index ->
                PendingIntent.getBroadcast(
                    context, requestCodes.incrementAndGet(),
                    Intent(action).setPackage(context.packageName).putExtra(EXTRA_PART, index),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
                )
            })
            manager().sendMultipartTextMessage(to, null, ArrayList(parts), sent, null)
        } catch (failure: RuntimeException) {
            handle.close()
            throw failure
        }
        return handle
    }

    private companion object {
        const val EXTRA_PART = "part"
        val requestCodes = AtomicInteger()
    }
}
