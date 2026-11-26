package app.dalkak.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role as SemanticRole
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.ui.icons.DalkakIcons
import java.util.concurrent.atomic.AtomicInteger

/** Text box that can insert `{{...}}` references at the cursor from the "변수 넣기" menu. */
@Composable
fun TemplateTextField(
    label: String,
    text: String,
    onTextChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    refs: List<RefChoice> = emptyList(),
    supporting: String? = null,
    error: String? = null,
    minLines: Int = 1,
    mono: Boolean = false,
    masked: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    quoteRefs: Boolean = false,
) {
    var field by remember { mutableStateOf(TextFieldValue(text)) }
    Column(modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = field,
            onValueChange = { field = it; onTextChange(it.text) },
            label = { Text(label) },
            isError = error != null,
            supportingText = (error ?: supporting)?.let { message -> { Text(message) } },
            minLines = minLines,
            singleLine = minLines == 1,
            textStyle = if (mono) MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                else MaterialTheme.typography.bodyMedium,
            visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (masked) KeyboardType.Password else keyboardType),
            modifier = Modifier.fillMaxWidth(),
        )
        if (refs.isNotEmpty()) {
            RefMenu(refs) { template ->
                val selection = field.selection
                val inserted = if (quoteRefs) fragmentRefInsert(field.text, selection.min, selection.max, template) else template
                val next = field.text.replaceRange(selection.min, selection.max, inserted)
                field = TextFieldValue(next, TextRange(selection.min + inserted.length))
                onTextChange(next)
            }
        }
    }
}

@Composable
private fun RefMenu(refs: List<RefChoice>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        TextButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.field_insert_reference))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            RefGroup.entries.forEach { group ->
                val items = refs.filter { it.group == group }
                if (items.isNotEmpty()) {
                    Text(
                        stringResource(when (group) {
                            RefGroup.Variable -> R.string.field_ref_variables
                            RefGroup.PreviousStep -> R.string.field_ref_previous
                            RefGroup.Built -> R.string.field_ref_built_in
                        }),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    items.forEach { ref ->
                        DropdownMenuItem(
                            text = {
                                Text(if (ref.secret) stringResource(R.string.field_ref_secret, ref.label) else ref.label)
                            },
                            onClick = { open = false; onPick(ref.template) },
                        )
                    }
                }
            }
        }
    }
}

/** One choice from a list, shown as a button that opens a menu. */
@Composable
fun SelectField(
    label: String,
    options: List<Pair<String, String>>,
    selected: String?,
    onSelect: (String?) -> Unit,
    clearLabel: String? = null,
    supporting: String? = null,
) {
    var open by remember { mutableStateOf(false) }
    val shown = options.firstOrNull { it.first == selected }?.second ?: selected ?: clearLabel ?: ""
    Column(Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { open = true },
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            shape = MaterialTheme.shapes.small,
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(shown, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            }
            Text("▾", color = MaterialTheme.colorScheme.onSurface)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (clearLabel != null) DropdownMenuItem(text = { Text(clearLabel) }, onClick = { open = false; onSelect(null) })
            options.forEach { (value, text) ->
                DropdownMenuItem(text = { Text(text) }, onClick = { open = false; onSelect(value) })
            }
        }
        if (supporting != null) {
            Text(supporting, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, top = 4.dp))
        }
    }
}

@Composable
fun SwitchRow(label: String, checked: Boolean, enabled: Boolean = true, onChecked: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = SemanticRole.Switch, onValueChange = onChecked),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** Amount plus unit (`15` and `s` for `15s`). A value with a `{{` reference stays a plain text box. */
@Composable
fun DurationField(
    label: String,
    value: String?,
    onValue: (FieldValue) -> Unit,
    supporting: String? = null,
    error: String? = null,
) {
    val initial = value?.let(::splitDuration)
    val raw = value != null && initial == null
    var amount by remember { mutableStateOf(initial?.amount ?: "") }
    var unit by remember { mutableStateOf(initial?.unit ?: "s") }
    var rawText by remember { mutableStateOf(if (raw) value.orEmpty() else "") }
    var invalid by remember { mutableStateOf<Int?>(null) }
    if (raw) {
        TemplateTextField(label, rawText, {
            rawText = it
            val parsed = parseField(app.dalkak.engine.registry.ParameterType.DURATION, it)
            invalid = (parsed as? FieldValue.Invalid)?.message
            onValue(parsed)
        }, supporting = supporting, error = error ?: invalid?.let { stringResource(it) })
        return
    }
    fun emit() {
        if (amount.isBlank()) { invalid = null; onValue(FieldValue.Unset) }
        else if (amount.all { it in '0'..'9' }) { invalid = null; onValue(FieldValue.Value(amount + unit)) }
        else { invalid = R.string.field_invalid_duration; onValue(FieldValue.Invalid(R.string.field_invalid_duration)) }
    }
    Column(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = amount,
            onValueChange = { amount = it; emit() },
            label = { Text(label) },
            isError = error != null || invalid != null,
            supportingText = (error ?: invalid?.let { stringResource(it) } ?: supporting)?.let { message -> { Text(message) } },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
            DURATION_UNITS.forEach { candidate ->
                FilterChip(
                    selected = unit == candidate,
                    onClick = { unit = candidate; emit() },
                    label = { Text(stringResource(durationUnitLabel(candidate))) },
                )
            }
        }
    }
}

