package app.dalkak.ui.screens

import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role as SemanticRole
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dalkak.R
import app.dalkak.engine.model.MacroDoc
import app.dalkak.ui.editor.BlockEditor
import app.dalkak.ui.editor.JumpRequest
import app.dalkak.ui.editor.MacroRef
import app.dalkak.BuildConfig
import app.dalkak.ui.editor.BlockEditResult
import app.dalkak.ui.editor.RejectReason
import app.dalkak.ui.editor.applyBlockEdit
import app.dalkak.ui.editor.buildVariantOf
import app.dalkak.ui.editor.commentsMayBeLost
import app.dalkak.ui.editor.ownerKey
import app.dalkak.engine.model.SourcePosition
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.Severity
import app.dalkak.engine.validate.ValidationIssue
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import app.dalkak.store.StoredMacro
import app.dalkak.ui.icons.DalkakIcons
import app.dalkak.ui.theme.LocalDalkakColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class PendingEdit(
    val change: (MacroDoc) -> MacroDoc?,
    val after: () -> Unit,
    val rejected: (RejectReason) -> Unit,
)

internal data class CheckedYaml(val parsed: ParseResult, val issues: List<ValidationIssue>)

internal fun inspectYaml(text: String, savedId: String? = null): CheckedYaml {
    val parsed = MacroParser().parse(text)
    val issues = when (parsed) {
        is ParseResult.Success -> MacroValidator.validate(parsed.document) + listOfNotNull(
            if (savedId != null && parsed.document.metadata.id != savedId) {
                ValidationIssue(
                    Severity.ERROR,
                    "id",
                    parsed.document.positions["id"] ?: SourcePosition(),
                    "저장된 매크로의 id는 바꿀 수 없어요. 복제를 사용해 주세요.",
                )
            } else null,
        )
        is ParseResult.Failure -> parsed.errors.map {
            ValidationIssue(Severity.ERROR, it.path, it.position, it.message)
        }
    }
    return CheckedYaml(parsed, issues)
}

internal fun editorIssueMessage(message: String, translate: (Int) -> String): String {
    val leadIn = "YAML 문법을 확인하세요: "
    if (!message.startsWith(leadIn)) return message
    val problem = message.removePrefix(leadIn).lowercase()
    val translation = when {
        "expected ',' or ']'" in problem -> R.string.editor_yaml_flow_list
        "expected ',' or '}'" in problem -> R.string.editor_yaml_flow_map
        "could not find expected ':'" in problem -> R.string.editor_yaml_missing_colon
        "mapping values are not allowed here" in problem -> R.string.editor_yaml_mapping_value
        "expected <block end>" in problem -> R.string.editor_yaml_indentation
        "unexpected end of stream" in problem -> R.string.editor_yaml_unclosed
        "expected the node content" in problem -> R.string.editor_yaml_missing_value
        else -> return message
    }
    return leadIn + translate(translation)
}

private suspend fun checkYaml(text: String, savedId: String?): CheckedYaml =
    withContext(Dispatchers.Default) { inspectYaml(text, savedId) }

