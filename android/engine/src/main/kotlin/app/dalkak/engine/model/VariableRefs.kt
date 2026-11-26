package app.dalkak.engine.model

import app.dalkak.engine.expr.Expressions
import app.dalkak.engine.expr.Templates

/**
 * Where a macro uses its variables, read with the engine's own template parser and expression
 * tokenizer so the reference syntax lives in one place. Variable defaults are plain values, not
 * templates, and quoted text in a condition is a string, so neither is read or changed.
 *
 * A template or condition is read by tokens, not by grammar: one that tokenizes is renamed even
 * when it is not a valid expression (`{{vars.old}} ==` is renamed). Only text that does not
 * tokenize at all (an unclosed `{{` or quote) is left as written. A `name` of `var.set` /
 * `var.equals` that is itself a template (`{{vars.target}}`) has its references renamed, but the
 * variable it names at run time is not known here; [computedNameUses] counts those places.
 */
object VariableRefs {
    /** Renames variables everywhere they are used. All renames apply at once, so two names can swap. */
    fun rename(doc: MacroDoc, renames: Map<String, String>): MacroDoc {
        val changes = renames.filter { it.key != it.value }
        if (changes.isEmpty()) return doc
        return Walker(
            reference = { name ->
                val old = variableOf(name)
                val new = old?.let(changes::get)
                if (new == null) null else "vars.$new" + name.removePrefix("vars.$old")
            },
            plainName = { changes[it] },
        ).rewrite(doc)
    }

    /** How many places use [name]: references in templates and conditions, plus plain var.set / var.equals names. */
    fun countUses(doc: MacroDoc, name: String): Int {
        var count = 0
        Walker(
            reference = { if (variableOf(it) == name) count++; null },
            plainName = { if (it == name) count++; null },
        ).rewrite(doc)
        return count
    }

    /**
     * How many `var.set` actions and `var.equals` conditions give `name` as a template (it has
     * `{{`). The variable they use is only known at run time, so a rename or delete cannot follow it.
     */
    fun computedNameUses(doc: MacroDoc): Int {
        fun computed(typeId: String, wanted: String, params: Map<String, Any?>) =
            typeId == wanted && (params["name"] as? String)?.contains("{{") == true
        fun steps(list: List<Step>): Int = list.sumOf { step ->
            when (step) {
                is Step.Action -> if (computed(step.typeId, "var.set", step.parameters)) 1 else 0
                is Step.If -> steps(step.thenSteps) + steps(step.elseSteps)
                is Step.Repeat -> steps(step.steps)
                else -> 0
            }
        }
        return doc.conditions.count { computed(it.typeId, "var.equals", it.parameters) } + steps(doc.steps) + steps(doc.onError)
    }

    private fun variableOf(reference: String): String? =
        reference.takeIf { it.startsWith("vars.") }?.substringAfter('.')?.substringBefore('.')

    private class Walker(val reference: (String) -> String?, val plainName: (String) -> String?) {
        fun template(text: String): String = try {
            Templates.mapReferences(text, reference)
        } catch (_: IllegalArgumentException) {
            text
        }

        fun expression(text: String): String = try {
            Expressions.mapReferences(text, reference)
        } catch (_: IllegalArgumentException) {
            text
        }

        fun value(v: Any?): Any? = when (v) {
            is String -> template(v)
            is Map<*, *> -> v.entries.associate { it.key.toString() to value(it.value) }
            is List<*> -> v.map(::value)
            else -> v
        }

        /** `name` of var.set / var.equals is a variable's own name, or a template when it has `{{`. */
        fun params(params: Map<String, Any?>, nameKey: Boolean, exprKey: Boolean = false): Map<String, Any?> =
            params.mapValues { (key, v) ->
                when {
                    v !is String -> value(v)
                    nameKey && key == "name" && "{{" !in v -> plainName(v) ?: v
                    exprKey && key == "cond" -> expression(v)
                    else -> template(v)
                }
            }

        fun steps(list: List<Step>): List<Step> = list.map { step ->
            when (step) {
                is Step.Action -> step.copy(parameters = params(step.parameters, nameKey = step.typeId == "var.set"))
                is Step.If -> step.copy(cond = expression(step.cond), thenSteps = steps(step.thenSteps), elseSteps = steps(step.elseSteps))
                is Step.Repeat -> step.copy(whileCondition = step.whileCondition?.let(::expression), steps = steps(step.steps))
                is Step.Call -> step.copy(args = params(step.args, nameKey = false))
                is Step.Stop -> step
            }
        }

        fun rewrite(doc: MacroDoc): MacroDoc = doc.copy(
            triggers = doc.triggers.map { it.copy(parameters = params(it.parameters, nameKey = false)) },
            conditions = doc.conditions.map {
                it.copy(parameters = params(it.parameters, nameKey = it.typeId == "var.equals", exprKey = it.typeId == "expr"))
            },
            steps = steps(doc.steps),
            onError = steps(doc.onError),
        )
    }
}
