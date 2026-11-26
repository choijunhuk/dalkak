package app.dalkak.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.run.RunStatus
import app.dalkak.store.RunSummary
import app.dalkak.ui.icons.DalkakIcons
import app.dalkak.ui.theme.LocalDalkakColors

@Composable
internal fun RunLine(summary: RunSummary, modifier: Modifier = Modifier, title: String? = null) {
    val colors = LocalDalkakColors.current
    val (icon, tint) = when (summary.status) {
        RunStatus.SUCCESS -> DalkakIcons.Check to colors.success
        RunStatus.FAILED -> DalkakIcons.Failure to MaterialTheme.colorScheme.error
        RunStatus.SKIPPED, RunStatus.CANCELLED -> DalkakIcons.Minus to colors.warning
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleMedium)
            val status = runLabelText(summary.kind, summary.status)
            val trigger = Registry.find(summary.triggerType, Kind.TRIGGER)?.title ?: summary.triggerType
            Text(
                stringResource(
                    if (summary.dryRun) R.string.run_line_trigger_dry else R.string.run_line_trigger,
                    status,
                    relativeRunTimeText(summary.endedAt),
                    trigger,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            summary.failureReason?.let {
                Text(
                    it.lineSequence().firstOrNull().orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
