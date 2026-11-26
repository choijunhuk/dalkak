package app.dalkak.engine.yaml

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Condition
import app.dalkak.engine.model.SourcePosition
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.model.VarDecl
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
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
    fun scalarAliasesCannotExpandAcceptedModelFarBeyondInputSize() {
        val payload = "x".repeat(12_000)
        val text = buildString {
            appendLine("dalkak: 1")
            appendLine("id: sample")
            appendLine("name: sample")
            appendLine("version: 1.0.0")
            appendLine("when: [{manual: {}}]")
            appendLine("do:")
            appendLine("  - log: {message: &payload '$payload'}")
            repeat(12) { appendLine("  - log: {message: *payload}") }
        }
        assertTrue(text.toByteArray().size < 16_000)
        assertIs<ParseResult.Failure>(parser.parse(text))
    }

    @Test
    fun smallScalarAliasRemainsReadable() {
        val text = """
            dalkak: 1
            id: sample
            name: sample
            version: 1.0.0
            when: [{manual: {}}]
            do:
              - log: {message: &word hello}
              - log: {message: *word}
        """.trimIndent()
        val document = assertIs<ParseResult.Success>(parser.parse(text)).document
        assertEquals("hello", (document.steps.last() as Step.Action).parameters["message"])
    }

    @Test
    fun emptyCollectionAliasesCannotMultiplyNodeCountBeyondInputBudget() {
        val text = buildString {
            appendLine("dalkak: 1")
            appendLine("id: sample")
            appendLine("name: sample")
            appendLine("version: 1.0.0")
            appendLine("when: [{manual: {}}]")
            appendLine("do:")
            appendLine("  - log: {message: &empty [${List(300) { "[]" }.joinToString(", ")}]}")
            repeat(30) { appendLine("  - log: {message: *empty}") }
        }
        assertIs<ParseResult.Failure>(parser.parse(text))
    }

    @Test
    fun aliasExpansionAlsoBoundsSourcePositionPaths() {
        val key = "k".repeat(4_000)
        val numbers = List(24) { "1" }.joinToString(", ")
        val source = """
            dalkak: 1
            id: sample
            name: sample
            version: 1.0.0
            when: [{manual: {}}]
            do:
              - log:
                  message: &payload
                    ? "$key"
                    : [$numbers]
        """.trimIndent()
        assertIs<ParseResult.Success>(parser.parse(source))
        assertIs<ParseResult.Failure>(parser.parse("$source\n  - log: {message: *payload}"))
    }

    @Test
    fun writerRejectsOversizedOutputBeforeRenderingLaterSteps() {
        val longScalar = "x".repeat(200_000)
        val cases = listOf(
            "later entries" to mapOf("nested" to List(300) { longScalar }),
            "escape-heavy scalar" to "\u0001".repeat(60_000),
        )
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val thread = Thread.currentThread().id
        for ((label, payload) in cases) {
            val action = Step.Action("log", mapOf("message" to payload))
            val document = MacroDoc(MacroMetadata("sample", "sample", "1.0.0"),
                triggers = listOf(Trigger("manual")), steps = listOf(action))
            val before = bean.getThreadAllocatedBytes(thread)
            assertFailsWith<IllegalArgumentException> { MacroWriter().write(document) }
            val allocated = bean.getThreadAllocatedBytes(thread) - before
            assertTrue(allocated < 20L * 1024 * 1024, "$label allocated $allocated bytes after passing 256 KiB")
        }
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

    @Test
    fun escapedNonPrintableCharactersRoundTrip() {
        val input = """
            dalkak: 1
            id: sample
            name: "\uFFFE\uFFFF\uD800\uDC00"
            version: 1.0.0
            when: [{manual: {}}]
            do: [{log: {message: "\uD800"}}]
        """.trimIndent()
        val original = assertIs<ParseResult.Success>(parser.parse(input)).document
        val written = MacroWriter().write(original)
        assertEquals(original, assertIs<ParseResult.Success>(parser.parse(written)).document)
        assertTrue("\\uFFFE" in written && "\\uFFFF" in written && "\\uD800" in written)
    }

    @Test
    fun compactScalarKeepsAcceptedDocumentReopenable() {
        val slashes = "\\".repeat(140_000)
        val input = "dalkak: 1\nid: sample\nname: sample\nversion: 1.0.0\nwhen: [{manual: {}}]\ndo: [{log: {message: '$slashes'}}]"
        val original = assertIs<ParseResult.Success>(parser.parse(input)).document
        val written = MacroWriter().write(original)
        assertTrue(written.toByteArray().size <= 256 * 1024)
        assertEquals(original, assertIs<ParseResult.Success>(parser.parse(written)).document)
    }

    @Test
    fun supplementaryCharactersStayCompactAndReopenable() {
        val emoji = "😀".repeat(40_000)
        val input = "dalkak: 1\nid: sample\nname: sample\nversion: 1.0.0\nwhen: [{manual: {}}]\ndo: [{log: {message: \"$emoji\"}}]"
        val original = assertIs<ParseResult.Success>(parser.parse(input)).document
        val written = MacroWriter().write(original)
        assertEquals(original, assertIs<ParseResult.Success>(parser.parse(written)).document)
        assertTrue(written.toByteArray().size <= 256 * 1024)
    }

    @Test
    fun explicitLongYamlKeyRoundTrips() {
        val key = "k".repeat(1_100)
        val input = "dalkak: 1\nid: sample\nname: sample\nversion: 1.0.0\nwhen: [{manual: {}}]\ndo:\n  - log:\n      message:\n        ? \"$key\"\n        : value"
        val original = assertIs<ParseResult.Success>(parser.parse(input)).document
        val written = MacroWriter().write(original)
        assertEquals(original, assertIs<ParseResult.Success>(parser.parse(written)).document)
    }

    @Test
    fun explicitLongStructuralKeysRoundTrip() {
        val key = "k".repeat(1_100)
        val input = "dalkak: 1\nid: sample\nname: sample\nversion: 1.0.0\nvars:\n  ? \"$key\"\n  : {type: string}\nwhen: [{manual: {}}]\ndo:\n  - ? \"$key\"\n    : {}"
        val original = assertIs<ParseResult.Success>(parser.parse(input)).document
        val written = MacroWriter().write(original)
        assertEquals(original, assertIs<ParseResult.Success>(parser.parse(written)).document)
    }

    @Test
    fun parserRejectsDocumentWhoseCanonicalFormExceedsLimit() {
        val text = "dalkak: 1\nid: sample\nname: sample\nversion: 1.0.0\nwhen: [{manual: {}}]\ndo: [{log: {message: '${"x".repeat(262_000)}'}}]"
        val result = parser.parse(text)
        val failure = assertIs<ParseResult.Failure>(result)
        assertTrue(failure.errors.any { "256 KB" in it.message })
    }

    @Test
    fun actionWaitAndSourcePositionsRoundTripWithPlainEquality() {
        val original = MacroDoc(
            MacroMetadata("sample", "sample", "1.0.0", position = SourcePosition(8, 2)),
            triggers = listOf(Trigger("manual", position = SourcePosition(9, 3))),
            conditions = listOf(Condition("expr", mapOf("cond" to "true"), SourcePosition(10, 4))),
            steps = listOf(
                Step.Action("wait", mapOf("for" to "0ms"), position = SourcePosition(11, 5)),
                Step.Action("log", mapOf("message" to "ok")),
                Step.Action("var.set", mapOf("name" to "v", "value" to 1)),
                Step.If("true", listOf(Step.Stop())),
                Step.Repeat(times = 1, steps = listOf(Step.Call("child"))),
            ),
            positions = mapOf("do[0]" to SourcePosition(11, 5)),
        )
        val parsed = assertIs<ParseResult.Success>(parser.parse(MacroWriter().write(original))).document
        assertIs<Step.Action>(parsed.steps.first())
        assertEquals(original, parsed)
        assertEquals(original.hashCode(), parsed.hashCode())
    }

    @Test
    fun sourcePositionsDoNotAffectEqualityOrHashCode() {
        val position = SourcePosition(12, 4)
        val doc = MacroDoc(
            MacroMetadata("sample", "sample", "1.0.0"),
            variables = listOf(VarDecl("v", "string", "hi")),
            triggers = listOf(Trigger("manual")),
            conditions = listOf(Condition("expr", mapOf("cond" to "true"))),
            steps = listOf(Step.Action("log", mapOf("message" to "hi"))),
            onError = listOf(Step.Stop()),
        )
        val relocated = doc.copy(
            metadata = doc.metadata.copy(position = position),
            variables = listOf(doc.variables.single().copy(position = position)),
            triggers = listOf(doc.triggers.single().copy(position = position)),
            conditions = listOf(doc.conditions.single().copy(position = position)),
            steps = listOf(assertIs<Step.Action>(doc.steps.single()).copy(position = position)),
            onError = listOf(Step.Stop(position)),
            positions = mapOf("do[0]" to position),
        )

        assertEquals(doc, relocated)
        assertEquals(doc.hashCode(), relocated.hashCode())
    }

    @Test
    fun constructionAndCopyFreezeNestedCollections() {
        val nested = mutableListOf<Any?>("before")
        val fields = mutableMapOf<String, Any?>("message" to nested)
        val action = Step.Action("log", fields)
        val sourceSteps = mutableListOf<Step>(action)
        val sourceVariables = mutableListOf(VarDecl("payload", "list", nested))
        val doc = MacroDoc(MacroMetadata("sample", "sample", "1.0.0"), sourceVariables,
            mutableListOf(Trigger("manual", fields)), steps = sourceSteps)
        val copy = doc.copy(steps = sourceSteps)
        fields["message"] = "after"
        nested.clear()
        sourceSteps.clear()
        sourceVariables.clear()
        assertEquals(listOf("before"), action.parameters["message"])
        assertEquals(listOf("before"), doc.variables.single().default)
        assertEquals(1, doc.steps.size)
        assertEquals(1, copy.steps.size)
        assertFailsWith<UnsupportedOperationException> {
            (action.parameters as MutableMap<String, Any?>)["message"] = "after"
        }
        assertFailsWith<UnsupportedOperationException> {
            (doc.steps as MutableList<Step>).clear()
        }
        assertFailsWith<IllegalArgumentException> {
            Step.Action("log", mapOf("message" to arrayOf("mutable")))
        }
        assertFailsWith<IllegalArgumentException> {
            Step.Action("log", mapOf("message" to mapOf(mutableListOf("mutable") to "value")))
        }
    }

    @Test
    fun controlStepsAndCallArgumentsSnapshotTheirInputs() {
        val body = mutableListOf<Step>(Step.Stop())
        val args = mutableMapOf<String, Any?>("payload" to mutableListOf("before"))
        val branch = Step.If("true", body)
        val repeat = Step.Repeat(times = 1, steps = body)
        val call = Step.Call("child", args)
        val copiedCall = call.copy(args = args)
        body.clear()
        (args["payload"] as MutableList<*>).clear()
        args.clear()
        assertEquals(1, branch.thenSteps.size)
        assertEquals(1, repeat.steps.size)
        assertEquals(listOf("before"), call.args["payload"])
        assertEquals(listOf("before"), copiedCall.args["payload"])
        assertFailsWith<UnsupportedOperationException> { (branch.thenSteps as MutableList<Step>).clear() }
        assertFailsWith<UnsupportedOperationException> { (call.args as MutableMap<String, Any?>).clear() }
    }
}

