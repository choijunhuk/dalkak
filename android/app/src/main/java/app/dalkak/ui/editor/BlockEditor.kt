package app.dalkak.ui.editor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role as SemanticRole
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.VariableRefs
import app.dalkak.engine.registry.BuildVariant
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.ValidationIssue
import app.dalkak.ui.components.Role
import app.dalkak.ui.components.color
import app.dalkak.ui.components.describeMacroPart
import app.dalkak.ui.components.describeStep
import app.dalkak.ui.icons.DalkakIcons
import app.dalkak.ui.theme.LocalDalkakColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** A saved macro the `call` step can pick. */
data class MacroRef(val id: String, val name: String)

/** Ask the block list to scroll to the item whose path is [key]. A new [nonce] repeats the request. */
data class JumpRequest(val key: String, val nonce: Int)

private sealed interface Sheet {
    data class Add(val target: AddTarget) : Sheet
    data class Edit(val id: ItemId) : Sheet
    data object Variables : Sheet
    data object Meta : Sheet
}

/** [stamp] makes each notice a new value, so the 6 second timer restarts even for the same text. */
private data class Notice(val text: String, val undo: Boolean = false, val stamp: Int = 0)

private class RowAction(val label: Int, val enabled: Boolean = true, val onClick: () -> Unit)

/** What the rows below need from the editor. Built once per composition of [BlockEditor]. */
private class BlockScope(
    val document: MacroDoc,
    val byOwner: Map<String, List<ValidationIssue>>,
    val requesters: MutableMap<String, BringIntoViewRequester>,
    val onOpen: (ItemId) -> Unit,
    val onAdd: (AddTarget) -> Unit,
    val onMove: (StepRef, Int) -> Unit,
    val onDelete: (ItemId) -> Unit,
) {
    @OptIn(ExperimentalFoundationApi::class)
    fun requester(key: String) = requesters.getOrPut(key) { BringIntoViewRequester() }
}