@Composable
fun MacroEditorScreen(
    initialYaml: String,
    initialId: String?,
    onBack: () -> Unit,
    onSave: suspend (String, String?) -> StoredMacro?,
    onRun: (StoredMacro, Boolean) -> Unit,
    onDuplicate: (String) -> Unit,
    onDelete: (String) -> Unit,
    onHistory: (String) -> Unit,
    knownMacros: List<MacroRef> = emptyList(),
    startOnCode: Boolean = false,
    /** Where the macro came from and what the market said about it ("마켓에서 설치 · 차단됨: ..."); null for a macro of the user's own. */
    marketNote: String? = null,
    /** The macro's market screen (upload, update, report); the id of the saved macro. */
    onMarket: (String) -> Unit = {},
) {
    val saveFailedText = stringResource(R.string.editor_save_failed)
    val resources = LocalResources.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val backDescription = stringResource(R.string.editor_back)
    val moreDescription = stringResource(R.string.editor_more)
    val scope = rememberCoroutineScope()
    val codeScroll = rememberScrollState()
    val blockScroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    var lineTops by remember { mutableStateOf(emptyList<Float>()) }
    var editor by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initialYaml))
    }
    var savedYaml by rememberSaveable { mutableStateOf(initialYaml) }
    var savedId by rememberSaveable { mutableStateOf(initialId) }
    val initialChecked = remember(initialYaml, initialId) { inspectYaml(editor.text, initialId) }
    // A text that does not parse has no blocks to show, so start on the code tab.
    var isCode by rememberSaveable { mutableStateOf(startOnCode || initialChecked.parsed !is ParseResult.Success) }
    val scroll = if (isCode) codeScroll else blockScroll
    var issues by remember { mutableStateOf(initialChecked.issues) }
    var parsed by remember { mutableStateOf(initialChecked.parsed) }
    var validating by remember { mutableStateOf(false) }
    var commentsAcknowledged by rememberSaveable { mutableStateOf(false) }
    var pendingEdit by remember { mutableStateOf<PendingEdit?>(null) }
    var addPrompted by rememberSaveable { mutableStateOf(false) }
    var previousText by remember { mutableStateOf<String?>(null) }
    var confirmDuplicate by remember { mutableStateOf(false) }
    var jump by remember { mutableStateOf<JumpRequest?>(null) }
    var jumpCount by remember { mutableIntStateOf(0) }
    val variant = buildVariantOf(BuildConfig.IS_FULL)
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var savedFeedback by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showRunMenu by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }

    LaunchedEffect(initialId, initialYaml) {
        if (savedId != initialId || savedYaml != initialYaml) {
            val unchanged = editor.text == savedYaml
            savedYaml = initialYaml
            savedId = initialId
            if (unchanged) editor = TextFieldValue(initialYaml)
            validating = true
        }
    }

    LaunchedEffect(editor.text, savedId) {
        delay(280)
        if (!validating) return@LaunchedEffect
        val checked = checkYaml(editor.text, savedId)
        parsed = checked.parsed
        issues = checked.issues
        validating = false
    }

    suspend fun saveDraft(): StoredMacro? {
        if (saving) return null
        saving = true
        val text = editor.text
        val previousId = savedId
        try {
            val checked = checkYaml(text, previousId)
            issues = checked.issues
            parsed = checked.parsed
            validating = false
            if (checked.issues.any { it.severity == Severity.ERROR }) {
                if (checked.parsed !is ParseResult.Success) isCode = true
                return null
            }
            return onSave(text, previousId).also { stored ->
                if (stored != null) {
                    savedYaml = stored.yaml
                    savedId = stored.document.metadata.id
                    saveError = null
                    savedFeedback = true
                } else {
                    saveError = saveFailedText
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            saveError = failure.message ?: saveFailedText
            return null
        } finally {
            saving = false
        }
    }

    fun recheck(text: String) {
        val checked = inspectYaml(text, savedId)
        parsed = checked.parsed
        issues = checked.issues
        validating = false
    }

    // Block edits rewrite the text in canonical form, so the code tab and the block tab see one text.
    // The edit is applied to the text as it is now, not to the last parse, which can lag a code edit.
    // An edit that is not applied leaves the text as it is; the block editor tells the user why.
    fun commitBlockEdit(change: (MacroDoc) -> MacroDoc?, after: () -> Unit, rejected: (RejectReason) -> Unit) {
        val text = when (val result = applyBlockEdit(editor.text, change)) {
            is BlockEditResult.Applied -> result.text
            is BlockEditResult.Rejected -> {
                recheck(editor.text)
                rejected(result.reason)
                return
            }
        }
        previousText = editor.text
        editor = TextFieldValue(text)
        saveError = null
        savedFeedback = false
        recheck(text)
        after()
    }

    fun blockEdit(change: (MacroDoc) -> MacroDoc?, after: () -> Unit, rejected: (RejectReason) -> Unit) {
        if (!commentsAcknowledged && commentsMayBeLost(editor.text)) pendingEdit = PendingEdit(change, after, rejected)
        else commitBlockEdit(change, after, rejected)
    }

    fun undoBlockEdit() {
        val text = previousText ?: return
        previousText = null
        editor = TextFieldValue(text)
        recheck(text)
    }

    fun goToLine(issue: ValidationIssue) {
        val lineStart = editor.text.lineSequence().take(issue.line - 1).sumOf { it.length + 1 }
        editor = editor.copy(selection = TextRange(lineStart.coerceIn(0, editor.text.length)))
        if (isCode) focus.requestFocus() else isCode = true
        scope.launch {
            delay(60)
            codeScroll.animateScrollTo(lineTops.getOrElse(issue.line - 1) { 0f }.toInt())
        }
    }

    fun goToFirstError() {
        val first = issues.firstOrNull { it.severity == Severity.ERROR } ?: return
        if (isCode || parsed !is ParseResult.Success) goToLine(first)
        else jump = JumpRequest(ownerKey(first.path), ++jumpCount)
    }

    fun goBack() {
        if (saving) return
        if (editor.text != savedYaml) confirmDiscard = true else onBack()
    }

    BackHandler { goBack() }
    val document = (parsed as? ParseResult.Success)?.document
    val title = document?.metadata?.name ?: savedId ?: stringResource(R.string.add_macro)
    val errorCount = issues.count { it.severity == Severity.ERROR }

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = ::goBack,
                enabled = !saving,
                modifier = Modifier.semantics { contentDescription = backDescription },
            ) { Text("←", fontSize = 24.sp) }
            Text(
                title,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleLarge,
            )
            Box {
                TextButton(onClick = { showRunMenu = true }, enabled = !saving) { Text(stringResource(R.string.editor_run)) }
                DropdownMenu(expanded = showRunMenu, onDismissRequest = { showRunMenu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.editor_run_real)) },
                        enabled = !saving,
                        onClick = {
                            showRunMenu = false
                            scope.launch { saveDraft()?.let { onRun(it, false) } }
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.editor_run_dry)) },
                        enabled = !saving,
                        onClick = {
                            showRunMenu = false
                            scope.launch { saveDraft()?.let { onRun(it, true) } }
                        },
                    )
                }
            }
            Box {
                IconButton(
                    onClick = { showMoreMenu = true },
                    enabled = !saving,
                    modifier = Modifier.semantics { contentDescription = moreDescription },
                ) { Text("⋮", fontSize = 24.sp) }
                DropdownMenu(expanded = showMoreMenu, onDismissRequest = { showMoreMenu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.editor_duplicate)) },
                        enabled = !saving && savedId != null,
                        onClick = {
                            showMoreMenu = false
                            // Duplicate the saved file, not the text being edited: the id-lock
                            // error tells the user to duplicate, so this must work while the
                            // editor has validation errors. Unsaved edits are not in the copy.
                            if (editor.text != savedYaml) confirmDuplicate = true else savedId?.let(onDuplicate)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.editor_history)) },
                        enabled = !saving && savedId != null,
                        onClick = {
                            showMoreMenu = false
                        savedId?.let(onHistory)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.editor_market)) },
                        enabled = !saving && savedId != null,
                        onClick = {
                            showMoreMenu = false
                            savedId?.let(onMarket)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.editor_delete)) },
                        enabled = !saving && savedId != null,
                        onClick = { showMoreMenu = false; confirmDelete = true },
                    )
                }
            }
        }

        if (marketNote != null) {
            Text(
                marketNote,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
            val shape = MaterialTheme.shapes.medium
            Row(
                Modifier.width(240.dp).clip(shape)
                    .border(1.dp, MaterialTheme.colorScheme.outline, shape)
                    .selectableGroup(),
            ) {
                listOf(R.string.editor_block, R.string.editor_code).forEachIndexed { index, label ->
                    val code = index == 1
                    val selected = code == isCode
                    Box(
                        Modifier.weight(1f).heightIn(min = 48.dp)
                            .background(
                                if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                            )
                            .selectable(selected = selected, role = SemanticRole.Tab) {
                                if (!code) {
                                    focusManager.clearFocus()
                                    keyboard?.hide()
                                    // Blocks must show what the code tab holds right now, not the last delayed check.
                                    recheck(editor.text)
                                }
                                isCode = code
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            stringResource(label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (isCode) {
                CodeEditor(editor, issues.filter { it.severity == Severity.ERROR }.map { it.line }.toSet(), saving, onValueChange = {
                    editor = it
                    validating = true
                    commentsAcknowledged = false
                    previousText = null
                    saveError = null
                    savedFeedback = false
                }, focus = focus, onLineTops = { if (lineTops != it) lineTops = it })
                issues.forEach { issue ->
                    val retryLabel = stringResource(R.string.editor_retry_label)
                    val issueMessage = editorIssueMessage(issue.message, resources::getString)
                    val label = stringResource(R.string.editor_line_issue, issue.line, issueMessage.replace("retry.max", retryLabel))
                    val error = issue.severity == Severity.ERROR
                    TextButton(onClick = { goToLine(issue) }) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(
                                if (error) DalkakIcons.Failure else DalkakIcons.Minus,
                                contentDescription = null,
                                tint = if (error) MaterialTheme.colorScheme.error else LocalDalkakColors.current.warning,
                            )
                            Text(
                                text = if (error) label else "${stringResource(R.string.editor_warning)} · $label",
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            } else if (document == null) {
                Text(stringResource(R.string.editor_parse_failed), style = MaterialTheme.typography.bodyLarge)
                TextButton(onClick = { isCode = true }) { Text(stringResource(R.string.editor_code)) }
            } else {
                BlockEditor(
                    document = document,
                    issues = issues,
                    idLocked = savedId != null,
                    otherMacros = knownMacros,
                    variant = variant,
                    openAddWhenEmpty = savedId == null && !addPrompted,
                    onAutoOpened = { addPrompted = true },
                    jump = jump,
                    onEdit = ::blockEdit,
                    onUndo = ::undoBlockEdit,
                )
            }
            if (saveError != null) {
                Text(saveError.orEmpty(), color = MaterialTheme.colorScheme.onSurface)
            }
            Spacer(Modifier.height(8.dp))
        }

        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (savedFeedback) Text(stringResource(R.string.editor_saved), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.weight(1f))
                val errorLabel = stringResource(R.string.editor_error_count, errorCount)
                val goToError = stringResource(R.string.editor_go_to_error)
                Button(
                    onClick = { if (errorCount > 0) goToFirstError() else scope.launch { saveDraft() } },
                    enabled = !saving && !validating,
                    shape = MaterialTheme.shapes.medium,
                    colors = ButtonDefaults.buttonColors(disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        if (errorCount > 0) contentDescription = "$errorLabel, $goToError"
                    },
                ) {
                    if (errorCount > 0) {
                        Icon(DalkakIcons.Failure, contentDescription = null, modifier = Modifier.padding(end = 6.dp))
                        Text(errorLabel)
                    } else Text(stringResource(R.string.editor_save))
                }
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.editor_discard_title)) },
            text = { Text(stringResource(R.string.editor_discard_body)) },
            confirmButton = { TextButton(onClick = { confirmDiscard = false; onBack() }) { Text(stringResource(R.string.editor_discard)) } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.editor_cancel)) } },
        )
    }
    pendingEdit?.let { (next, after, rejected) ->
        AlertDialog(
            onDismissRequest = { pendingEdit = null; rejected(RejectReason.CommentsDeclined) },
            title = { Text(stringResource(R.string.editor_comments_title)) },
            text = { Text(stringResource(R.string.editor_comments_body)) },
            confirmButton = {
                TextButton(onClick = { pendingEdit = null; commentsAcknowledged = true; commitBlockEdit(next, after, rejected) }) {
                    Text(stringResource(R.string.editor_comments_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingEdit = null; rejected(RejectReason.CommentsDeclined) }) { Text(stringResource(R.string.editor_cancel)) }
            },
        )
    }
    if (confirmDuplicate) {
        AlertDialog(
            onDismissRequest = { confirmDuplicate = false },
            title = { Text(stringResource(R.string.editor_duplicate_dirty_title)) },
            text = { Text(stringResource(R.string.editor_duplicate_dirty_body)) },
            confirmButton = {
                TextButton(onClick = { confirmDuplicate = false; savedId?.let(onDuplicate) }) {
                    Text(stringResource(R.string.editor_duplicate_dirty_confirm))
                }
            },
            dismissButton = { TextButton(onClick = { confirmDuplicate = false }) { Text(stringResource(R.string.editor_cancel)) } },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.editor_delete_title)) },
            text = { Text(stringResource(R.string.editor_delete_body)) },
            confirmButton = { TextButton(onClick = { confirmDelete = false; savedId?.let(onDelete) }) { Text(stringResource(R.string.editor_delete)) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.editor_cancel)) } },
        )
    }
}
