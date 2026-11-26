package app.dalkak.ui.editor

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.VariableRefs
import app.dalkak.engine.model.VarDecl

// The engine owns the reference syntax (templates, conditions, plain var.set / var.equals names);
// these just call it.

/** Renames variables everywhere they are used. All renames apply at once, so two names can swap. */
fun MacroDoc.renameVariableRefs(renames: Map<String, String>): MacroDoc = VariableRefs.rename(this, renames)

/** How many places use the variable [name]. */
fun MacroDoc.countVariableUses(name: String): Int = VariableRefs.countUses(this, name)

/** Old name to new name for the variables whose name was edited. [drafts] pairs each draft's original index (or null if new) with its name now. */
fun variableRenames(initial: List<VarDecl>, drafts: List<Pair<Int?, String>>): Map<String, String> =
    drafts.mapNotNull { (index, name) ->
        val old = index?.let { initial.getOrNull(it)?.name }
        if (old != null && old != name.trim()) old to name.trim() else null
    }.toMap()

/** Names that appear on more than one row. */
fun duplicateNames(names: List<String>): Set<String> =
    names.map { it.trim() }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount().filter { it.value > 1 }.keys