/**
 * The block tab: name, three sections, "실패 시", and variables. Every change is a new [MacroDoc]
 * handed to [onEdit] as a function of the document; the screen applies it to the text as it is at
 * that moment and writes it back. [onEdit] calls its second argument once the change is in, which
 * can be after the user confirms the comment warning, or its third when the change was not applied
 * (the text stays as it was).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BlockEditor(
    document: MacroDoc,
    issues: List<ValidationIssue>,
    idLocked: Boolean,
    otherMacros: List<MacroRef>,
    variant: BuildVariant,
    openAddWhenEmpty: Boolean,
    onAutoOpened: () -> Unit,
    jump: JumpRequest?,
    onEdit: ((MacroDoc) -> MacroDoc?, () -> Unit, (RejectReason) -> Unit) -> Unit,
    onUndo: () -> Unit,
) {
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var notice by remember { mutableStateOf<Notice?>(null) }
    var ownJump by remember { mutableStateOf<JumpRequest?>(null) }
    var jumpCount by remember { mutableIntStateOf(0) }
    var noticeCount by remember { mutableIntStateOf(0) }
    var sheetError by remember { mutableStateOf<String?>(null) }
    var sheetReshow by remember { mutableIntStateOf(0) }
    val requesters = remember { mutableMapOf<String, BringIntoViewRequester>() }
    val blockText = rememberBlockText()
    val byOwner = remember(issues, document) { issues.forBlocks(document, blockText).byOwner() }
    val resources = LocalResources.current
    val existingIds = remember(otherMacros) { otherMacros.map { it.id }.toSet() }

    fun jumpTo(key: String) { ownJump = JumpRequest(key, ++jumpCount) }
    fun notify(text: String, undo: Boolean = false) { notice = Notice(text, undo, ++noticeCount) }
    // A change that was not applied is told in a notice card, and in the open sheet, which keeps the user's input.
    fun edit(after: () -> Unit = {}, change: (MacroDoc) -> MacroDoc?) {
        notice = null
        sheetError = null
        onEdit(change, after) { reason ->
            // The sheet may already be hidden (dragged away before the warning), so it is shown again with its input.
            sheetReshow++
            rejectionText(reason)?.let { id ->
                val text = resources.getString(id)
                sheetError = text
                notify(text)
            }
        }
    }
    LaunchedEffect(sheet) { sheetError = null }
    val context = LocalContext.current
    var pendingSms by remember { mutableStateOf<Pair<AddChoice, AddTarget>?>(null) }
    fun addChoice(choice: AddChoice, target: AddTarget) {
        val stepList = (target as? AddTarget.Steps)?.list ?: StepList(Root.DO)
        var outcome: AddOutcome? = null
        sheet = null
        edit({
            outcome?.let { added ->
                jumpTo(added.id.path)
                if (added.role != target.role) {
                    notify(resources.getString(R.string.editor_added_to, choice.titleText(resources), resources.getString(added.role.label)))
                }
                if (choice.hasSettings()) sheet = Sheet.Edit(added.id)
            }
        }) { doc -> doc.add(choice, stepList)?.also { outcome = it }?.doc }
    }
    pendingSms?.let { (choice, target) ->
        AlertDialog(
            onDismissRequest = { pendingSms = null },
            title = { Text(stringResource(R.string.sms_risk_title)) },
            text = { Text(stringResource(R.string.sms_risk_body)) },
            confirmButton = {
                TextButton(onClick = { SmsRisk.acknowledge(context); pendingSms = null; addChoice(choice, target) }) {
                    Text(stringResource(R.string.sms_risk_confirm))
                }
            },
            dismissButton = { TextButton(onClick = { pendingSms = null }) { Text(stringResource(R.string.editor_cancel)) } },
        )
    }

    // Once per new macro: the screen remembers it, so switching tabs or turning the phone does not reopen it.
    LaunchedEffect(Unit) {
        if (openAddWhenEmpty && document.triggers.isEmpty()) {
            onAutoOpened()
            sheet = Sheet.Add(AddTarget.Triggers)
        }
    }
    LaunchedEffect(notice) {
        if (notice != null) { delay(6_000); notice = null }
    }
    suspend fun scrollTo(request: JumpRequest?) {
        if (request == null) return
        delay(80)
        try { requesters[request.key]?.bringIntoView() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
    }
    LaunchedEffect(jump) { scrollTo(jump) }
    LaunchedEffect(ownJump) { scrollTo(ownJump) }

    val scope = BlockScope(
        document, byOwner, requesters,
        onOpen = { sheet = Sheet.Edit(it) },
        onAdd = { sheet = Sheet.Add(it) },
        onMove = { ref, delta ->
            edit({ jumpTo(StepRef(ref.list, ref.index + delta).path) }) { it.moveStep(ref, delta) }
        },
        onDelete = { id ->
            edit({ notify(resources.getString(R.string.editor_item_deleted), undo = true) }) { it.remove(id) }
        },
    )

    MetaCard(scope, idLocked) { sheet = Sheet.Meta }
    notice?.let { current -> NoticeCard(current, onUndo = { notice = null; onUndo() }) }

    RoleSection(scope, "when", Role.When, stringResource(R.string.role_when)) {
        if (document.triggers.isEmpty()) {
            EmptyHint(R.string.when_empty, R.string.editor_add_when) { scope.onAdd(AddTarget.Triggers) }
        } else {
            document.triggers.forEachIndexed { index, trigger ->
                val definition = Registry.find(trigger.typeId, Kind.TRIGGER)
                ItemRow(scope, ItemId.TriggerAt(index), null, describeMacroPart(Kind.TRIGGER, trigger.typeId, trigger.parameters),
                    null, definition?.notRunningText(), definition != null,
                    listOf(RowAction(R.string.editor_delete) { scope.onDelete(ItemId.TriggerAt(index)) }))
            }
            AddButton(R.string.editor_add_when) { scope.onAdd(AddTarget.Triggers) }
        }
    }
    RoleSection(scope, "if", Role.If, stringResource(R.string.role_if), stringResource(R.string.editor_optional)) {
        if (document.conditions.isEmpty()) {
            EmptyHint(R.string.if_empty, R.string.editor_add_if) { scope.onAdd(AddTarget.Conditions) }
        } else {
            document.conditions.forEachIndexed { index, condition ->
                val definition = Registry.find(condition.typeId, Kind.CONDITION)
                ItemRow(scope, ItemId.ConditionAt(index), null, describeMacroPart(Kind.CONDITION, condition.typeId, condition.parameters),
                    null, definition?.notRunningText(), definition != null,
                    listOf(RowAction(R.string.editor_delete) { scope.onDelete(ItemId.ConditionAt(index)) }))
            }
            AddButton(R.string.editor_add_if) { scope.onAdd(AddTarget.Conditions) }
        }
    }
    RoleSection(scope, "do", Role.Do, stringResource(R.string.role_do)) {
        val list = StepList(Root.DO)
        if (document.steps.isEmpty()) {
            EmptyHint(R.string.do_empty, R.string.editor_add_do) { scope.onAdd(AddTarget.Steps(list)) }
        } else {
            StepListBlock(scope, list, document.steps)
            AddButton(R.string.editor_add_do) { scope.onAdd(AddTarget.Steps(list)) }
        }
    }
    RoleSection(scope, "on_error", Role.Do, stringResource(R.string.editor_on_error), icon = DalkakIcons.Failure) {
        val list = StepList(Root.ON_ERROR)
        if (document.onError.isEmpty()) {
            EmptyHint(R.string.on_error_empty, R.string.editor_add_on_error) { scope.onAdd(AddTarget.Steps(list)) }
        } else {
            StepListBlock(scope, list, document.onError)
            AddButton(R.string.editor_add_on_error) { scope.onAdd(AddTarget.Steps(list)) }
        }
    }
    VariablesCard(scope) { sheet = Sheet.Variables }

    CompositionLocalProvider(LocalSheetError provides sheetError, LocalSheetReshow provides sheetReshow) {
    when (val current = sheet) {
        is Sheet.Add -> {
            val target = current.target
            val sectionName = when {
                target is AddTarget.Steps && target.list.root == Root.ON_ERROR -> stringResource(R.string.editor_on_error)
                else -> stringResource(target.role.label)
            }
            AddSheet(target, sectionName, variant, onDismiss = { sheet = null }, onPick = { choice ->
                if (SmsRisk.needsAsking(context, choice.isSmsItem())) {
                    sheet = null
                    pendingSms = choice to target
                } else addChoice(choice, target)
            })
        }
        is Sheet.Edit -> ItemEditor(
            document, current.id, otherMacros,
            onApply = { change -> edit(after = { sheet = null }, change = change) },
            onDelete = { sheet = null; scope.onDelete(current.id) },
            onDismiss = { sheet = null },
        )
        Sheet.Variables -> VariablesSheet(
            initial = document.variables,
            uses = document::countVariableUses,
            computedNames = VariableRefs.computedNameUses(document),
            validate = { MacroValidator.validate(document.withVariables(it)) },
            onApply = { decls, renames -> edit(after = { sheet = null }) { it.withVariables(decls).renameVariableRefs(renames) } },
            onDismiss = { sheet = null },
        )
        Sheet.Meta -> MetaSheet(
            initialName = document.metadata.name,
            initialDescription = document.metadata.description.orEmpty(),
            currentId = document.metadata.id,
            idLocked = idLocked,
            idCustom = !followsName(document.metadata.id, document.metadata.name),
            previewId = { idFromName(it, existingIds, document.metadata.id) { newIdSuffix() } },
            onApply = { name, description ->
                edit(after = { sheet = null }) { it.rename(name, description, existingIds, idLocked) { newIdSuffix() } }
            },
            onDismiss = { sheet = null },
        )
        null -> Unit
    }
    }
}

/** What to tell the user when a block edit was not applied; null when nothing needs saying. */
internal fun rejectionText(reason: RejectReason): Int? = when (reason) {
    RejectReason.TextUnreadable -> R.string.editor_block_edit_unreadable
    RejectReason.EditNoLongerFits -> R.string.editor_block_edit_changed
    RejectReason.WouldNotReopen -> R.string.editor_block_edit_too_big
    RejectReason.CommentsDeclined -> null
}

