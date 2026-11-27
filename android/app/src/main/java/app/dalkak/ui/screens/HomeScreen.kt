package app.dalkak.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dalkak.DalkakSnapshot
import app.dalkak.R
import app.dalkak.health.HealthLevel
import app.dalkak.health.HealthReport
import app.dalkak.outbox.DeliveryResult
import app.dalkak.outbox.DeliveryView
import app.dalkak.store.RunSummary
import app.dalkak.ui.MacroTemplate
import app.dalkak.ui.components.RunLine
import app.dalkak.ui.components.EmptyState
import app.dalkak.ui.components.Role
import app.dalkak.ui.components.RoleLine
import app.dalkak.ui.components.ScreenTitle
import app.dalkak.ui.icons.DalkakIcons

private class Suggestion(
    val template: MacroTemplate,
    @param:StringRes val title: Int,
    @param:StringRes val whenText: Int,
    @param:StringRes val doText: Int,
)

private val suggestions = listOf(
    Suggestion(MacroTemplate.Deposit, R.string.suggest_deposit_title, R.string.suggest_deposit_when, R.string.suggest_deposit_do),
    Suggestion(MacroTemplate.Charge, R.string.suggest_charge_title, R.string.suggest_charge_when, R.string.suggest_charge_do),
    Suggestion(MacroTemplate.Evening, R.string.suggest_evening_title, R.string.suggest_evening_when, R.string.suggest_evening_do),
)

@Composable
internal fun HomeScreen(
    snapshot: DalkakSnapshot,
    health: HealthReport,
    onCreate: (MacroTemplate) -> Unit,
    onOpen: (RunSummary) -> Unit,
    onHealth: () -> Unit,
    onOpenDelivery: (DeliveryResult) -> Unit = {},
) {
    if (snapshot.macros.isEmpty() && snapshot.broken.isEmpty()) {
        HomeStart(onCreate)
        return
    }

    // Files that cannot run still show their records (a trigger that fired but could not start).
    val names = remember(snapshot.macros, snapshot.broken) {
        snapshot.broken.associate { it.id to it.id } +
            snapshot.macros.associate { it.document.metadata.id to it.document.metadata.name }
    }
    val failures = snapshot.unreviewedFailures.filter { it.macroId in names }
    val undelivered = snapshot.undelivered.filter { it.macroId in names }
    val recent = snapshot.records.filter { it.macroId in names }.take(10)
    val todayCount = names.keys.sumOf { snapshot.todayCounts[it] ?: 0 }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenTitle(stringResource(R.string.app_name)) }
        item {
            HomeCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val color = healthLevelColor(health.level)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        val icon = when (health.level) {
                            HealthLevel.OK -> DalkakIcons.Check
                            HealthLevel.ATTENTION -> DalkakIcons.Minus
                            HealthLevel.STOPPED -> DalkakIcons.Failure
                        }
                        Icon(icon, contentDescription = healthLevelText(health.level), tint = color, modifier = Modifier.size(20.dp))
                        // The service is only mentioned when a macro needs it; otherwise nothing is claimed about it.
                        Text(
                            stringResource(
                                when {
                                    health.level == HealthLevel.STOPPED -> R.string.home_card_stopped
                                    health.level == HealthLevel.ATTENTION -> R.string.home_card_attention
                                    health.usesBackground -> R.string.home_card_ok_background
                                    else -> R.string.home_card_ok_foreground
                                },
                            ),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    Text(
                        stringResource(R.string.home_counts, snapshot.macros.count { it.document.metadata.enabled }, todayCount),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onHealth, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.home_check_button))
                    }
                }
            }
        }
        if (failures.isNotEmpty() || undelivered.isNotEmpty()) {
            item { HomeSection(R.string.home_attention) }
            items(failures, key = { "attention-${it.id}" }) {
                HomeRunCard(it, names.getValue(it.macroId), onOpen)
            }
            items(undelivered, key = { "undelivered-${it.id}" }) {
                HomeDeliveryCard(it, names.getValue(it.macroId), onOpenDelivery)
            }
        }
        item { HomeSection(R.string.home_recent) }
        if (recent.isEmpty()) item {
            Text(
                stringResource(R.string.run_history_empty),
                modifier = Modifier.padding(horizontal = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(recent, key = { "recent-${it.id}" }) {
            HomeRunCard(it, names.getValue(it.macroId), onOpen)
        }
    }
}

@Composable
private fun HomeSection(@StringRes label: Int) {
    Text(
        stringResource(label),
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp).semantics { heading() },
    )
}

@Composable
private fun HomeCard(content: @Composable () -> Unit) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) { content() }
}

@Composable
private fun HomeRunCard(record: RunSummary, name: String, onOpen: (RunSummary) -> Unit) {
    Card(
        onClick = { onOpen(record) },
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) { RunLine(record, Modifier.fillMaxWidth().padding(16.dp, 12.dp), title = name) }
}

/** A queued request that was never delivered: the macro, the method and the host (never the content of the request). */
@Composable
private fun HomeDeliveryCard(result: DeliveryResult, name: String, onOpen: (DeliveryResult) -> Unit) {
    Card(
        onClick = { onOpen(result) },
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp, 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            Text(deliveryText(DeliveryView.Ended(result)), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun HomeStart(onCreate: (MacroTemplate) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 0.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenTitle(stringResource(R.string.app_name))
        EmptyState(
            icon = DalkakIcons.Bolt,
            title = stringResource(R.string.empty_macros_title),
            body = stringResource(R.string.empty_macros_body),
            actionLabel = stringResource(R.string.create_first_macro),
            onAction = { onCreate(MacroTemplate.Starter) },
        )
        Text(
            text = stringResource(R.string.home_suggestions),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = 4.dp, top = 8.dp).semantics { heading() },
        )
        suggestions.forEach { suggestion -> SuggestionCard(suggestion) { onCreate(suggestion.template) } }
    }
}

@Composable
private fun SuggestionCard(s: Suggestion, onCreate: () -> Unit) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(s.title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            RoleLine(Role.When, stringResource(s.whenText))
            RoleLine(Role.Do, stringResource(s.doText))
            TextButton(
                onClick = onCreate,
                modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.try_it)) }
        }
    }
}
