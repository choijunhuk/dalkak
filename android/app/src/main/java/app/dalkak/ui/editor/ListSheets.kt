package app.dalkak.ui.editor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.engine.model.VarDecl
import app.dalkak.engine.validate.Severity
import app.dalkak.engine.validate.ValidationIssue
import app.dalkak.ui.icons.DalkakIcons

/** One row of the variables sheet while it is open. [key] keeps the row's text boxes stable. */
internal class VarDraft(
    val key: Int, name: String, type: String, defaultText: String, secret: Boolean, emptyDefault: Boolean = false,
    /** The declaration the row was opened from; null for a row added in the sheet. */
    private val original: VarDecl? = null,
) {
    private val openedText = defaultText
    var name by mutableStateOf(name)
    var type by mutableStateOf(type)
    var defaultText by mutableStateOf(defaultText)
    var secret by mutableStateOf(secret)

    /** The file says `default: ""` and the box has not been touched, so `""` is kept rather than read as "no default". */
    var emptyDefault by mutableStateOf(emptyDefault)

    /**
     * A row nobody touched hands back the declaration's own default, whatever its type or shape, so
     * opening and closing the sheet never rewrites (or un-hides) a value the box cannot show exactly.
     */
    fun parsedDefault(): FieldValue =
        if (original != null && type == original.type && defaultText == openedText) {
            if (original.default == null) FieldValue.Unset else FieldValue.Value(original.default)
        } else parseVariableDefault(type, defaultText, emptyIsValue = emptyDefault)

    /** `secret` is kept as it is, whatever the type: only the user's own switch turns it off. */
    fun toDecl(): VarDecl = VarDecl(name.trim(), type, (parsedDefault() as? FieldValue.Value)?.value, secret)
}

/** The rows the sheet starts with for [initial]. */
internal fun draftsFor(initial: List<VarDecl>): List<VarDraft> = initial.mapIndexed { index, v ->
    VarDraft(index, v.name, v.type, if (v.type == "string") plainText(v.default) else fragmentText(v.default), v.secret,
        emptyDefault = hasEmptyStringDefault(v), original = v)
}

/** The declarations the sheet makes when it is opened and closed with nothing changed. */
internal fun declsAfterOpening(initial: List<VarDecl>): List<VarDecl> = draftsFor(initial).map { it.toDecl() }

/**
 * What the sheet shows and announces for a variable's default. A secret shows only masking and
 * announces nothing of its value, whatever its type. (The box itself holds the text so it can be edited.)
 */
data class DefaultForm(val input: DefaultInput, val shown: String, val announced: String)

fun defaultFormOf(type: String, secret: Boolean, text: String): DefaultForm {
    val input = defaultInputFor(type, secret)
    return if (input == DefaultInput.MaskedText) DefaultForm(input, "\u2022".repeat(text.length), "") else DefaultForm(input, text, text)
}