internal fun newIdSuffix(): String = java.util.UUID.randomUUID().toString().substring(0, 8)

private fun AddChoice.isSmsItem(): Boolean = (this as? AddChoice.Item)?.definition?.id?.startsWith("sms.") == true

private fun AddChoice.hasSettings(): Boolean = when (this) {
    is AddChoice.Item -> definition.kind == Kind.ACTION || definition.parameters.isNotEmpty()
    is AddChoice.Control -> step != ControlStep.Stop
}

private fun AddChoice.titleText(resources: android.content.res.Resources): String = when (this) {
    is AddChoice.Item -> definition.title
    is AddChoice.Control -> resources.getString(when (step) {
        ControlStep.If -> R.string.control_if
        ControlStep.Repeat -> R.string.control_repeat
        ControlStep.Call -> R.string.control_call
        ControlStep.Stop -> R.string.control_stop
    })
}

/** Finds the item behind [id] and shows the matching settings sheet. */
@Composable
private fun ItemEditor(
    document: MacroDoc,
    id: ItemId,
    others: List<MacroRef>,
    onApply: ((MacroDoc) -> MacroDoc?) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (id) {
        is ItemId.TriggerAt -> document.triggers.getOrNull(id.index)?.let { trigger ->
            Registry.find(trigger.typeId, Kind.TRIGGER)?.let { definition ->
                DefinitionSheet(
                    definition, Role.When, id.path, trigger.parameters, null, availableRefs(document, null),
                    validate = { params, _ -> document.replaceTrigger(id.index, trigger.copy(parameters = params))?.let(MacroValidator::validate).orEmpty() },
                    onApply = { params, _ -> onApply(applyItemParams(id, params, null)) },
                    onDelete = onDelete, onDismiss = onDismiss,
                )
            }
        }
        is ItemId.ConditionAt -> document.conditions.getOrNull(id.index)?.let { condition ->
            Registry.find(condition.typeId, Kind.CONDITION)?.let { definition ->
                DefinitionSheet(
                    definition, Role.If, id.path, condition.parameters, null, availableRefs(document, null),
                    validate = { params, _ -> document.replaceCondition(id.index, condition.copy(parameters = params))?.let(MacroValidator::validate).orEmpty() },
                    onApply = { params, _ -> onApply(applyItemParams(id, params, null)) },
                    onDelete = onDelete, onDismiss = onDismiss,
                )
            }
        }
        is ItemId.StepAt -> {
            val ref = id.ref
            val refs = availableRefs(document, ref)
            fun validated(step: Step) = document.replaceStep(ref, step)?.let(MacroValidator::validate).orEmpty()
            when (val step = document.stepAt(ref)) {
                is Step.Action -> Registry.find(step.typeId, Kind.ACTION)?.let { definition ->
                    DefinitionSheet(
                        definition, Role.Do, id.path, step.parameters, step.options, refs,
                        validate = { params, options -> validated(step.copy(parameters = params, options = options ?: step.options)) },
                        onApply = { params, options -> onApply(applyItemParams(id, params, options)) },
                        onDelete = onDelete, onDismiss = onDismiss,
                    )
                }
                is Step.If -> IfSheet(step.cond, id.path, refs,
                    validate = { validated(step.copy(cond = it)) },
                    onApply = { cond -> onApply { d -> (d.stepAt(ref) as? Step.If)?.let { d.replaceStep(ref, it.copy(cond = cond)) } } },
                    onDelete = onDelete, onDismiss = onDismiss)
                is Step.Repeat -> RepeatSheet(step.times, step.whileCondition, id.path, refs,
                    validate = { times, cond -> validated(step.copy(times = times, whileCondition = cond)) },
                    onApply = { times, cond -> onApply { d -> (d.stepAt(ref) as? Step.Repeat)?.let { d.replaceStep(ref, it.copy(times = times, whileCondition = cond)) } } },
                    onDelete = onDelete, onDismiss = onDismiss)
                is Step.Call -> CallSheet(step.macro, step.args, id.path,
                    others.filter { it.id != document.metadata.id }, refs,
                    validate = { macro, args -> validated(step.copy(macro = macro, args = args)) },
                    onApply = { macro, args -> onApply { d -> (d.stepAt(ref) as? Step.Call)?.let { d.replaceStep(ref, it.copy(macro = macro, args = args)) } } },
                    onDelete = onDelete, onDismiss = onDismiss)
                else -> Unit
            }
        }
    }
}

