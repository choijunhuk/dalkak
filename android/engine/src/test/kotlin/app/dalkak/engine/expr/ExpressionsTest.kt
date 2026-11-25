package app.dalkak.engine.expr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ExpressionsTest {
    @Test
    fun triggerDataCannotBecomeExpressionSyntax() {
        val expression = Expressions.parse("{{trigger.text}} == \"ok\"")
        assertEquals(listOf("trigger.text"), expression.references)
        assertFalse(expression.evaluate { "ok\" or (true) or \"" })
        assertTrue(expression.evaluate { "ok" })
    }

    @Test
    fun templateValuesAreEmittedOnce() {
        val resolved = Templates.render("Before {{trigger.text}} after") {
            if (it == "trigger.text") "{{vars.token}}" else "secret"
        }
        assertEquals("Before {{vars.token}} after", resolved)
        assertEquals(listOf("trigger.text"), Templates.references("Before {{trigger.text}} after"))
    }

    @Test
    fun exactReferenceRetainsTypeAndNestedValuesResolve() {
        val input = mapOf("status" to "{{res.status}}", "header" to "Bearer {{vars.token}}", "list" to listOf("{{trigger.count}}"))
        val output = Templates.resolve(input) { reference ->
            when (reference) {
                "res.status" -> 400
                "trigger.count" -> 2L
                "vars.token" -> "abc"
                else -> null
            }
        } as Map<*, *>
        assertEquals(400, output["status"])
        assertEquals("Bearer abc", output["header"])
        assertEquals(listOf(2L), output["list"])
    }

    @Test
    fun expressionPrecedenceAndOperators() {
        assertTrue(Expressions.parse("not false and (2 >= 1 or false)").evaluate { null })
        assertTrue(Expressions.parse("{{res.status}} >= 400").evaluate { 400L })
        assertTrue(Expressions.parse("\"deposit received\" contains \"deposit\"").evaluate { null })
        assertTrue(Expressions.parse("1 == 1.0").evaluate { null })
        assertTrue(Expressions.parse("2 > 1 and 2 <= 2 and 2 != 1").evaluate { null })
        assertFalse(Expressions.parse("2 < 1 or false and true").evaluate { null })
        assertFalse(Expressions.parse("not 2 >= 1").evaluate { null })
    }

    @Test
    fun invalidExpressionAndTemplateFailClearly() {
        assertFailsWith<IllegalArgumentException> { Expressions.parse("{{trigger.text}} ==") }
        assertFailsWith<IllegalArgumentException> { Expressions.parse("{{trigger.text}} == \"ok\" or (true") }
        assertFailsWith<IllegalArgumentException> { Templates.render("{{trigger.text") { null } }
        assertFailsWith<IllegalArgumentException> { Templates.references("{{bad-reference}}") }
    }

    @Test
    fun plainClosingBracesRemainLiteralInJson() {
        val json = """{"outer":{"value":"{{trigger.value}}"}}"""
        assertEquals("""{"outer":{"value":"ready"}}""", Templates.render(json) { "ready" })
    }
}
