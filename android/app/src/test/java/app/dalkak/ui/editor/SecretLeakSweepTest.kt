package app.dalkak.ui.editor

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.ValidationIssue
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A secret variable's default must not appear on any screen, in any message or path, for every
 * variable type and every shape of default, declared well or badly (the code tab accepts anything).
 * `MacroWriter.write` is left out on purpose: the saved YAML is the storage format and holds the value.
 * The text box of the sheet holds the draft so it can be edited; what it shows and announces is checked.
 */
class SecretLeakSweepTest {
    private val marker = "DEMO_ONLY_9731"

    private val types = (ParameterType.entries.map { it.name.lowercase() } + VARIABLE_TYPES + listOf("String", "no_such_type")).distinct()

    private val shapes = mapOf(
        "scalar" to marker,
        "quoted" to "\"$marker\"",
        "list" to "[a, $marker]",
        "map value" to "{k: $marker}",
        "map key" to "{$marker: 1}",
        "duplicate key" to "{$marker: 1, $marker: 2}",
        "nested duplicate key" to "[{k: {$marker: 1, $marker: 2}}]",
        "bad number under key" to "{$marker: 99999999999999999999}",
        "tagged" to "!!binary $marker",
        "tagged map key" to "{!!set $marker: 1}",
        "undefined alias" to "*$marker",
        "undefined alias in list" to "[*$marker]",
        "undefined alias in map" to "{k: *$marker}",
        "unknown tag handle" to "!$marker!item x",
        "unknown escape" to "\"$marker\\q\"",
        "number" to "123456",
        "boolean" to "true",
    )

    private fun text(type: String, default: String, secretFirst: Boolean): String {
        val body = if (secretFirst) "{secret: true, default: $default, type: $type}" else "{type: $type, default: $default, secret: true}"
        return "dalkak: 1\nid: sample\nname: S\nversion: 1.0.0\nvars:\n  demo: $body\nwhen: [{manual: {}}]\ndo:\n  - log: {message: hi}\n"
    }

    private fun shownFor(issue: ValidationIssue, doc: MacroDoc?): List<String> = listOfNotNull(
        issue.message, issue.path, issue.detail,
        blockIssueText(issue, doc?.definitionAt(ownerKey(issue.path)))?.let { VisibleText.of(it) },
    )

    @Test
    fun noScreenTextCarriesASecretDefault() {
        var combinations = 0
        var parsedOk = 0
        for (type in types) for ((shape, default) in shapes) for (secretFirst in listOf(true, false)) {
            val label = "$type / $shape / secretFirst=$secretFirst"
            val source = text(type, default, secretFirst)
            val seen = mutableListOf<String>()
            when (val parsed = MacroParser().parse(source)) {
                is ParseResult.Failure -> parsed.errors.forEach { seen += listOf(it.message, it.path) }
                is ParseResult.Success -> {
                    parsedOk++
                    val doc = parsed.document
                    MacroValidator.validate(doc).forEach { seen += shownFor(it, doc) }
                    // the variable card: its count line and its issue lines
                    seen += VisibleText.of(app.dalkak.R.string.editor_variables_count, doc.variables.size)
                    // the sheet's form model: what a box shows and what a screen reader announces
                    val drafts = draftsFor(doc.variables)
                    drafts.forEach { draft ->
                        val form = defaultFormOf(draft.type, draft.secret, draft.defaultText)
                        assertEquals(label, DefaultInput.MaskedText, form.input)
                        seen += listOf(form.shown, form.announced)
                        (draft.parsedDefault() as? FieldValue.Invalid)?.let { seen += VisibleText.of(it.message) }
                    }
                    // opened and closed without a change: the declaration is the same, still secret, and nothing needs asking
                    val after = declsAfterOpening(doc.variables)
                    assertEquals(label, doc.variables.map { listOf(it.name, it.type, it.default, it.secret) },
                        after.map { listOf(it.name, it.type, it.default, it.secret) })
                    val reopened = doc.withVariables(after)
                    MacroValidator.validate(reopened).forEach { seen += shownFor(it, reopened) }
                    assertTrue(label, drafts.none { it.parsedDefault() is FieldValue.Invalid })
                }
            }
            MacroValidator.validate(source).forEach { seen += shownFor(it, null) }
            assertTrue("$label: $seen", seen.none { marker in it })
            combinations++
        }
        assertEquals(types.size * shapes.size * 2, combinations)
        assertTrue("some combinations must parse, or the sheet half is not exercised", parsedOk > 20)
        println("secret sweep: $combinations combinations, $parsedOk parsed and checked through the sheet")
    }
}