@Composable
private fun NoticeCard(notice: Notice, onUndo: () -> Unit) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(notice.text, modifier = Modifier.weight(1f).padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onPrimaryContainer)
            if (notice.undo) TextButton(onClick = onUndo, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.editor_undo)) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MetaCard(scope: BlockScope, idLocked: Boolean, onOpen: () -> Unit) {
    val metadata = scope.document.metadata
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().bringIntoViewRequester(scope.requester("meta")),
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = stringResource(R.string.meta_edit), role = SemanticRole.Button, onClick = onOpen).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(metadata.name.ifBlank { stringResource(R.string.meta_name_empty) }, style = MaterialTheme.typography.titleMedium)
            metadata.description?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Text(
                stringResource(if (idLocked) R.string.meta_id_locked else R.string.meta_id_auto, metadata.id),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            IssueLines(scope.byOwner["meta"].orEmpty())
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VariablesCard(scope: BlockScope, onOpen: () -> Unit) {
    val count = scope.document.variables.size
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().bringIntoViewRequester(scope.requester("vars")),
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = stringResource(R.string.variables_edit), role = SemanticRole.Button, onClick = onOpen).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.editor_variables_count, count), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Icon(DalkakIcons.Chevron, contentDescription = null)
            }
            if (count == 0) Text(stringResource(R.string.variables_empty_short), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            IssueLines(scope.byOwner["vars"].orEmpty())
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoleSection(
    scope: BlockScope,
    key: String,
    role: Role,
    title: String,
    subtitle: String? = null,
    icon: ImageVector = role.icon,
    content: @Composable ColumnScope.() -> Unit,
) {
    val color = role.color(LocalDalkakColors.current)
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().bringIntoViewRequester(scope.requester(key)),
    ) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(Modifier.padding(start = 1.dp, top = 16.dp, bottom = 16.dp).width(4.dp).fillMaxHeight().background(color))
            Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 8.dp).weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(icon, contentDescription = null, tint = color)
                    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 8.dp))
                    if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 6.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IssueLines(scope.byOwner[key].orEmpty())
                content()
            }
        }
    }
}

