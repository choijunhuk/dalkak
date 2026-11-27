package app.dalkak.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.engine.model.MAX_RETRIES
import app.dalkak.engine.model.MAX_RETRY_BACKOFF_MILLIS
import app.dalkak.engine.model.RetryPolicy
import app.dalkak.engine.model.WhenOffline
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.registry.Definition
import app.dalkak.engine.registry.ParameterSpec
import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.validate.Severity
import app.dalkak.engine.validate.ValidationIssue
import app.dalkak.ui.components.Role
import app.dalkak.ui.components.color
import app.dalkak.ui.icons.DalkakIcons
import app.dalkak.engine.registry.Kind
import app.dalkak.ui.theme.LocalDalkakColors
import kotlinx.coroutines.launch

private val HTTP_METHODS = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "TRACE")

/** Why the last apply was not applied, shown in the open sheet. Null when there is nothing to say. */
val LocalSheetError = compositionLocalOf<String?> { null }

/** Counts the times an apply did not go through; each one shows the sheet again if a drag had hidden it. */
val LocalSheetReshow = compositionLocalOf { 0 }

/**
 * Bottom sheet with a role-colored bar, a scrolling body, and cancel / apply / delete buttons.
 * Closing it any other way (back, outside tap, swipe) keeps the input: [changed], valid
 * ([applyEnabled]) and without validation errors ([hasErrors] false) applies it, [changed] but not
 * valid or with errors asks, unchanged just closes. [onDismiss] closes without applying.
 * [LocalSheetError] shows why an apply did not go through.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SheetFrame(
    title: String,
    role: Role?,
    changed: Boolean,
    onDismiss: () -> Unit,
    onApply: () -> Unit,
    applyEnabled: Boolean = true,
    hasErrors: Boolean = false,
    onDelete: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    val reshow = LocalSheetReshow.current
    LaunchedEffect(reshow) { if (reshow > 0) sheetState.show() }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false; scope.launch { sheetState.show() } },
            title = { Text(stringResource(R.string.sheet_discard_title)) },
            text = { Text(stringResource(R.string.sheet_discard_body)) },
            confirmButton = { TextButton(onClick = { asking = false; onDismiss() }) { Text(stringResource(R.string.sheet_discard)) } },
            dismissButton = {
                TextButton(onClick = { asking = false; scope.launch { sheetState.show() } }) { Text(stringResource(R.string.sheet_continue)) }
            },
        )
    }
    ModalBottomSheet(
        onDismissRequest = {
            when (closeAction(changed, applyEnabled, hasErrors)) {
                CloseAction.Close -> onDismiss()
                CloseAction.Apply -> onApply()
                CloseAction.Ask -> asking = true
            }
        },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                if (role != null) {
                    val color = role.color(LocalDalkakColors.current)
                    Box(Modifier.width(4.dp).height(28.dp).background(color))
                    Icon(role.icon, contentDescription = null, tint = color, modifier = Modifier.padding(start = 8.dp))
                    Text(stringResource(role.label), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(start = 8.dp))
                }
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(start = if (role != null) 12.dp else 0.dp).semantics { heading() },
                )
            }
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            LocalSheetError.current?.let { message ->
                Text(
                    message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onDelete != null) {
                    TextButton(onClick = onDelete, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.editor_delete), color = MaterialTheme.colorScheme.error)
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.editor_cancel)) }
                Button(onClick = onApply, enabled = applyEnabled, modifier = Modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.medium) {
                    Text(stringResource(R.string.sheet_done))
                }
            }
        }
    }
}

/** Issue lines with an icon and a word, so severity is not shown by color alone. */
@Composable
fun IssueLines(issues: List<ValidationIssue>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        issues.forEach { issue ->
            val error = issue.severity == Severity.ERROR
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(
                    if (error) DalkakIcons.Failure else DalkakIcons.Minus,
                    contentDescription = null,
                    tint = if (error) MaterialTheme.colorScheme.error else LocalDalkakColors.current.warning,
                    modifier = Modifier.padding(top = 2.dp).width(16.dp),
                )
                Text(
                    stringResource(if (error) R.string.issue_error else R.string.issue_warning) + " · " +
                        issue.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

/** Common settings for a trigger, condition, or action built from a registry definition. */
@Composable
fun DefinitionSheet(
    definition: Definition,
    role: Role,
    path: String,
    initialParams: Map<String, Any?>,
    initialOptions: StepOptions?,
    refs: List<RefChoice>,
    validate: (Map<String, Any?>, StepOptions?) -> List<ValidationIssue>,
    onApply: (Map<String, Any?>, StepOptions?) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var params by remember { mutableStateOf(initialParams) }
    var options by remember { mutableStateOf(initialOptions) }
    val invalid = remember { mutableStateMapOf<String, Int>() }
    val blockText = rememberBlockText()
    val issues = remember(params, options) { validate(params, options).filter { ownerKey(it.path) == path }.map { it.forBlocks(definition, blockText) } }
    val names = definition.parameters.map { it.name }.toSet()
    val optionNames = setOf("timeout", "retry", "save_as", "continue_on_error")
    val general = issues.filter { fieldOf(path, it.path).let { field -> field == null || (field !in names && field !in optionNames) } }

    SheetFrame(
        title = definition.title,
        role = role,
        changed = params != initialParams || options != initialOptions || invalid.isNotEmpty(),
        onDismiss = onDismiss,
        onApply = { onApply(params, options) },
        applyEnabled = invalid.isEmpty(),
        hasErrors = issues.hasErrors(),
        onDelete = onDelete,
    ) {
        Text(definition.describe(params), style = MaterialTheme.typography.bodyLarge)
        definition.osNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        definition.notRunningText()?.let { NotRunningNote(it) }
        if (definition.kind == Kind.TRIGGER && definition.id.startsWith("wifi.") && (params["ssid"] as? String).orEmpty().isNotEmpty()) {
            Text(stringResource(R.string.trigger_wifi_ssid_unsupported), style = MaterialTheme.typography.bodySmall, color = LocalDalkakColors.current.warning)
        }
        IssueLines(general)
        definition.parameters.forEach { spec ->
            ParamField(
                spec = spec,
                initial = initialParams[spec.name],
                draft = params,
                hasInitial = initialParams.containsKey(spec.name),
                refs = refs,
                fieldIssues = issues.filter { fieldOf(path, it.path) == spec.name },
                onValue = { value ->
                    if (value is FieldValue.Invalid) invalid[spec.name] = value.message
                    else { params = params.withField(spec.name, value); invalid.remove(spec.name) }
                },
                invalidMessage = invalid[spec.name]?.let { stringResource(it) },
            )
        }
        options?.let { current ->
            AdvancedOptions(
                initial = initialOptions ?: current,
                canQueue = definition.id == "http.request",
                issues = issues.filter { fieldOf(path, it.path) in optionNames },
                onOptions = { options = it },
                onInvalid = { key, message -> if (message == null) invalid.remove(key) else invalid[key] = message },
            )
        }
    }
}

@Composable
fun NotRunningNote(@androidx.annotation.StringRes text: Int = R.string.not_running_yet) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(DalkakIcons.Minus, contentDescription = null, tint = LocalDalkakColors.current.warning)
        Text(stringResource(text), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ParamField(
    spec: ParameterSpec,
    initial: Any?,
    draft: Map<String, Any?>,
    hasInitial: Boolean,
    refs: List<RefChoice>,
    fieldIssues: List<ValidationIssue>,
    onValue: (FieldValue) -> Unit,
    invalidMessage: String?,
) {
    val label = if (spec.required) stringResource(R.string.field_required, spec.description) else spec.description
    val hint = paramHint(spec)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when {
            spec.allowedValues != null || spec.token -> {
                val values = spec.allowedValues?.toList() ?: HTTP_METHODS
                SelectField(
                    label = label,
                    options = values.map { it to valueLabel(it) },
                    selected = selectedOf(draft, spec.name),
                    onSelect = { onValue(if (it == null) FieldValue.Unset else FieldValue.Value(it)) },
                    clearLabel = if (spec.required) null else stringResource(R.string.field_use_default),
                    supporting = hint,
                )
            }
            spec.allowedElements != null && (initial == null || (initial is List<*> && initial.all { it in spec.allowedElements!! })) -> {
                var chosen by remember { mutableStateOf((initial as? List<*>).orEmpty().map { it.toString() }) }
                MultiSelectField(
                    label = label,
                    options = spec.allowedElements!!.toList().map { it to valueLabel(it) },
                    selected = chosen,
                    onChange = { chosen = it; onValue(if (it.isEmpty()) FieldValue.Unset else FieldValue.Value(it)) },
                )
                if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
            }
            spec.type == ParameterType.BOOLEAN && (initial == null || initial is Boolean) -> {
                var on by remember { mutableStateOf(initial as? Boolean ?: (spec.default as? Boolean ?: false)) }
                SwitchRow(label, on) { on = it; onValue(FieldValue.Value(it)) }
            }
            spec.type == ParameterType.DURATION && (initial == null || initial is String) ->
                DurationField(label, initial as? String, onValue, supporting = hint)
            spec.type == ParameterType.MAP && (initial == null || initial is Map<*, *>) ->
                MapField(label, (initial as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }, onValue, refs,
                    supporting = hint, error = invalidMessage)
            spec.type == ParameterType.STRING -> {
                var text by remember { mutableStateOf(plainText(initial)) }
                TemplateTextField(label, text, { text = it; onValue(parseField(spec.type, it)) }, refs = refs,
                    supporting = hint, error = invalidMessage)
            }
            spec.type == ParameterType.INTEGER || spec.type == ParameterType.NUMBER ->
                TemplateTextField(label, plainText(initial), { onValue(parseField(spec.type, it)) }, refs = refs,
                    supporting = hint, error = invalidMessage, keyboardType = KeyboardType.Number)
            // An explicit `null` in the file shows as "null"; an empty box means the key is left out.
            else -> TemplateTextField(label, if (hasInitial && initial == null) "null" else fragmentText(initial),
                { onValue(parseField(spec.type, it)) }, refs = refs, quoteRefs = true,
                mono = true, minLines = 3, supporting = hint ?: stringResource(R.string.field_yaml_hint), error = invalidMessage)
        }
        IssueLines(fieldIssues)
    }
}

/** Range, format, and default notes for a parameter, one line. */
@Composable
fun paramHint(spec: ParameterSpec): String? {
    val parts = buildList {
        if (spec.minimum != null && spec.maximum != null) add(stringResource(R.string.hint_range, spec.minimum!!, spec.maximum!!))
        else if (spec.minimum != null) add(stringResource(R.string.hint_min, spec.minimum!!))
        else if (spec.maximum != null) add(stringResource(R.string.hint_max, spec.maximum!!))
        if (spec.clockTime) add(stringResource(R.string.hint_clock))
        if (spec.positiveDuration) add(stringResource(R.string.hint_positive_duration))
        if (spec.default != null) add(stringResource(R.string.hint_default, plainText(spec.default)))
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

@Composable
fun valueLabel(value: String): String {
    val id = VALUE_LABELS[value] ?: return value
    return stringResource(R.string.value_with_raw, stringResource(id), value)
}

private val VALUE_LABELS = mapOf(
    "normal" to R.string.value_ringer_normal, "vibrate" to R.string.value_ringer_vibrate, "silent" to R.string.value_ringer_silent,
    "voice_call" to R.string.value_stream_voice_call, "system" to R.string.value_stream_system, "ring" to R.string.value_stream_ring,
    "music" to R.string.value_stream_music, "alarm" to R.string.value_stream_alarm, "notification" to R.string.value_stream_notification,
    "dtmf" to R.string.value_stream_dtmf,
    "wifi" to R.string.value_panel_wifi, "internet_connectivity" to R.string.value_panel_internet, "nfc" to R.string.value_panel_nfc,
    "volume" to R.string.value_panel_volume,
    "app" to R.string.value_source_app, "widget" to R.string.value_source_widget, "tile" to R.string.value_source_tile,
    "monday" to R.string.day_monday, "tuesday" to R.string.day_tuesday, "wednesday" to R.string.day_wednesday,
    "thursday" to R.string.day_thursday, "friday" to R.string.day_friday, "saturday" to R.string.day_saturday, "sunday" to R.string.day_sunday,
)

/** timeout, retry, save_as, continue_on_error: closed by default. */
@Composable
private fun AdvancedOptions(
    initial: StepOptions,
    /** `retry.when_offline: queue` is for `http.request` only. */
    canQueue: Boolean,
    issues: List<ValidationIssue>,
    onOptions: (StepOptions) -> Unit,
    onInvalid: (String, Int?) -> Unit,
) {
    var open by remember { mutableStateOf(initial != StepOptions()) }
    var options by remember { mutableStateOf(initial) }
    var retryMax by remember { mutableStateOf(initial.retry?.max?.toString() ?: "") }
    var backoff by remember { mutableStateOf(initial.retry?.backoff ?: "0ms") }
    var retryError by remember { mutableStateOf<Int?>(null) }
    var backoffError by remember { mutableStateOf<Int?>(null) }
    var timeoutError by remember { mutableStateOf<Int?>(null) }
    fun update(next: StepOptions) { options = next; onOptions(next) }
    fun updateRetry() {
        val max = retryMax.trim()
        if (max.isEmpty()) {
            retryError = null; backoffError = null
            onInvalid("retry", null); onInvalid("backoff", null); update(options.copy(retry = null)); return
        }
        // A count over the engine's limit keeps the last good retry and blocks apply until it is fixed.
        retryError = retryMaxProblem(max)
        if (retryError != null) { onInvalid("retry", retryError); return }
        onInvalid("retry", null)
        update(options.copy(retry = RetryPolicy(max.toInt(), backoff, options.retry?.whenOffline)))
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = !open },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.advanced_title), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
        Text(stringResource(if (open) R.string.advanced_close else R.string.advanced_open), style = MaterialTheme.typography.bodySmall)
    }
    if (open) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // The draft as it stood when this section was opened: reopening shows what the user last
            // entered, and the field keeps one starting value while it is being edited.
            val shownTimeout = remember { options.timeout }
            DurationField(
                stringResource(R.string.advanced_timeout), shownTimeout,
                { value ->
                    val text = (value as? FieldValue.Value)?.value as? String
                    val problem = (value as? FieldValue.Invalid)?.message
                        ?: R.string.field_invalid_duration.takeIf { text != null && splitDuration(text) != null && durationMillisOf(text) == null }
                    timeoutError = problem
                    onInvalid("timeout", problem)
                    if (problem == null) update(options.copy(timeout = text))
                },
                supporting = stringResource(R.string.advanced_timeout_hint),
                error = timeoutError?.let { limitText(it) },
            )
            TemplateTextField(
                stringResource(R.string.editor_retry_label), retryMax,
                { retryMax = it; updateRetry() },
                supporting = stringResource(R.string.advanced_retry_hint), keyboardType = KeyboardType.Number,
                error = retryError?.let { limitText(it) },
            )
            if (retryMax.isNotBlank()) {
                val shownBackoff = remember { backoff.takeIf { it != "0ms" } }
                DurationField(
                    stringResource(R.string.advanced_backoff), shownBackoff,
                    { value ->
                        // An entry that is not a duration keeps the last good interval and blocks apply until fixed.
                        val (next, problem) = backoffAfter(backoff, value)
                        backoff = next
                        backoffError = problem
                        onInvalid("backoff", problem)
                        updateRetry()
                    },
                    error = backoffError?.let { limitText(it) },
                )
            }
            val retry = options.retry
            if (canQueue && retry != null) {
                SwitchRow(stringResource(R.string.advanced_queue_offline), retry.whenOffline == WhenOffline.QUEUE) { queue ->
                    update(options.copy(retry = retry.copy(whenOffline = if (queue) WhenOffline.QUEUE else null)))
                }
            }
            TemplateTextField(
                stringResource(R.string.advanced_save_as), options.saveAs.orEmpty(),
                { update(options.copy(saveAs = it.trim().ifEmpty { null })) },
                supporting = stringResource(R.string.advanced_save_as_hint),
            )
            SwitchRow(stringResource(R.string.advanced_continue_on_error), options.continueOnError) {
                update(options.copy(continueOnError = it))
            }
            IssueLines(issues)
        }
    }
}

/** A field problem's text; the limit comes from the engine, not from a number written here. */
@Composable
private fun limitText(@androidx.annotation.StringRes id: Int): String = when (id) {
    R.string.field_retry_backoff_too_long -> stringResource(id, (MAX_RETRY_BACKOFF_MILLIS / 3_600_000L).toInt())
    R.string.field_retry_max_range -> stringResource(id, MAX_RETRIES)
    else -> stringResource(id)
}

/** `if` step: the condition text. The branches are edited in the block list. */
@Composable
fun IfSheet(
    initialCond: String,
    path: String,
    refs: List<RefChoice>,
    validate: (String) -> List<ValidationIssue>,
    onApply: (String) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var cond by remember { mutableStateOf(initialCond) }
    val blockText = rememberBlockText()
    val issues = remember(cond) { validate(cond).filter { ownerKey(it.path) == path }.map { it.forBlocks(null, blockText) } }
    SheetFrame(stringResource(R.string.control_if), Role.Do, cond != initialCond, onDismiss, { onApply(cond) },
        hasErrors = issues.hasErrors(), onDelete = onDelete) {
        TemplateTextField(
            stringResource(R.string.control_if_cond), cond, { cond = it }, refs = refs, mono = true,
            supporting = stringResource(R.string.control_cond_hint),
        )
        IssueLines(issues)
    }
}

/** `repeat` step: a count or a condition. */
@Composable
fun RepeatSheet(
    initialTimes: Long?,
    initialWhile: String?,
    path: String,
    refs: List<RefChoice>,
    validate: (Long?, String?) -> List<ValidationIssue>,
    onApply: (Long?, String?) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var byCount by remember { mutableStateOf(initialWhile == null) }
    var times by remember { mutableStateOf((initialTimes ?: if (initialWhile == null) 3L else null)?.toString().orEmpty()) }
    var whileText by remember { mutableStateOf(initialWhile.orEmpty()) }
    val parsedTimes = times.trim().toLongOrNull()
    val countInvalid = byCount && times.isNotBlank() && parsedTimes == null
    val draftTimes = if (byCount) parsedTimes else null
    val draftWhile = if (byCount) null else whileText
    val blockText = rememberBlockText()
    val issues = remember(draftTimes, draftWhile) {
        validate(draftTimes, draftWhile).filter { ownerKey(it.path) == path }.map { it.forBlocks(null, blockText) }
    }
    SheetFrame(
        stringResource(R.string.control_repeat), Role.Do,
        countInvalid || draftTimes != initialTimes || draftWhile != initialWhile, onDismiss, { onApply(draftTimes, draftWhile) },
        applyEnabled = !countInvalid && (draftTimes != null || draftWhile != null), hasErrors = issues.hasErrors(), onDelete = onDelete,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = byCount, onClick = { byCount = true }, label = { Text(stringResource(R.string.repeat_by_count)) })
            FilterChip(selected = !byCount, onClick = { byCount = false }, label = { Text(stringResource(R.string.repeat_by_condition)) })
        }
        if (byCount) {
            TemplateTextField(
                stringResource(R.string.repeat_count), times, { times = it }, keyboardType = KeyboardType.Number,
                supporting = stringResource(R.string.repeat_count_hint),
                error = if (countInvalid) stringResource(R.string.field_invalid_integer) else null,
            )
        } else {
            TemplateTextField(
                stringResource(R.string.repeat_condition), whileText, { whileText = it }, refs = refs, mono = true,
                supporting = stringResource(R.string.control_cond_hint),
            )
        }
        IssueLines(issues)
    }
}

