package app.dalkak.ui.editor

import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult

/**
 * True when rewriting [text] in canonical form may drop a YAML comment. The block editor always
 * writes the canonical form, which has no comments. So: a text with no `#` cannot lose one; a text
 * that already equals its own canonical form keeps every `#` it has (they are all inside values);
 * any other text with a `#` may lose one. Counting `#` before and after is not enough, because a
 * value can be written with an escape (`"\x23"`) or through an alias and still read back as `#`.
 * It can warn when nothing is lost (a `#` inside a value in a text that is not canonical), but it
 * never stays silent when a comment would go.
 */
fun commentsMayBeLost(text: String): Boolean {
    if ('#' !in text) return false
    val parsed = MacroParser().parse(text) as? ParseResult.Success ?: return true
    val canonical = try { MacroWriter().write(parsed.document) } catch (_: IllegalArgumentException) { return true }
    return canonical != text
}
