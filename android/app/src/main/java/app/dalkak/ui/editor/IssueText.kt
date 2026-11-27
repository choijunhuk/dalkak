package app.dalkak.ui.editor

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import app.dalkak.R

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.registry.Definition
import app.dalkak.engine.registry.ParameterSpec
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.model.MAX_REPEAT
import app.dalkak.engine.model.MAX_RETRIES
import app.dalkak.engine.validate.IssueCode
import app.dalkak.engine.validate.ValidationIssue

private val ITEM = Regex("^(when|if|do|on_error)\\[([0-9]+)\\]((?:\\.(?:then|else|do)\\[[0-9]+\\])*)$")
private val BRANCH = Regex("\\.(then|else|do)\\[([0-9]+)\\]")

/** The registry definition of the item at [itemPath] (`when[0]`, `do[1].then[0]`), or null. */
fun MacroDoc.definitionAt(itemPath: String): Definition? {
    val match = ITEM.matchEntire(itemPath) ?: return null
    val index = match.groupValues[2].toInt()
    return when (match.groupValues[1]) {
        "when" -> triggers.getOrNull(index)?.let { Registry.find(it.typeId, Kind.TRIGGER) }
        "if" -> conditions.getOrNull(index)?.let { Registry.find(it.typeId, Kind.CONDITION) }
        else -> {
            val trail = BRANCH.findAll(match.groupValues[3]).map {
                it.groupValues[2].toInt() to when (it.groupValues[1]) { "then" -> Branch.THEN; "else" -> Branch.ELSE; else -> Branch.BODY }
            }.toList()
            val root = if (match.groupValues[1] == "do") Root.DO else Root.ON_ERROR
            (stepAt(StepRef(StepList(root, trail), index)) as? Step.Action)?.let { Registry.find(it.typeId, Kind.ACTION) }
        }
    }
}

/** A string resource that is itself an argument of another message (a type's Korean name). */
data class ResArg(@param:StringRes val id: Int)

/** A block-tab message: a string resource and its arguments (plain values or [ResArg]). */
data class BlockText(@param:StringRes val id: Int, val args: List<Any> = emptyList())

/** Turns a [BlockText] into text. Used by the block tab; the code tab shows the engine's own message. */
@Composable
fun rememberBlockText(): (BlockText) -> String {
    val resources = LocalResources.current
    return { text ->
        resources.getString(text.id, *text.args.map { if (it is ResArg) resources.getString(it.id) else it }.toTypedArray())
    }
}

private fun typeName(type: String): ResArg? = when (type.lowercase()) {
    "string" -> R.string.type_string
    "integer" -> R.string.type_integer
    "number" -> R.string.type_number
    "boolean" -> R.string.type_boolean
    "map" -> R.string.type_map
    "list" -> R.string.type_list
    "duration" -> R.string.type_duration
    "any" -> R.string.type_any
    else -> null
}?.let(::ResArg)

private fun variableNameOf(path: String): String = path.removePrefix("vars.").substringBefore('.')

/**
 * The block tab's wording for [issue], chosen by the issue's code and path, never by reading the
 * engine's message. Null for a code the block tab has no wording for; the engine message is then
 * shown as it is. Terms follow DESIGN.md 2: 언제 / 조건 / 실행 / 실패 시.
 */