/** `call` step: which macro, and the arguments it receives. */
@Composable
fun CallSheet(
    initialMacro: String,
    initialArgs: Map<String, Any?>,
    path: String,
    others: List<MacroRef>,
    refs: List<RefChoice>,
    validate: (String, Map<String, Any?>) -> List<ValidationIssue>,
    onApply: (String, Map<String, Any?>) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var macro by remember { mutableStateOf(initialMacro) }
    var picked by remember { mutableIntStateOf(0) }
    var args by remember { mutableStateOf(initialArgs) }
    var argsInvalid by remember { mutableStateOf<Int?>(null) }
    val blockText = rememberBlockText()
    val issues = remember(macro, args) { validate(macro, args).filter { ownerKey(it.path) == path }.map { it.forBlocks(null, blockText) } }
    SheetFrame(
        stringResource(R.string.control_call), Role.Do, macro != initialMacro || args != initialArgs || argsInvalid != null,
        onDismiss, { onApply(macro, args) },
        applyEnabled = argsInvalid == null, hasErrors = issues.hasErrors(), onDelete = onDelete,
    ) {
        if (others.isNotEmpty()) {
            SelectField(
                label = stringResource(R.string.call_pick),
                options = others.map { it.id to it.name },
                selected = macro.takeIf { id -> others.any { it.id == id } },
                onSelect = { id -> if (id != null) { macro = id; picked++ } },
            )
        } else {
            Text(stringResource(R.string.call_none), style = MaterialTheme.typography.bodySmall)
        }
        androidx.compose.runtime.key(picked) {
            TemplateTextField(stringResource(R.string.call_id), macro, { macro = it }, supporting = stringResource(R.string.call_id_hint))
        }
        MapField(
            stringResource(R.string.call_args), initialArgs,
            { value ->
                when (value) {
                    FieldValue.Unset -> { args = emptyMap(); argsInvalid = null }
                    is FieldValue.Value -> {
                        val map = value.value as? Map<*, *>
                        if (map == null) argsInvalid = R.string.field_invalid_map
                        else { args = map.entries.associate { it.key.toString() to it.value }; argsInvalid = null }
                    }
                    is FieldValue.Invalid -> argsInvalid = value.message
                }
            },
            refs, supporting = stringResource(R.string.call_args_hint),
            error = argsInvalid?.let { stringResource(it) },
        )
        IssueLines(issues)
    }
}
