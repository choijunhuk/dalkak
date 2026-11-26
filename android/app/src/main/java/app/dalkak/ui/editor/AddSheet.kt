package app.dalkak.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.engine.registry.BuildVariant
import app.dalkak.ui.components.color
import app.dalkak.ui.icons.DalkakIcons
import app.dalkak.ui.theme.LocalDalkakColors

@Composable
fun controlTitle(step: ControlStep): String = stringResource(when (step) {
    ControlStep.If -> R.string.control_if
    ControlStep.Repeat -> R.string.control_repeat
    ControlStep.Call -> R.string.control_call
    ControlStep.Stop -> R.string.control_stop
})

@Composable
fun AddChoice.title(): String = when (this) {
    is AddChoice.Item -> definition.title
    is AddChoice.Control -> controlTitle(step)
}

/** Search box, common picks, and results from every section; this section's results come first. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AddSheet(
    target: AddTarget,
    sectionName: String,
    variant: BuildVariant,
    onPick: (AddChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val openedAt = remember { android.os.SystemClock.elapsedRealtime() }
    // The tap that opened this sheet can land on an item under the finger; ignore picks for a moment.
    val pick: (AddChoice) -> Unit = { choice -> if (acceptsPick(openedAt, android.os.SystemClock.elapsedRealtime())) onPick(choice) }
    val titles = ControlStep.entries.associateWith { controlTitle(it) }
    val results = remember(query, target, variant) { searchChoices(query, target, variant) { titles.getValue(it) } }
    val shown = if (query.isBlank()) results.filter { it.role == target.role } else results
    val clear = stringResource(R.string.add_clear_search)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.add_search_label)) },
                singleLine = true,
                trailingIcon = if (query.isEmpty()) null else ({
                    IconButton(onClick = { query = "" }, modifier = Modifier.semantics { contentDescription = clear }) {
                        Icon(DalkakIcons.Failure, contentDescription = null)
                    }
                }),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.add_target_hint, sectionName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (query.isBlank()) {
                    Text(stringResource(R.string.add_frequent), style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.semantics { heading() })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        frequentChoices(target, variant).forEach { choice ->
                            AssistChip(onClick = { pick(choice) }, label = { Text(choice.title()) })
                        }
                    }
                    Text(stringResource(R.string.add_all_in_section, sectionName), style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.semantics { heading() })
                } else {
                    Text(stringResource(R.string.add_results_for, query.trim()), style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.semantics { heading() })
                    if (shown.isEmpty()) Text(stringResource(R.string.add_no_results), style = MaterialTheme.typography.bodyLarge)
                }
                Column { shown.forEach { choice -> ChoiceRow(choice) { pick(choice) } } }
            }
        }
    }
}

@Composable
private fun ChoiceRow(choice: AddChoice, onClick: () -> Unit) {
    val color = choice.role.color(LocalDalkakColors.current)
    val definition = (choice as? AddChoice.Item)?.definition
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).heightIn(min = 56.dp).clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(color, RoundedCornerShape(2.dp)))
        Icon(choice.role.icon, contentDescription = null, tint = color, modifier = Modifier.padding(start = 10.dp))
        Text(
            stringResource(choice.role.label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp).width(32.dp),
        )
        Column(Modifier.padding(start = 8.dp).weight(1f)) {
            Text(choice.title(), style = MaterialTheme.typography.bodyLarge)
            definition?.osNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (definition != null && !definition.runsToday()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(DalkakIcons.Minus, contentDescription = null, tint = LocalDalkakColors.current.warning)
                    Text(stringResource(R.string.not_running_yet), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
