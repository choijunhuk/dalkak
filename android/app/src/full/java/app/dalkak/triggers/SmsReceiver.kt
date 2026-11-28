package app.dalkak.triggers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import app.dalkak.DalkakApplication
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `sms.received`, `full` build only. Exported because the system sends the broadcast, protected by
 * `BROADCAST_SMS` as the documentation of `Telephony.Sms.Intents.SMS_RECEIVED_ACTION` requires: only the
 * telephony system holds it. The broadcast is held open until the ledger has taken the arrival (off the main
 * thread). Nothing of the message is logged.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty().map {
                SmsPart(it?.originatingAddress, it?.messageBody, it?.timestampMillis ?: 0L)
            }
        } catch (_: RuntimeException) {
            return
        }
        val messages = SmsRules.combine(parts)
        if (messages.isEmpty()) return
        val pending = goAsync()
        val finished = AtomicBoolean()
        val finish = { if (finished.compareAndSet(false, true)) pending.finish() }
        // A broadcast held for about a minute is an "application not responding"; the message is taken by the queue either way.
        Handler(Looper.getMainLooper()).postDelayed(finish, HOLD_MILLIS)
        (context.applicationContext as DalkakApplication).runtime.triggers.receiveSms(messages) { finish() }
    }

    private companion object {
        const val HOLD_MILLIS = 9_000L
    }
}
