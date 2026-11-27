package app.dalkak.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.dalkak.R
import app.dalkak.outbox.DeliveryState
import app.dalkak.outbox.DeliveryView
import app.dalkak.outbox.FailReason
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val deliveryTime = DateTimeFormatter.ofPattern("MM.dd HH:mm", Locale.KOREAN)

private fun clock(millis: Long): String = deliveryTime.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))

/** One line about a queued request: waiting, sent later, or not sent. Only the method, the host, counts and times; never headers or body. */
@Composable
internal fun deliveryText(view: DeliveryView): String = when (view) {
    is DeliveryView.Waiting ->
        stringResource(R.string.delivery_waiting, view.method, view.host, view.attempts, clock(view.nextAttemptAtMillis))
    is DeliveryView.Ended -> {
        val result = view.result
        when {
            result.state == DeliveryState.DELIVERED ->
                stringResource(R.string.delivery_delivered, result.method, result.host, clock(result.finishedAtMillis), result.status ?: 0)
            result.reason == FailReason.EXPIRED -> stringResource(R.string.delivery_failed_expired, result.method, result.host)
            else -> stringResource(R.string.delivery_failed_rejected, result.method, result.host)
        }
    }
}
