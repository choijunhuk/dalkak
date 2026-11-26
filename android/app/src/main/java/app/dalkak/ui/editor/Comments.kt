package app.dalkak.ui.editor

/**
 * True when [text] has a YAML comment: a `#` at the start of a line or after a space or tab, outside
 * quoted text. Block editing rewrites the file in canonical form, which drops comments.
 * A `#` inside a `|` block scalar also counts, so the warning can appear once too often, never too rarely.
 */
fun hasYamlComments(text: String): Boolean {
    var single = false
    var double = false
    var index = 0
    while (index < text.length) {
        val c = text[index]
        when {
            double -> if (c == '\\') index++ else if (c == '"') double = false
            single -> if (c == '\'') { if (text.getOrNull(index + 1) == '\'') index++ else single = false }
            c == '"' && startsValue(text, index) -> double = true
            c == '\'' && startsValue(text, index) -> single = true
            c == '#' && (index == 0 || text[index - 1] == ' ' || text[index - 1] == '\t' || text[index - 1] == '\n') -> return true
        }
        index++
    }
    return false
}

// A quote opens a quoted scalar only where a value can begin; an apostrophe inside plain text does not.
private fun startsValue(text: String, index: Int): Boolean {
    var before = index - 1
    while (before >= 0 && (text[before] == ' ' || text[before] == '\t')) before--
    return before < 0 || text[before] in ":-,[{\n?"
}
