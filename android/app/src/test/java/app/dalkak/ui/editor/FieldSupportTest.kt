package app.dalkak.ui.editor

import app.dalkak.R
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.VarDecl
import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldSupportTest {
    @Test
    fun numbersAndReferencesParseAndBadTextIsReported() {
        assertEquals(FieldValue.Unset, parseField(ParameterType.INTEGER, "  "))
        assertEquals(FieldValue.Value(5L), parseField(ParameterType.INTEGER, " 5 "))
        assertEquals(FieldValue.Value("{{vars.n}}"), parseField(ParameterType.INTEGER, "{{vars.n}}"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_integer), parseField(ParameterType.INTEGER, "12a"))
        assertEquals(FieldValue.Value(2.5), parseField(ParameterType.NUMBER, "2.5"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_number), parseField(ParameterType.NUMBER, "NaN"))
        assertEquals(FieldValue.Value("15s"), parseField(ParameterType.DURATION, "15s"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_duration), parseField(ParameterType.DURATION, "15"))
        assertEquals(FieldValue.Value(" keep "), parseField(ParameterType.STRING, " keep "))
    }

    @Test
    fun yamlFragmentsKeepTheirTypes() {
        assertEquals(FieldValue.Value(mapOf("a" to 1L)), parseField(ParameterType.MAP, "{a: 1}"))
        assertEquals(FieldValue.Value(listOf("x", "y")), parseField(ParameterType.LIST, "[x, y]"))
        assertEquals(FieldValue.Value(true), parseField(ParameterType.ANY, "true"))
        assertEquals(FieldValue.Value("hello world"), parseField(ParameterType.ANY, "hello world"))
        assertEquals(FieldValue.Value("{{vars.x}}"), parseField(ParameterType.ANY, "{{vars.x}}"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_yaml), parseField(ParameterType.ANY, "{a: 1"))
    }

    @Test
    fun fragmentTextReadsBackAsTheSameValue() {
        listOf<Any?>("plain", "true", "5", " padded", "a: b", "{{vars.x}}", 5L, true, listOf(1L, "x"), mapOf("k" to "v", "n" to mapOf("z" to null))).forEach { value ->
            val parsed = parseFragment(fragmentText(value))
            assertEquals("for $value", FieldValue.Value(value), parsed)
        }
        assertEquals("plain", fragmentText("plain"))
        assertEquals("\"true\"", fragmentText("true"))
        assertEquals("", fragmentText(null))
        assertEquals("5", plainText(5.0))
        assertEquals("2.5", plainText(2.5))
    }

    @Test
    fun durationsSplitIntoAmountAndUnit() {
        assertEquals(DurationParts("15", "s"), splitDuration("15s"))
        assertEquals(DurationParts("500", "ms"), splitDuration("500ms"))
        assertNull(splitDuration("{{vars.d}}"))
        assertNull(splitDuration("15"))
    }

    @Test
    fun variableDefaultsFollowTheirType() {
        assertEquals(FieldValue.Unset, parseVariableDefault("string", ""))
        assertEquals(FieldValue.Value("x"), parseVariableDefault("string", "x"))
        assertEquals(FieldValue.Value(3L), parseVariableDefault("integer", "3"))
        assertEquals(FieldValue.Value(true), parseVariableDefault("boolean", "true"))
        assertEquals(FieldValue.Value(listOf(1L)), parseVariableDefault("list", "[1]"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_integer), parseVariableDefault("integer", "x"))
    }

    @Test
    fun referencesListVariablesEarlierResultsAndBuiltIns() {
        val doc = MacroDoc(
            MacroMetadata("sample", "Sample", "1.0.0"),
            variables = listOf(VarDecl("token", "string", null, secret = true), VarDecl("count", "integer")),
            steps = listOf(
                Step.Action("http.request", mapOf("url" to "https://x"), StepOptions(saveAs = "res")),
                Step.If("{{res.status}} == 200", listOf(Step.Action("log", mapOf("message" to "m"), StepOptions(saveAs = "inner")))),
                Step.Action("log", mapOf("message" to "later"), StepOptions(saveAs = "after")),
            ),
            onError = listOf(Step.Action("log", mapOf("message" to "e"), StepOptions(saveAs = "err"))),
        )
        val atLast = availableRefs(doc, StepRef(StepList(Root.DO), 2)).map { it.template }
        assertTrue("{{vars.token}}" in atLast)
        assertTrue("{{res.status}}" in atLast && "{{res.body}}" in atLast)
        assertTrue("{{inner.message}}" in atLast)
        assertFalse("{{after.message}}" in atLast)
        assertTrue("{{macro.name}}" in atLast)
        assertFalse("{{error.message}}" in atLast)
        assertTrue(availableRefs(doc, StepRef(StepList(Root.DO), 2)).first { it.label == "token" }.secret)

        val first = availableRefs(doc, StepRef(StepList(Root.DO), 0)).map { it.template }
        assertFalse("{{res.status}}" in first)

        val inError = availableRefs(doc, StepRef(StepList(Root.ON_ERROR), 0)).map { it.template }
        assertTrue("{{error.message}}" in inError)
        assertFalse("{{res.status}}" in inError)

        val forTrigger = availableRefs(doc, null).map { it.template }
        assertTrue("{{vars.count}}" in forTrigger)
        assertFalse("{{res.status}}" in forTrigger)
    }

    /** The sheet shows the engine's warning for an authorization header that is not a secret variable. */
    @Test
    fun authorizationHeaderWarningReachesTheItemThatOwnsIt() {
        val doc = MacroDoc(
            MacroMetadata("sample", "Sample", "1.0.0"),
            triggers = listOf(app.dalkak.engine.model.Trigger("manual")),
            steps = listOf(Step.Action("http.request", mapOf("url" to "https://x", "headers" to mapOf("Authorization" to "Bearer abc")))),
        )
        val issues = MacroValidator.validate(doc).byOwner()["do[0]"].orEmpty()
        val warning = issues.single { it.severity == Severity.WARNING }
        assertEquals("headers", fieldOf("do[0]", warning.path))
    }

    @Test
    fun issuePathsMapToTheBlockThatShowsThem() {
        assertEquals("when[0]", ownerKey("when[0].ssid"))
        assertEquals("if[1]", ownerKey("if[1]"))
        assertEquals("do[2]", ownerKey("do[2].retry.max"))
        assertEquals("do[1].then[0]", ownerKey("do[1].then[0].url"))
        assertEquals("do[1].do[3].else[0]", ownerKey("do[1].do[3].else[0].headers.Authorization"))
        assertEquals("do[1]", ownerKey("do[1].cond"))
        assertEquals("on_error[0]", ownerKey("on_error[0].text"))
        assertEquals("vars", ownerKey("vars.token.secret"))
        assertEquals("when", ownerKey("when"))
        assertEquals("do", ownerKey("do"))
        assertEquals("meta", ownerKey("id"))
        assertEquals("meta", ownerKey("name"))
        assertEquals("retry", fieldOf("do[0]", "do[0].retry.max"))
        assertNull(fieldOf("do[0]", "do[0]"))
        assertNull(fieldOf("do[1]", "do[10].x"))
    }

    @Test
    fun commentsAreFoundOutsideQuotesOnly() {
        assertFalse(hasYamlComments("id: a\nname: \"x # y\"\nurl: http://x/#frag\nnote: 'it''s # not'\n"))
        assertFalse(hasYamlComments("when:\n  - manual: {}\nmsg: it's fine\n"))
        assertTrue(hasYamlComments("# top\nid: a"))
        assertTrue(hasYamlComments("id: a # trailing"))
        assertTrue(hasYamlComments("name: \"x\" # after quote"))
        assertTrue(hasYamlComments("list: [a, b] #c"))
        assertFalse(hasYamlComments(""))
    }
}
