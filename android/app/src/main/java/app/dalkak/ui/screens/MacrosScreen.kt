package app.dalkak.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dalkak.DalkakSnapshot
import app.dalkak.R
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.run.RunStatus
import app.dalkak.market.MarketLink
import app.dalkak.store.BrokenMacro
import app.dalkak.store.BrokenReason
import app.dalkak.store.RunSummary
import app.dalkak.ui.components.EmptyState
import app.dalkak.ui.components.Role
import app.dalkak.ui.components.RoleLine
import app.dalkak.ui.components.RunLine
import app.dalkak.ui.components.ScreenTitle
import app.dalkak.ui.components.describeMacroPart
import app.dalkak.ui.components.describeStep
import app.dalkak.ui.icons.DalkakIcons
import kotlinx.coroutines.flow.collect

private enum class MacroFilter(@param:StringRes val label: Int) {
    All(R.string.filter_all),
    On(R.string.filter_on),
    Off(R.string.filter_off),
    Failed(R.string.filter_failed),
}

@Composable
fun MacrosScreen(
    snapshot: DalkakSnapshot,
    onCreate: () -> Unit,
    onEdit: (String) -> Unit,
    onEnabled: (String, Boolean) -> Unit,
    onHistory: (String) -> Unit,
    onEditBroken: (String) -> Unit = {},
    /** The macros that came from the market, by local macro id. */
    market: Map<String, MarketLink> = emptyMap(),
) {
    val nothing = snapshot.macros.isEmpty() && snapshot.broken.isEmpty()
    var filter by rememberSaveable { mutableStateOf(MacroFilter.All) }
    val listState = rememberLazyListState()
    var showAddButton by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        var previous = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }.collect { current ->
            if (current != previous) {
                showAddButton = current.first < previous.first ||
                    (current.first == previous.first && current.second < previous.second)
                previous = current
            }
        }
    }
    val latest = remember(snapshot.records) { snapshot.records.groupBy { it.macroId }.mapValues { it.value.first() } }
    val visible = snapshot.macros.filter { macro ->
        val metadata = macro.document.metadata
        when (filter) {
            MacroFilter.All -> true
            MacroFilter.On -> metadata.enabled
            MacroFilter.Off -> !metadata.enabled
            MacroFilter.Failed -> latest[metadata.id]?.status == RunStatus.FAILED
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0),
        floatingActionButton = {
            if (!nothing && showAddButton) {
                FloatingActionButton(
                    onClick = onCreate,
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    elevation = FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp),
                ) {
                    Icon(DalkakIcons.Plus, stringResource(R.string.add_macro), Modifier.size(24.dp))
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                bottom = if (nothing) 24.dp else 128.dp,
            ),
        ) {
            item { ScreenTitle(stringResource(R.string.tab_macros)) }
            if (nothing) {
                item {
                    EmptyState(
                        icon = DalkakIcons.List,
                        title = stringResource(R.string.empty_macros_title),
                        body = stringResource(R.string.empty_macros_body),
                        actionLabel = stringResource(R.string.create_first_macro),
                        onAction = onCreate,
                    )
                }
            } else {
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MacroFilter.entries.forEach { choice ->
                            Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                                FilterChip(
                                    selected = choice == filter,
                                    onClick = { filter = choice },
                                    label = { Text(stringResource(choice.label)) },
                                    shape = MaterialTheme.shapes.small,
                                    border = if (choice == filter) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    ),
                                )
                            }
                        }
                    }
                }
                if (visible.isEmpty()) item {
                    Text(
                        stringResource(R.string.filter_empty),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(visible, key = { it.document.metadata.id }) { macro ->
                    val id = macro.document.metadata.id
                    MacroCard(macro.document, latest[id], { onEdit(id) }, { onEnabled(id, it) }, { onHistory(id) }, market[id]?.takeIf { !it.removed })
                }
            }
            if (snapshot.broken.isNotEmpty()) {
                item(key = "broken-header") {
                    Text(
                        stringResource(R.string.macros_broken_section),
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp).semantics { heading() },
                    )
                }
                items(snapshot.broken, key = { "broken-${it.id}" }) { broken ->
                    BrokenCard(broken) { onEditBroken(broken.id) }
                }
            }
        }
    }
}

