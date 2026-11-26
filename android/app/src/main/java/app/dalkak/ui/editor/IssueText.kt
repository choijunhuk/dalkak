package app.dalkak.ui.editor

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.registry.Definition
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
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

/**
 * Message with the parameter's Korean form name in place of its internal name. The block tab shows
 * this; the code tab keeps the internal name because that is what the YAML uses.
 */
fun blockIssueMessage(message: String, internalName: String, label: String): String = when {
    message == "필수 파라미터가 없습니다: $internalName" -> "필수 입력이 비어 있어요: $label"
    message.startsWith(internalName) && message.getOrNull(internalName.length) in setOf('의', '은') ->
        label + message.substring(internalName.length)
    else -> message
}

/** [issue] for the block tab: the parameter name in its message becomes the form's name. */
fun ValidationIssue.forBlocks(itemPath: String, definition: Definition?): ValidationIssue {
    val field = fieldOf(itemPath, path) ?: return this
    val spec = definition?.parameters?.firstOrNull { it.name == field } ?: return this
    return copy(message = blockIssueMessage(message, field, spec.description))
}

fun List<ValidationIssue>.forBlocks(doc: MacroDoc): List<ValidationIssue> = map { issue ->
    val owner = ownerKey(issue.path)
    issue.forBlocks(owner, doc.definitionAt(owner))
}