fun blockIssueText(issue: ValidationIssue, definition: Definition?): BlockText? {
    val owner = ownerKey(issue.path)
    val field = fieldOf(owner, issue.path)
    val spec = definition?.parameters?.firstOrNull { it.name == field }
    fun typed(id: Int, type: String?) = type?.let(::typeName)?.let { BlockText(id, listOf(it)) }
    return when (issue.code) {
        IssueCode.WHEN_EMPTY -> BlockText(R.string.block_issue_when_empty)
        IssueCode.DO_EMPTY -> BlockText(R.string.block_issue_do_empty)
        IssueCode.NAME_EMPTY -> BlockText(R.string.block_issue_name_empty)
        IssueCode.VERSION_EMPTY -> BlockText(R.string.block_issue_version_empty)
        IssueCode.ID_INVALID -> BlockText(R.string.block_issue_id_invalid)
        IssueCode.ID_TOO_LONG -> BlockText(R.string.block_issue_id_too_long)
        IssueCode.FORMAT_VERSION -> BlockText(R.string.block_issue_format_version)
        IssueCode.REPEAT_COUNT_OR_WHILE -> BlockText(R.string.block_issue_repeat_either)
        IssueCode.REPEAT_TIMES_RANGE -> BlockText(R.string.block_issue_repeat_range, listOf(MAX_REPEAT))
        IssueCode.VARIABLE_DUPLICATE -> BlockText(R.string.block_issue_variable_duplicate, listOf(variableNameOf(issue.path)))
        IssueCode.VARIABLE_NAME_INVALID -> BlockText(R.string.block_issue_variable_name)
        IssueCode.VARIABLE_TYPE_UNSUPPORTED -> BlockText(R.string.block_issue_variable_type, listOf(issue.detail.orEmpty()))
        IssueCode.VARIABLE_DEFAULT_MISMATCH -> typed(R.string.block_issue_variable_default, issue.detail)
        IssueCode.VAR_SET_VALUE_MISMATCH -> typed(R.string.block_issue_variable_value, issue.detail)
        IssueCode.VARIABLE_SECRET_NOT_STRING -> BlockText(R.string.block_issue_variable_secret)
        IssueCode.RETRY_MAX_RANGE -> BlockText(R.string.block_issue_retry_max, listOf(MAX_RETRIES))
        IssueCode.RETRY_BACKOFF_RANGE -> BlockText(R.string.block_issue_retry_backoff)
        IssueCode.WHEN_OFFLINE_UNSUPPORTED -> BlockText(R.string.block_issue_when_offline)
        IssueCode.QUEUED_SAVE_AS -> BlockText(R.string.block_issue_queued_save_as)
        IssueCode.SAVE_AS_CLASH -> BlockText(R.string.block_issue_save_as_clash, listOf(issue.detail.orEmpty()))
        IssueCode.SAVE_AS_INVALID -> BlockText(R.string.block_issue_save_as_invalid)
        IssueCode.CREDENTIAL_UNPROTECTED -> BlockText(R.string.block_issue_credential)
        IssueCode.DURATION_INVALID -> BlockText(R.string.block_issue_duration)
        IssueCode.EXPRESSION_INVALID -> BlockText(R.string.block_issue_expression)
        IssueCode.TEMPLATE_INVALID -> BlockText(R.string.block_issue_template)
        IssueCode.REF_UNDEFINED_SAVE_AS -> BlockText(R.string.block_issue_ref_undefined, listOf(issue.detail.orEmpty()))
        IssueCode.REF_UNKNOWN_FIELD -> BlockText(R.string.block_issue_ref_field, listOf(issue.detail.orEmpty()))
        IssueCode.REF_FIELD_NEEDED -> BlockText(R.string.block_issue_ref_needs_field, listOf(issue.detail.orEmpty()))
        IssueCode.UNKNOWN_ITEM_TYPE -> BlockText(R.string.block_issue_unknown_item, listOf(issue.detail.orEmpty()))
        IssueCode.PARAM_REQUIRED -> spec?.let { BlockText(R.string.block_issue_required, listOf(it.description)) }
        IssueCode.PARAM_TYPE -> spec?.let { s -> typeName(issue.detail.orEmpty())?.let { BlockText(R.string.block_issue_param_type, listOf(s.description, it)) } }
        IssueCode.PARAM_ELEMENTS -> spec?.let { BlockText(R.string.block_issue_param_elements, listOf(it.description)) }
        IssueCode.PARAM_CONSTRAINT -> spec?.let { constraintText(it) }
        IssueCode.PARAM_UNKNOWN -> BlockText(R.string.block_issue_param_unknown, listOf(field.orEmpty()))
        else -> null
    }
}

private fun constraintText(spec: ParameterSpec): BlockText? {
    val label = spec.description
    return when {
        spec.allowedValues != null || spec.token -> BlockText(R.string.block_issue_pick, listOf(label))
        spec.minimum != null && spec.maximum != null -> BlockText(R.string.block_issue_range, listOf(label, spec.minimum!!, spec.maximum!!))
        spec.minimum != null -> BlockText(R.string.block_issue_min, listOf(label, spec.minimum!!))
        spec.maximum != null -> BlockText(R.string.block_issue_max, listOf(label, spec.maximum!!))
        spec.positiveDuration -> BlockText(R.string.block_issue_positive_duration, listOf(label))
        spec.clockTime -> BlockText(R.string.block_issue_clock, listOf(label))
        else -> null
    }
}

/** [this] for the block tab: the engine's message is replaced when the block tab has its own wording. */
fun ValidationIssue.forBlocks(definition: Definition?, text: (BlockText) -> String): ValidationIssue =
    blockIssueText(this, definition)?.let { copy(message = text(it)) } ?: this

fun List<ValidationIssue>.forBlocks(doc: MacroDoc, text: (BlockText) -> String): List<ValidationIssue> = map { issue ->
    issue.forBlocks(doc.definitionAt(ownerKey(issue.path)), text)
}