class YamlValueTest {
    private val parser = MacroParser()
    private val writer = MacroWriter()

    @Test
    fun parsesScalarsMapsAndLists() {
        assertEquals(ValueResult.Success("hello"), parser.parseValue("hello"))
        assertEquals(ValueResult.Success(5L), parser.parseValue("5"))
        assertEquals(ValueResult.Success(true), parser.parseValue("true"))
        assertEquals(ValueResult.Success(mapOf("a" to 1L, "b" to listOf("x", null))), parser.parseValue("{a: 1, b: [x, null]}"))
        assertEquals(ValueResult.Success(mapOf("a" to 1L)), parser.parseValue("a: 1\n"))
    }

    @Test
    fun rejectsEmptyMultipleAndMalformedValues() {
        assertIs<ValueResult.Failure>(parser.parseValue(""))
        assertIs<ValueResult.Failure>(parser.parseValue("a\n---\nb"))
        assertIs<ValueResult.Failure>(parser.parseValue("{a: 1"))
        assertIs<ValueResult.Failure>(parser.parseValue("{{vars.x}}"))
        assertIs<ValueResult.Failure>(parser.parseValue("!!binary abc"))
    }

    @Test
    fun writtenValueParsesBackToTheSameValue() {
        val value = mapOf("text" to "a: b", "list" to listOf(1L, true, null, "it's", "{{vars.x}}"), "n" to mapOf("k" to 2.5))
        assertEquals(ValueResult.Success(value), parser.parseValue(writer.writeValue(value)))
        assertEquals("\"hello\"", writer.writeValue("hello"))
        assertEquals("{}", writer.writeValue(emptyMap<String, Any?>()))
    }

