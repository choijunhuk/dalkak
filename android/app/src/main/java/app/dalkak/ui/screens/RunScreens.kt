package app.dalkak.ui.screens

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.StepRecord
import app.dalkak.engine.run.StepStatus
import app.dalkak.outbox.DeliveryState
import app.dalkak.outbox.DeliveryView
import app.dalkak.store.RunRecordJson
import app.dalkak.store.RunSummary
import app.dalkak.store.StoredMacro
import app.dalkak.store.StoredRun
import app.dalkak.ui.components.PresentedStep
import app.dalkak.ui.components.Role
import app.dalkak.ui.components.RoleLine
import app.dalkak.ui.components.RunLine
import app.dalkak.ui.components.matchesMacroYaml
import app.dalkak.ui.components.presentedSteps
import app.dalkak.ui.components.runLabelText
import app.dalkak.ui.components.summary
import app.dalkak.ui.icons.DalkakIcons
import app.dalkak.ui.theme.LocalDalkakColors
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val timeFormat = DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm", Locale.KOREAN)
private val truncatedValue = Regex("… \\[\\d+ (?:entries|characters) dropped\\]")

@Composable
fun RunDetailScreen(
    stored: StoredRun,
    macro: StoredMacro?,
    onBack: () -> Unit,
    onRerun: (RunRecord) -> Unit,
    canRerun: Boolean,
    /** What became of the requests this run put in the delivery queue (matched to steps by path). */
    deliveries: List<DeliveryView> = emptyList(),
) {
    val record = stored.record
    val context = LocalContext.current
    val summary = record.summary()
    val trigger = Registry.find(record.triggerType, Kind.TRIGGER)?.title ?: record.triggerType
    val yamlMatches = remember(macro, stored.yamlHash) { matchesMacroYaml(macro, stored.yamlHash) }
    val steps = remember(record, macro, stored.yamlHash) { presentedSteps(record, macro, stored.yamlHash) }
    Column(Modifier.fillMaxSize()) {
        ScreenHeader(macro?.document?.metadata?.name ?: record.macroId, onBack, Modifier.padding(horizontal = 16.dp))
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "summary") { DalkakCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        runIcon(record.status),
                        contentDescription = null,
                        tint = runColor(record.status),
                        modifier = Modifier.padding(end = 8.dp).size(24.dp),
                    )
                    Text(runLabelText(stored.kind, record.status), style = MaterialTheme.typography.titleMedium)
                    if (record.dryRun) {
                        Text(
                            stringResource(R.string.run_detail_dry_run),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                Text(
                    stringResource(
                        R.string.run_line,
                        timeFormat.format(record.startedAt.atZone(ZoneId.systemDefault())),
                        durationText(summary.durationMillis),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                RoleLine(Role.When, trigger)
            } }
            summary.failureReason?.let { failure ->
                item(key = "failure") { DalkakCard {
                    Text(stringResource(R.string.run_detail_failure_hint), style = MaterialTheme.typography.labelLarge)
                    Text(failure, style = MaterialTheme.typography.bodyMedium)
                } }
            }
            if (hasTruncation(record.errorMessage)) {
                item(key = "error-truncated") {
                    Text(stringResource(R.string.run_step_truncation), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (record.droppedStepCount > 0) {
                item(key = "dropped") { Text(
                    stringResource(R.string.run_detail_dropped, record.droppedStepCount),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                ) }
            }
            if (steps.isEmpty()) {
                item(key = "empty") {
                    Text(stringResource(R.string.run_detail_no_steps), style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                if (steps.any { it.record == null }) {
                    item(key = "inferred") {
                        Text(
                            stringResource(R.string.run_step_omitted),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                itemsIndexed(steps, key = { index, _ -> "step-$index" }) { index, step ->
                    StepCard(record.id, index, step, deliveries.filter { it.stepPath == step.path })
                }
            }
            val unattached = deliveriesWithoutStep(steps, deliveries)
            if (unattached.isNotEmpty()) {
                item(key = "deliveries") { DalkakCard {
                    unattached.forEach { delivery ->
                        Text(
                            deliveryText(delivery),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (delivery is DeliveryView.Ended && delivery.result.state == DeliveryState.FAILED) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                } }
            }
            if (record.droppedStepCount > 0 || !yamlMatches) {
                item(key = "incomplete") { Text(
                    stringResource(R.string.run_detail_trace_incomplete),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                ) }
            }
            if (!canRerun) {
                item(key = "no-rerun") { Text(
                    stringResource(noRerunText(macro != null)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                ) }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        val copyFailed = stringResource(R.string.run_copy_failed)
        val copyTooLarge = stringResource(R.string.run_copy_too_large)
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Button(
                onClick = { onRerun(record) },
                enabled = canRerun,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.run_detail_rerun)) }
            OutlinedButton(
                onClick = {
                    try {
                        val json = RunRecordJson.forClipboardIfSmall(record)
                        if (json == null) {
                            Toast.makeText(context, copyTooLarge, Toast.LENGTH_LONG).show()
                            return@OutlinedButton
                        }
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        val clip = ClipData.newPlainText(null, json)
                        if (Build.VERSION.SDK_INT >= 33) {
                            clip.description.extras = PersistableBundle().apply {
                                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                        }
                        clipboard.setPrimaryClip(clip)
                    } catch (_: RuntimeException) {
                        Toast.makeText(context, copyFailed, Toast.LENGTH_LONG).show()
                    }
                },
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.run_detail_copy)) }
        }
    }
}

@Composable
private fun durationText(millis: Long): String =
    stringResource(R.string.run_detail_duration, "%.1f".format(Locale.KOREAN, millis / 1000.0))

@Composable
fun RunHistoryScreen(
    name: String,
    records: List<RunSummary>,
    canLoadMore: Boolean,
    onLoadMore: () -> Unit,
    onBack: () -> Unit,
    onOpen: (RunSummary) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") { ScreenHeader(name, onBack) }
        item(key = "title") { Text(
            stringResource(R.string.run_history_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        ) }
        if (records.isEmpty()) {
            item(key = "empty") { Text(
                stringResource(R.string.run_history_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            ) }
        }
        items(records, key = { it.id }) { record ->
            DalkakCard(Modifier.clickable { onOpen(record) }) {
                RunLine(record)
            }
        }
        if (canLoadMore) item(key = "more") {
            TextButton(onClick = onLoadMore, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.run_history_load_more))
            }
        }
    }
}

@Composable
private fun ScreenHeader(title: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().heightIn(min = 56.dp)) {
        val backLabel = stringResource(R.string.run_back)
        IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = backLabel }) {
            Text("←", style = MaterialTheme.typography.titleLarge)
        }
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f).padding(start = 8.dp).semantics { heading() },
        )
    }
}

@Composable
private fun DalkakCard(modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun StepCard(runId: String, index: Int, step: PresentedStep, deliveries: List<DeliveryView>) {
    val item = step.record
    var showInput by rememberSaveable(runId, index, "input") { mutableStateOf(false) }
    var showOutput by rememberSaveable(runId, index, "output") { mutableStateOf(false) }
    val sentence = if (item != null) {
        Registry.find(item.typeId, Kind.ACTION)?.describe(item.input)
    } else null
    val title = sentence ?: when (step.typeId) {
        "if" -> stringResource(R.string.run_detail_if_step)
        "repeat" -> stringResource(R.string.run_detail_repeat_step)
        "call" -> stringResource(R.string.run_detail_call_step)
        "stop" -> stringResource(R.string.run_detail_stop_step)
        else -> Registry.find(step.typeId, Kind.ACTION)?.title ?: stringResource(R.string.run_detail_unknown_step)
    }
    DalkakCard {
        Text(step.path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.Top) {
            Icon(
                if (item == null) DalkakIcons.Minus else stepIcon(item.status),
                contentDescription = null,
                tint = if (item == null) LocalDalkakColors.current.warning else stepColor(item.status),
                modifier = Modifier.padding(end = 8.dp).size(24.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (item == null) stringResource(R.string.run_detail_not_run) else stepStatusText(item.status),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item?.let {
                Text(
                    durationText(it.elapsedMillis),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (item == null) {
            return@DalkakCard
        }
        Text(stringResource(R.string.run_detail_attempt_count, item.attempts), style = MaterialTheme.typography.bodySmall)
        deliveries.forEach { delivery ->
            Text(
                deliveryText(delivery),
                style = MaterialTheme.typography.bodyMedium,
                color = if (delivery is DeliveryView.Ended && delivery.result.state == DeliveryState.FAILED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface,
            )
        }
        item.attemptErrors.forEachIndexed { attempt, message ->
            Text(
                stringResource(R.string.run_line, stringResource(R.string.run_detail_attempt, attempt + 1), message),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (item.attemptErrors.isEmpty()) item.errorMessage?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { showInput = !showInput }) {
                Text(stringResource(R.string.run_detail_input))
            }
            TextButton(onClick = { showOutput = !showOutput }) {
                Text(stringResource(R.string.run_detail_output))
            }
        }
        if (showInput) RecordFields(item, input = true)
        if (showOutput) RecordFields(item, input = false)
        if ((item.typeId == "http.request" && item.output["truncated"] == true) ||
            hasTruncation(item.input) || hasTruncation(item.output) ||
            hasTruncation(item.errorMessage) || item.attemptErrors.any(::hasTruncation)
        ) {
            Text(stringResource(R.string.run_step_truncation), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RecordFields(step: StepRecord, input: Boolean) {
    val values = if (input) step.input else step.output
    SelectionContainer {
        Text(
            if (values.isEmpty()) stringResource(if (input) R.string.run_detail_no_input else R.string.run_detail_no_output)
            else RunRecordJson.fields(values),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
    }
}

private fun hasTruncation(value: Any?): Boolean = when (value) {
    is String -> truncatedValue.containsMatchIn(value)
    is Map<*, *> -> value.entries.any { hasTruncation(it.key) || hasTruncation(it.value) }
    is List<*> -> value.any(::hasTruncation)
    else -> false
}

@Composable
private fun runColor(status: RunStatus): Color = when (status) {
    RunStatus.SUCCESS -> LocalDalkakColors.current.success
    RunStatus.FAILED -> MaterialTheme.colorScheme.error
    RunStatus.SKIPPED, RunStatus.CANCELLED -> LocalDalkakColors.current.warning
}

private fun runIcon(status: RunStatus) = when (status) {
    RunStatus.SUCCESS -> DalkakIcons.Check
    RunStatus.FAILED -> DalkakIcons.Failure
    RunStatus.SKIPPED, RunStatus.CANCELLED -> DalkakIcons.Minus
}

private fun stepIcon(status: StepStatus) = when (status) {
    StepStatus.SUCCESS -> DalkakIcons.Check
    StepStatus.FAILED -> DalkakIcons.Failure
    StepStatus.CANCELLED, StepStatus.WOULD_RUN, StepStatus.POSSIBLE -> DalkakIcons.Minus
}

@Composable
private fun stepColor(status: StepStatus): Color = when (status) {
    StepStatus.SUCCESS -> LocalDalkakColors.current.success
    StepStatus.FAILED -> MaterialTheme.colorScheme.error
    StepStatus.CANCELLED, StepStatus.WOULD_RUN, StepStatus.POSSIBLE -> LocalDalkakColors.current.warning
}

@Composable
private fun stepStatusText(status: StepStatus): String = stringResource(when (status) {
    StepStatus.SUCCESS -> R.string.run_status_success
    StepStatus.FAILED -> R.string.run_status_failed
    StepStatus.CANCELLED -> R.string.run_status_cancelled
    StepStatus.WOULD_RUN -> R.string.run_status_would_run
    StepStatus.POSSIBLE -> R.string.run_status_possible
})
