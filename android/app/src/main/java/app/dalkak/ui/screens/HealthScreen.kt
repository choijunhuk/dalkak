package app.dalkak.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.health.HealthAction
import app.dalkak.health.HealthItem
import app.dalkak.health.HealthItemId
import app.dalkak.health.HealthLevel
import app.dalkak.health.HealthReport
import app.dalkak.ui.icons.DalkakIcons
import app.dalkak.ui.theme.LocalDalkakColors

@Composable
internal fun healthLevelText(level: HealthLevel): String = stringResource(
    when (level) {
        HealthLevel.OK -> R.string.health_level_ok
        HealthLevel.ATTENTION -> R.string.health_level_attention
        HealthLevel.STOPPED -> R.string.health_level_stopped
    },
)

@Composable
internal fun healthLevelColor(level: HealthLevel): Color = when (level) {
    HealthLevel.OK -> LocalDalkakColors.current.success
    HealthLevel.ATTENTION -> LocalDalkakColors.current.warning
    HealthLevel.STOPPED -> MaterialTheme.colorScheme.error
}

@Composable
private fun healthMessage(item: HealthItem): String {
    val ok = item.level == HealthLevel.OK
    return when (item.id) {
        HealthItemId.SERVICE -> stringResource(if (ok) R.string.health_service_ok else R.string.health_service_stopped)
        HealthItemId.BATTERY_OPTIMIZATION -> stringResource(if (ok) R.string.health_battery_ok else R.string.health_battery_attention)
        HealthItemId.EXACT_ALARM -> stringResource(if (ok) R.string.health_exact_ok else R.string.health_exact_attention)
        HealthItemId.NOTIFICATIONS -> stringResource(if (ok) R.string.health_notifications_ok else R.string.health_notifications_attention)
        HealthItemId.INTENT_SETTING -> stringResource(if (ok) R.string.health_intent_ok else R.string.health_intent_attention)
        HealthItemId.INTERRUPTED_RUNS ->
            if (ok) stringResource(R.string.health_interrupted_ok) else stringResource(R.string.health_interrupted_attention, item.count)
        HealthItemId.TRIGGER_PROBLEMS -> stringResource(R.string.health_triggers_attention, item.count)
        HealthItemId.UNREADABLE_FILES -> stringResource(R.string.health_files_attention, item.count)
        HealthItemId.SCHEDULE_SAVE_FAILED -> stringResource(R.string.health_schedule_attention)
        HealthItemId.LEDGER_UNREADABLE -> stringResource(R.string.health_unreadable_attention)
        HealthItemId.LEDGER_DAMAGE -> stringResource(R.string.health_ledger_attention)
        HealthItemId.ALARMS_NOT_SET -> stringResource(R.string.health_alarms_not_set, item.count)
        HealthItemId.OUTCOMES_PENDING -> stringResource(R.string.health_outcomes_pending, item.count)
        HealthItemId.DELETIONS_PENDING -> stringResource(R.string.health_deletions_pending, item.count)
        HealthItemId.OVERLAY_PERMISSION -> stringResource(
            when {
                ok -> R.string.health_overlay_ok
                item.count > 0 -> R.string.health_overlay_no_notice
                else -> R.string.health_overlay_attention
            },
        )
        HealthItemId.POLICY_ACCESS -> stringResource(if (ok) R.string.health_policy_ok else R.string.health_policy_attention)
        HealthItemId.NOTIFICATION_ACCESS -> stringResource(if (ok) R.string.health_notification_access_ok else R.string.health_notification_access_attention)
        HealthItemId.SMS_RECEIVE_PERMISSION -> stringResource(if (ok) R.string.health_sms_receive_ok else R.string.health_sms_receive_attention)
        HealthItemId.SMS_SEND_PERMISSION -> stringResource(if (ok) R.string.health_sms_send_ok else R.string.health_sms_send_attention)
        HealthItemId.WIFI_NAME_UNSUPPORTED -> stringResource(R.string.health_wifi_name_attention, item.count)
        HealthItemId.UNDELIVERED -> stringResource(
            if (item.detail < 1) R.string.health_undelivered_recent else R.string.health_undelivered_attention, item.count, item.detail,
        )
        HealthItemId.DELIVERY_QUEUED -> stringResource(R.string.health_queued_info, item.count)
    }
}

@Composable
private fun healthActionLabel(action: HealthAction): String = stringResource(
    when (action) {
        HealthAction.RESTART_SERVICE -> R.string.health_service_action
        HealthAction.OPEN_BATTERY_SETTINGS -> R.string.health_battery_action
        HealthAction.OPEN_EXACT_ALARM_SETTINGS -> R.string.health_exact_action
        HealthAction.REQUEST_NOTIFICATIONS -> R.string.health_notifications_action
        HealthAction.OPEN_DEVELOPER_SETTINGS -> R.string.health_intent_action
        HealthAction.OPEN_RUNS -> R.string.health_interrupted_action
        HealthAction.OPEN_EDITOR -> R.string.health_action_macros
        HealthAction.OPEN_OVERLAY_SETTINGS -> R.string.health_overlay_action
        HealthAction.OPEN_POLICY_SETTINGS -> R.string.health_policy_action
        HealthAction.OPEN_NOTIFICATION_ACCESS_SETTINGS -> R.string.health_notification_access_action
        HealthAction.REQUEST_SMS_PERMISSION -> R.string.health_sms_action
    },
)

/** docs/DESIGN.md 6.6: one line per item the macros really use; only items with something to fix have a button. */
@Composable
fun HealthScreen(report: HealthReport, onBack: () -> Unit, onAction: (HealthItem) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            val backLabel = stringResource(R.string.run_back)
            IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = backLabel }) {
                Text("←", style = MaterialTheme.typography.titleLarge)
            }
            Text(
                stringResource(R.string.health_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(start = 8.dp).semantics { heading() },
            )
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(report.items, key = { it.id.name }) { item -> HealthRow(item, onAction) }
        }
    }
}

@Composable
private fun HealthRow(item: HealthItem, onAction: (HealthItem) -> Unit) {
    val color = healthLevelColor(item.level)
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                val icon = when (item.level) {
                    HealthLevel.OK -> DalkakIcons.Check
                    HealthLevel.ATTENTION -> DalkakIcons.Minus
                    HealthLevel.STOPPED -> DalkakIcons.Failure
                }
                Icon(icon, contentDescription = healthLevelText(item.level), tint = color, modifier = Modifier.size(20.dp))
                Text(healthMessage(item), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            }
            item.action?.let { action ->
                OutlinedButton(
                    onClick = { onAction(item) },
                    shape = MaterialTheme.shapes.medium,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(healthActionLabel(action)) }
            }
        }
    }
}