/** Names, types, defaults, and the secret flag of the macro's variables. */
@Composable
fun VariablesSheet(
    initial: List<VarDecl>,
    uses: (String) -> Int,
    computedNames: Int,
    validate: (List<VarDecl>) -> List<ValidationIssue>,
    onApply: (List<VarDecl>, Map<String, String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var asking by remember { mutableStateOf<VarDraft?>(null) }
    var nextKey by remember { mutableIntStateOf(initial.size) }
    val drafts = remember {
        mutableStateListOf<VarDraft>().apply { addAll(draftsFor(initial)) }
    }
    val decls = drafts.map { it.toDecl() }
    val issues = remember(decls) { validate(decls) }
    val blockText = rememberBlockText()
    val duplicates = duplicateNames(drafts.map { it.name })
    val renames = variableRenames(initial, drafts.map { it.key.takeIf { k -> k < initial.size } to it.name })
    val namesChange = renames.isNotEmpty() || initial.indices.any { index -> drafts.none { it.key == index } }
    val blocked = drafts.any { it.name.isBlank() || it.parsedDefault() is FieldValue.Invalid } || duplicates.isNotEmpty()
    asking?.let { draft ->
        val name = initial.getOrNull(draft.key)?.name ?: draft.name
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(stringResource(R.string.variable_remove_used_title)) },
            text = {
                Text(stringResource(R.string.variable_remove_used_body, name, uses(name)) +
                    if (computedNames > 0) "\n" + stringResource(R.string.variable_computed_names, computedNames) else "")
            },
            confirmButton = { TextButton(onClick = { drafts.remove(draft); asking = null }) { Text(stringResource(R.string.editor_delete)) } },
            dismissButton = { TextButton(onClick = { asking = null }) { Text(stringResource(R.string.editor_cancel)) } },
        )
    }
    SheetFrame(
        title = stringResource(R.string.variables_title),
        role = null,
        changed = decls != initial || blocked,
        onDismiss = onDismiss,
        onApply = { onApply(decls, renames) },
        applyEnabled = !blocked,
        hasErrors = issues.any { it.severity == Severity.ERROR && ownerKey(it.path) == "vars" },
    ) {
        Text(stringResource(R.string.variables_intro), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (computedNames > 0 && namesChange) {
            Text(stringResource(R.string.variable_computed_names, computedNames), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (drafts.isEmpty()) Text(stringResource(R.string.variables_empty), style = MaterialTheme.typography.bodyLarge)
        drafts.forEachIndexed { index, draft -> androidx.compose.runtime.key(draft.key) {
            val own = issues.filter { it.path == "vars.${draft.name}" || it.path.startsWith("vars.${draft.name}.") }
                .map { it.forBlocks(null, blockText) }
            Card(
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = draft.name,
                            onValueChange = { draft.name = it },
                            label = { Text(stringResource(R.string.variable_name)) },
                            isError = draft.name.isBlank() || draft.name.trim() in duplicates,
                            supportingText = when {
                                draft.name.isBlank() -> ({ Text(stringResource(R.string.variable_name_required)) })
                                draft.name.trim() in duplicates -> ({ Text(stringResource(R.string.variable_name_duplicate)) })
                                else -> null
                            },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        val remove = stringResource(R.string.variable_remove, draft.name)
                        IconButton(onClick = {
                            val original = initial.getOrNull(draft.key)?.name
                            if (original != null && uses(original) > 0) asking = draft else drafts.removeAt(index)
                        }, modifier = Modifier.semantics { contentDescription = remove }) {
                            Icon(DalkakIcons.Failure, contentDescription = null)
                        }
                    }
                    SelectField(
                        label = stringResource(R.string.variable_type),
                        options = VARIABLE_TYPES.map { it to it },
                        selected = draft.type,
                        onSelect = { type ->
                            if (type != null && type != draft.type) {
                                // The secret switch stays as it is (only the user turns it off); the value is cleared.
                                draft.type = type
                                draft.defaultText = ""
                                draft.emptyDefault = false
                            }
                        },
                    )
                    val parsed = draft.parsedDefault()
                    val defaultError = (parsed as? FieldValue.Invalid)?.message?.let { stringResource(it) }
                    // A secret hides its value whatever the declared type, so a wrongly declared one cannot show it.
                    val form = defaultFormOf(draft.type, draft.secret, draft.defaultText)
                    if (form.input == DefaultInput.Choice) {
                        SelectField(
                            label = stringResource(R.string.variable_default),
                            options = listOf("true" to "true", "false" to "false"),
                            selected = draft.defaultText.ifEmpty { null },
                            onSelect = { draft.defaultText = it.orEmpty() },
                            clearLabel = stringResource(R.string.variable_no_default),
                        )
                    } else {
                        androidx.compose.runtime.key(draft.key, draft.type) {
                            TemplateTextField(
                                label = stringResource(R.string.variable_default),
                                text = draft.defaultText,
                                onTextChange = { draft.defaultText = it; draft.emptyDefault = false },
                                masked = draft.secret,
                                mono = draft.type == "map" || draft.type == "list",
                                minLines = if (draft.type == "map" || draft.type == "list") 2 else 1,
                                keyboardType = if (draft.type == "integer" || draft.type == "number") KeyboardType.Number else KeyboardType.Text,
                                error = defaultError,
                            )
                        }
                    }
                    SwitchRow(stringResource(R.string.variable_secret), draft.secret) { draft.secret = it }
                    if (draft.type != "string") {
                        Text(stringResource(R.string.variable_secret_string_only), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IssueLines(own)
                }
            }
        } }
        TextButton(
            onClick = { drafts.add(VarDraft(nextKey++, "", "string", "", false)) },
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Icon(DalkakIcons.Plus, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
            Text(stringResource(R.string.variable_add))
        }
    }
}

/** Name and description. The id follows the name for a new macro and is fixed once saved. */
@Composable
fun MetaSheet(
    initialName: String,
    initialDescription: String,
    currentId: String,
    idLocked: Boolean,
    idCustom: Boolean,
    previewId: (String) -> String,
    onApply: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    var description by remember { mutableStateOf(initialDescription) }
    SheetFrame(
        title = stringResource(R.string.meta_title),
        role = null,
        changed = name.trim() != initialName || description != initialDescription,
        onDismiss = onDismiss,
        onApply = { onApply(name.trim(), description) },
        applyEnabled = name.isNotBlank(),
    ) {
        TemplateTextField(stringResource(R.string.meta_name), name, { name = it },
            error = if (name.isBlank()) stringResource(R.string.meta_name_required) else null)
        TemplateTextField(stringResource(R.string.meta_description), description, { description = it }, minLines = 2)
        Text(
            when {
                idLocked -> stringResource(R.string.meta_id_locked, currentId)
                idCustom -> stringResource(R.string.meta_id_custom, currentId)
                else -> stringResource(R.string.meta_id_auto, previewId(name.trim()))
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