private fun durationUnitLabel(unit: String) = when (unit) {
    "ms" -> R.string.unit_ms
    "s" -> R.string.unit_s
    "m" -> R.string.unit_m
    else -> R.string.unit_h
}

/** Several of a fixed set, e.g. days of the week. */
@Composable
fun MultiSelectField(
    label: String,
    options: List<Pair<String, String>>,
    selected: List<String>,
    onChange: (List<String>) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        options.forEach { (value, text) ->
            val checked = value in selected
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(value = checked, role = SemanticRole.Checkbox, onValueChange = { on ->
                        onChange(options.map { it.first }.filter { if (it == value) on else it in selected })
                    }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = checked, onCheckedChange = null)
                Text(text, modifier = Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

private data class MapRow(val id: Int, val key: String, val value: String)

/**
 * Key and value rows, for headers and call arguments. Values that are not plain text (a nested
 * map, a number) switch the box to a YAML fragment so nothing is lost.
 */
@Composable
fun MapField(
    label: String,
    value: Map<String, Any?>?,
    onValue: (FieldValue) -> Unit,
    refs: List<RefChoice>,
    supporting: String? = null,
    error: String? = null,
) {
    val plain = value == null || value.values.all { it is String }
    if (!plain) {
        var invalid by remember { mutableStateOf<Int?>(null) }
        TemplateTextField(label, fragmentText(value), {
            val parsed = parseMapFragment(it)
            invalid = (parsed as? FieldValue.Invalid)?.message
            onValue(parsed)
        }, refs = refs, quoteRefs = true, mono = true, minLines = 3, supporting = supporting, error = error ?: invalid?.let { stringResource(it) })
        return
    }
    // Each row keeps its own id, so deleting one row cannot hand its text to the row below.
    val ids = remember { AtomicInteger() }
    val rows = remember { mutableStateListOf<MapRow>().apply { value?.forEach { (k, v) -> add(MapRow(ids.getAndIncrement(), k, v as String)) } } }
    val pairs = rows.map { it.key to it.value }
    fun emit() = onValue(mapFromPairs(rows.map { it.key to it.value }))
    val rowErrors = mapRowErrors(pairs)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        rows.forEachIndexed { index, row ->
            key(row.id) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = row.key,
                            onValueChange = { rows[index] = row.copy(key = it); emit() },
                            label = { Text(stringResource(R.string.field_map_key)) },
                            isError = rowErrors.getOrNull(index) != null,
                            supportingText = rowErrors.getOrNull(index)?.let { id -> { Text(stringResource(id)) } },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        val remove = stringResource(R.string.field_map_remove)
                        IconButton(
                            onClick = { rows.removeAt(index); emit() },
                            modifier = Modifier.semantics { contentDescription = remove },
                        ) { Icon(DalkakIcons.Failure, contentDescription = null) }
                    }
                    TemplateTextField(
                        stringResource(R.string.field_map_value), row.value,
                        { rows[index] = row.copy(value = it); emit() }, refs = refs,
                    )
                }
            }
        }
        TextButton(onClick = { rows.add(MapRow(ids.getAndIncrement(), "", "")); emit() }, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(DalkakIcons.Plus, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
            Text(stringResource(R.string.field_map_add))
        }
        val message = error ?: supporting
        if (message != null) Text(message, style = MaterialTheme.typography.bodySmall,
            color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
