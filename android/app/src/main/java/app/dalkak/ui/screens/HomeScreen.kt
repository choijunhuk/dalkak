package app.dalkak.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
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
import app.dalkak.engine.run.RunRecord
import app.dalkak.ui.MacroTemplate
import app.dalkak.ui.components.RunLine
import app.dalkak.ui.components.runsToday
import app.dalkak.ui.components.unseenFailures
import app.dalkak.ui.components.EmptyState
import app.dalkak.ui.components.Role
import app.dalkak.ui.components.RoleLine
import app.dalkak.ui.components.ScreenTitle
import app.dalkak.ui.icons.DalkakIcons
import java.time.LocalDate
import java.time.ZoneId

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
    onCreate: (MacroTemplate) -> Unit,
    onOpen: (RunRecord) -> Unit,
) {
    if (snapshot.macros.isEmpty()) {
        HomeStart(onCreate)
        return
    }

    val names = remember(snapshot.macros) {
        snapshot.macros.associate { it.document.metadata.id to it.document.metadata.name }
    }
    val failures = remember(snapshot.records, snapshot.reviewedFailures) {
        unseenFailures(snapshot.records, snapshot.reviewedFailures)
    }
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val todayCount = runsToday(snapshot.records, today.atStartOfDay(zone).toInstant(), today.plusDays(1).atStartOfDay(zone).toInstant())
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenTitle(stringResource(R.string.app_name)) }
        item {
            HomeCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.home_summary), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.home_counts, snapshot.macros.count { it.document.metadata.enabled }, todayCount),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (failures.isNotEmpty()) {
            item { HomeSection(R.string.home_attention) }
            items(failures, key = { "attention-${it.id}" }) {
                HomeRunCard(it, names[it.macroId] ?: it.macroId, onOpen)
            }
        }
        item { HomeSection(R.string.home_recent) }
        if (snapshot.records.isEmpty()) item {
            Text(
                stringResource(R.string.run_history_empty),
                modifier = Modifier.padding(horizontal = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(snapshot.records.take(10), key = { "recent-${it.id}" }) {
            HomeRunCard(it, names[it.macroId] ?: it.macroId, onOpen)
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
private fun HomeRunCard(record: RunRecord, name: String, onOpen: (RunRecord) -> Unit) {
    Card(
        onClick = { onOpen(record) },
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) { RunLine(record, Modifier.fillMaxWidth().padding(16.dp, 12.dp), title = name) }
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
