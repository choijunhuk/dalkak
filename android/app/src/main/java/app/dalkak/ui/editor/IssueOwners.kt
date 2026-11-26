package app.dalkak.ui.editor

import app.dalkak.engine.validate.ValidationIssue

private val ITEM_PATH = Regex("^(?:when|if|do|on_error)\\[[0-9]+\\](?:\\.(?:then|else|do)\\[[0-9]+\\])*")
private val SECTION_PATHS = setOf("when", "if", "do", "on_error")

/** Key of the block an issue belongs to: an item path, `vars`, a section name, or `meta`. */
fun ownerKey(path: String): String {
    ITEM_PATH.find(path)?.let { return it.value }
    return when {
        path == "vars" || path.startsWith("vars.") || path.startsWith("vars[") -> "vars"
        path in SECTION_PATHS -> path
        else -> "meta"
    }
}

fun List<ValidationIssue>.byOwner(): Map<String, List<ValidationIssue>> = groupBy { ownerKey(it.path) }

/** First segment after the item path: `do[0].headers.Authorization` gives `headers`. */
fun fieldOf(itemPath: String, issuePath: String): String? =
    issuePath.removePrefix(itemPath).takeIf { it.startsWith(".") }?.drop(1)?.split('.', '[')?.firstOrNull()?.takeIf { it.isNotEmpty() }
