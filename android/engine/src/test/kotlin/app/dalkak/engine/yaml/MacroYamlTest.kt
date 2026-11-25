package app.dalkak.engine.yaml

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.model.VarDecl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MacroYamlTest {
    private val parser = MacroParser()

    @Test
    fun canonicalYamlRoundTripsWithNestedValues() {
        val input = """
            dalkak: 1
            id: sample
            name: 예제
            version: 1.0.0
            vars:
              token: {type: string, secret: true}
            when:
              - manual: {}
            do:
              - http.request:
                  method: POST
                  url: "https://example.com"
                  headers: {Authorization: "Bearer {{vars.token}}"}
                  body: {text: "a: b", list: [1, true, null]}
                  retry: {max: 2, backoff: 500ms}
              - if:
                  cond: "{{trigger.ok}} == true"
                  then:
                    - log: {message: done}
                  else: []
              - stop: {}
        """.trimIndent()
        val original = assertIs<ParseResult.Success>(parser.parse(input)).document
        val yaml = MacroWriter().write(original)
        val roundTrip = assertIs<ParseResult.Success>(parser.parse(yaml)).document
        assertEquals(original.withoutPositions(), roundTrip.withoutPositions())
        assertEquals(yaml, MacroWriter().write(roundTrip))
        assertIs<Step.If>(roundTrip.steps[1])
        assertTrue(roundTrip.positions.containsKey("do[0].headers.Authorization"))
    }

    @Test
    fun schemaAndYamlErrorsPointAtTheirLocations() {
        val unknown = """
            dalkak: 1
            id: sample
            name: x
            version: 1.0.0
            bogus: true
            when: [{manual: {}}]
            do: [{notify: {title: hi, typo: bad}}]
        """.trimIndent()
        val errors = assertIs<ParseResult.Failure>(parser.parse(unknown)).errors
        assertTrue(errors.any { it.path == "bogus" && it.line == 5 })
        assertTrue(errors.any { it.path == "do[0].typo" && it.line == 7 })

        val duplicate = assertIs<ParseResult.Failure>(parser.parse("id: a\nid: b"))
        assertTrue(duplicate.errors.first().line > 0)
        assertIs<ParseResult.Failure>(parser.parse("id: !java/object foo"))
        assertIs<ParseResult.Failure>(parser.parse("id: ["))
        assertIs<ParseResult.Failure>(parser.parse("dalkak: 1\nid: a\nname: a\nversion: 1.0.0\nwhen: [{manual: {}}]\ndo: [{log: {message: !custom [a]}}]"))
        assertIs<ParseResult.Failure>(parser.parse("dalkak: 1\nid: a\nname: a\nversion: 1.0.0\nwhen: [{manual: {}}]\ndo: [{log: {message: {x: 1, x: 2}}}]"))
    }

    @Test
    fun oversizedAndAliasExpansionReturnErrors() {
        assertIs<ParseResult.Failure>(parser.parse("#" + "x".repeat(256 * 1024)))
        val aliases = buildString {
            appendLine("dalkak: 1")
            appendLine("id: a")
            appendLine("name: a")
            appendLine("version: 1.0.0")
            appendLine("when: &events [{manual: {}}]")
            appendLine("do:")
            repeat(40) { appendLine("  - log: {message: *events}") }
        }
        assertIs<ParseResult.Failure>(parser.parse(aliases))
        val expanded = buildString {
            appendLine("dalkak: 1")
            appendLine("id: a")
            appendLine("name: a")
            appendLine("version: 1.0.0")
            appendLine("vars: {payload: {type: list, default: &payload [${List(1_000) { "1" }.joinToString(", ")}]}}")
            appendLine("when: [{manual: {}}]")
            appendLine("do:")
            repeat(25) { appendLine("  - log: {message: *payload}") }
        }
        assertIs<ParseResult.Failure>(parser.parse(expanded))
    }

    @Test
    fun parsedCollectionsCannotBeMutatedThroughJvmCasts() {
        val parsed = assertIs<ParseResult.Success>(parser.parse("""
            dalkak: 1
            id: a
            name: a
            version: 1.0.0
            when: [{manual: {}}]
            do: [{log: {message: [one, {two: three}]}}]
        """.trimIndent())).document
        assertFailsWith<UnsupportedOperationException> { (parsed.steps as MutableList<Step>).clear() }
        assertFailsWith<UnsupportedOperationException> { (parsed.positions as MutableMap<String, app.dalkak.engine.model.SourcePosition>)["id"] = parsed.metadata.position }
        val parameters = (parsed.steps.single() as Step.Action).parameters
        assertFailsWith<UnsupportedOperationException> { (parameters as MutableMap<String, Any?>)["message"] = "changed" }
        val message = parameters.getValue("message") as MutableList<*>
        assertFailsWith<UnsupportedOperationException> { message.clear() }
    }

    @Test
    fun canonicalYamlPreservesTypedNumbersControlCharactersAndUnusualKeys() {
        val original = MacroDoc(
            MacroMetadata("sample", "before\u0081\u2028after", "1.0.0"),
            triggers = listOf(Trigger("manual")),
            steps = listOf(Step.Action("unknown: step", mapOf("true" to listOf(3, 1.2f), "tag #1" to "ok"))),
        )
        val writer = MacroWriter()
        val written = writer.write(original)
        val roundTrip = assertIs<ParseResult.Success>(parser.parse(written)).document
        assertEquals(original.withoutPositions(), roundTrip.withoutPositions())
        assertEquals(written, writer.write(roundTrip))
    }

    @Test
    fun mandatoryControlFieldsAndMalformedExplicitBooleanAreRejected() {
        val header = "dalkak: 1\nid: sample\nname: x\nversion: 1.0.0\nwhen: [{manual: {}}]\n"
        for ((body, path) in listOf(
            "do: [{if: {cond: 'true'}}]" to "do[0].then",
            "do: [{repeat: {times: 2}}]" to "do[0].do",
            "do: [{log: {message: x, retry: {backoff: 1s}}}]" to "do[0].retry.max",
            "enabled: !!bool definitely\ndo: [{stop: {}}]" to "enabled",
        )) {
            val errors = assertIs<ParseResult.Failure>(parser.parse(header + body)).errors
            assertTrue(errors.any { it.path == path && it.line >= 6 && it.column > 0 }, errors.toString())
        }
        assertIs<ParseResult.Failure>(parser.parse("null"))
    }

    @Test
    fun sharedYamlClearsOnlySecretDefaults() {
        val original = MacroDoc(
            MacroMetadata("sample", "Example", "1.0.0"),
            variables = listOf(VarDecl("token", "string", "private", secret = true), VarDecl("label", "string", "public")),
            triggers = listOf(Trigger("manual")), steps = listOf(Step.Stop()),
        )
        val writer = MacroWriter()
        val shared = assertIs<ParseResult.Success>(parser.parse(writer.writeForShare(original))).document
        val saved = assertIs<ParseResult.Success>(parser.parse(writer.write(original))).document
        assertEquals(listOf(VarDecl("token", "string", secret = true), VarDecl("label", "string", "public")), shared.withoutPositions().variables)
        assertEquals(original.withoutPositions(), saved.withoutPositions())
    }
}