@Composable
private fun EmptyHint(message: Int, addLabel: Int, onAdd: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(message), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = onAdd, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            colors = ButtonDefaults.buttonColors()) {
            Icon(DalkakIcons.Plus, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
            Text(stringResource(addLabel))
        }
    }
}

@Composable
private fun AddButton(label: Int, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) {
        Icon(DalkakIcons.Plus, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
        Text(stringResource(label))
    }
}

@Composable
private fun StepListBlock(scope: BlockScope, list: StepList, steps: List<Step>) {
    steps.forEachIndexed { index, step ->
        val ref = StepRef(list, index)
        StepRow(scope, ref, step, index + 1, canUp = index > 0, canDown = index < steps.lastIndex)
        when (step) {
            is Step.If -> {
                Nested(stringResource(R.string.editor_then)) {
                    val inner = list.inside(index, Branch.THEN)
                    StepListBlock(scope, inner, step.thenSteps)
                    AddButton(R.string.editor_add_inner) { scope.onAdd(AddTarget.Steps(inner)) }
                }
                Nested(stringResource(R.string.editor_else)) {
                    val inner = list.inside(index, Branch.ELSE)
                    StepListBlock(scope, inner, step.elseSteps)
                    AddButton(R.string.editor_add_inner) { scope.onAdd(AddTarget.Steps(inner)) }
                }
            }
            is Step.Repeat -> Nested(null) {
                val inner = list.inside(index, Branch.BODY)
                StepListBlock(scope, inner, step.steps)
                AddButton(R.string.editor_add_inner) { scope.onAdd(AddTarget.Steps(inner)) }
            }
            else -> Unit
        }
    }
}