@Composable
private fun MacroCard(
    macro: MacroDoc,
    latest: RunSummary?,
    onEdit: () -> Unit,
    onEnabled: (Boolean) -> Unit,
    onHistory: () -> Unit,
    link: MarketLink? = null,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(
            Modifier.fillMaxWidth().clickable(onClick = onEdit).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(macro.metadata.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                val label = stringResource(R.string.macro_enabled_label, macro.metadata.name)
                Switch(
                    checked = macro.metadata.enabled,
                    onCheckedChange = onEnabled,
                    // A macro the market blocked cannot be turned on again; one that is on can always be turned off.
                    enabled = link?.denied != true || macro.metadata.enabled,
                    modifier = Modifier.padding(start = 12.dp).semantics { contentDescription = label },
                )
            }
            if (link != null) {
                Text(
                    marketLinkLine(LocalResources.current, link),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (link.blocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val trigger = macro.triggers.firstOrNull()
            val condition = macro.conditions.firstOrNull()
            val step = macro.steps.firstOrNull()
            val context = LocalContext.current
            RoleLine(Role.When, firstSentence(trigger?.let { describeMacroPart(Kind.TRIGGER, it.typeId, it.parameters) }, macro.triggers.size))
            RoleLine(Role.If, firstSentence(condition?.let { describeMacroPart(Kind.CONDITION, it.typeId, it.parameters) }, macro.conditions.size))
            RoleLine(Role.Do, firstSentence(step?.let { describeStep(context, it) }, macro.steps.size))
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        val row = Modifier.fillMaxWidth().clickable(onClick = onHistory).heightIn(min = 48.dp).padding(16.dp, 12.dp)
        if (latest == null) {
            Text(
                stringResource(R.string.macro_no_runs),
                modifier = row,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            RunLine(latest, modifier = row)
        }
    }
}

@Composable
private fun BrokenCard(broken: BrokenMacro, onOpen: () -> Unit) {
    val reason = stringResource(
        when (broken.reason) {
            BrokenReason.TOO_LARGE -> R.string.macros_broken_too_large
            BrokenReason.UNREADABLE -> R.string.macros_broken_unreadable
            BrokenReason.NOT_PARSEABLE -> R.string.macros_broken_not_parseable
            BrokenReason.ID_MISMATCH -> R.string.macros_broken_id_mismatch
            BrokenReason.INVALID -> R.string.macros_broken_invalid
        },
    )
    val openable = broken.yaml != null
    Card(
        onClick = onOpen,
        enabled = openable,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(16.dp, 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${broken.id}.yaml", style = MaterialTheme.typography.titleMedium)
            Text(
                broken.detail?.let { detail ->
                    val resources = LocalResources.current
                    stringResource(R.string.macros_broken_detail, reason, brokenDetailMessage(detail, resources::getString))
                } ?: reason,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                stringResource(if (openable) R.string.macros_broken_body else R.string.macros_broken_unreadable_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun firstSentence(sentence: String?, size: Int): String = when {
    sentence == null -> stringResource(R.string.macro_no_items)
    size > 1 -> stringResource(R.string.macro_more_items, sentence, size - 1)
    else -> sentence
}

/**
 * The detail of an unreadable file is "<line>행: <message>". The message of a syntax error comes from
 * the YAML library in English; the editor already has words for the common ones, so they are used here too.
 */
internal fun brokenDetailMessage(detail: String, translate: (Int) -> String): String {
    val split = detail.indexOf("행: ")
    if (split < 0) return editorIssueMessage(detail, translate)
    val prefix = detail.substring(0, split + 3)
    return prefix + editorIssueMessage(detail.substring(split + 3), translate)
}
