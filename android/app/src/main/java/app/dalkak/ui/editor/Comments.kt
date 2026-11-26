package app.dalkak.ui.editor

import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult

/**
 * True when rewriting [text] in canonical form may drop a YAML comment. Rather than guess where
 * comments are, count `#`: if the text has any and the canonical rewrite has fewer, something
 * that was a comment is gone. A `#` inside quotes survives the rewrite, so it does not count.
 * It can warn when nothing is lost (never the other way round).
 */
fun commentsMayBeLost(text: String): Boolean {
    val before = text.count { it == '#' }
    if (before == 0) return false
    val parsed = MacroParser().parse(text) as? ParseResult.Success ?: return true
    val rewritten = try { MacroWriter().write(parsed.document) } catch (_: IllegalArgumentException) { return true }
    return rewritten.count { it == '#' } < before
}