@Composable
private fun Nested(label: String?, content: @Composable ColumnScope.() -> Unit) {
    val line = MaterialTheme.colorScheme.outlineVariant
    Row(Modifier.fillMaxWidth().padding(start = 12.dp).height(IntrinsicSize.Min)) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(line))
        Column(Modifier.padding(start = 10.dp).weight(1f)) {
            if (label != null) Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp))
            content()
        }
    }
}

@Composable
private fun StepRow(scope: BlockScope, ref: StepRef, step: Step, number: Int, canUp: Boolean, canDown: Boolean) {
    val context = LocalContext.current
    val definition = (step as? Step.Action)?.let { Registry.find(it.typeId, Kind.ACTION) }
    val known = step !is Step.Action || definition != null
    val detail = (step as? Step.Action)?.options?.let { optionsSummary(context, it) }
    ItemRow(
        scope, ItemId.StepAt(ref), number, describeStep(context, step), detail,
        notRunning = definition?.notRunningText(),
        openable = known && step !is Step.Stop,
        actions = listOf(
            RowAction(R.string.editor_move_up, canUp) { scope.onMove(ref, -1) },
            RowAction(R.string.editor_move_down, canDown) { scope.onMove(ref, 1) },
            RowAction(R.string.editor_delete) { scope.onDelete(ItemId.StepAt(ref)) },
        ),
    )
}

private fun optionsSummary(context: android.content.Context, options: app.dalkak.engine.model.StepOptions): String? = listOfNotNull(
    options.retry?.let { context.getString(R.string.editor_retry_count, it.max) },
    options.timeout?.let { context.getString(R.string.detail_timeout, it) },
    options.saveAs?.let { context.getString(R.string.detail_save_as, it) },
    if (options.continueOnError) context.getString(R.string.detail_continue_on_error) else null,
).takeIf { it.isNotEmpty() }?.joinToString(" · ")

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ItemRow(
    scope: BlockScope,
    id: ItemId,
    number: Int?,
    sentence: String,
    detail: String?,
    notRunning: Int?,
    openable: Boolean,
    actions: List<RowAction>,
) {
    var menu by remember { mutableStateOf(false) }
    val issues = scope.byOwner[id.path].orEmpty()
    val menuLabel = stringResource(R.string.item_menu, sentence)
    Row(Modifier.fillMaxWidth().bringIntoViewRequester(scope.requester(id.path)), verticalAlignment = Alignment.Top) {
        Row(
            Modifier.weight(1f).heightIn(min = 48.dp)
                .clickable(enabled = openable, onClickLabel = stringResource(R.string.item_edit)) { scope.onOpen(id) }
                .padding(vertical = 10.dp),
        ) {
            if (number != null) Text("$number", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(24.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(sentence, style = MaterialTheme.typography.bodyLarge)
                if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (notRunning != null) NotRunningNote(notRunning)
                IssueLines(issues)
            }
        }
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.semantics { contentDescription = menuLabel }) {
                Text("⋮", style = MaterialTheme.typography.titleMedium)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                actions.forEach { action ->
                    DropdownMenuItem(text = { Text(stringResource(action.label)) }, enabled = action.enabled,
                        onClick = { menu = false; action.onClick() })
                }
            }
        }
    }
}