    @Test
    fun explicitNullParameterSurvivesWriteAndParse() {
        val text = "dalkak: 1\nid: nulls\nname: N\nversion: 1.0.0\nvars:\n  x: {type: string}\nwhen: [{manual: {}}]\n" +
            "if:\n  - var.equals: {name: x, value: null}\ndo:\n  - log: {message: hi}\n"
        val first = (parser.parse(text) as ParseResult.Success).document
        assertEquals(true, first.conditions.single().parameters.containsKey("value"))
        val second = (parser.parse(writer.write(first)) as ParseResult.Success).document
        assertEquals(true, second.conditions.single().parameters.containsKey("value"))
        assertEquals(null, second.conditions.single().parameters["value"])
    }

    @Test
    fun aFragmentThatCannotBeWrittenBackIsRejectedLikeADocument() {
        // 150,000 literal tabs are 150 KB as typed but 300 KB once each is written as \t.
        val text = "\"" + "\t".repeat(150_000) + "\""
        assertIs<ValueResult.Failure>(MacroParser().parseValue(text))
        assertFailsWith<IllegalArgumentException> { MacroWriter().writeValue("\t".repeat(150_000)) }
        val small = "\"" + "\t".repeat(100) + "\""
        assertEquals("\t".repeat(100), assertIs<ValueResult.Success>(MacroParser().parseValue(small)).value)
    }

    @Test
    fun aFragmentWhoseCanonicalFormHitsTheParserLimitsIsRejected() {
        // The 1,500 character comment makes the text big, so its position budget is big; the 566 byte canonical form is not.
        val key = "0".repeat(200)
        val zeros = List(120) { 0L }
        val canonical = writer.writeValue(mapOf(key to zeros))
        assertIs<ValueResult.Failure>(MacroParser().parseValue(canonical))
        val text = "# " + "c".repeat(1500) + "\n{$key: [" + zeros.joinToString(", ") + "]}"
        assertIs<ValueResult.Failure>(MacroParser().parseValue(text))
        // The same value without the long comment, and a small one, are unaffected.
        assertIs<ValueResult.Success>(MacroParser().parseValue("{k: [0, 1]}"))
    }
}
