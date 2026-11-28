package app.dalkak

import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import app.dalkak.store.JsonRunStore
import app.dalkak.store.RunRecordJson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunPayloadPrivacyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun aSentTextMessagesNumberAndBodyAreNotInTheStoredRecordOrTheCopy() = runBlocking {
        val yaml = """
            dalkak: 1
            id: texter
            name: Demo
            version: 1.0.0
            when: [{ manual: {} }]
            do:
              - sms.send: { to: '+82 10-1234-5678', text: 비밀 인증번호 987654 }
        """.trimIndent()
        val macro = (MacroParser().parse(yaml) as ParseResult.Success).document
        val handler = ActionHandler { _, parameters ->
            assertEquals("+82 10-1234-5678", parameters["to"])
            mapOf("sent" to true, "parts" to 1)
        }
        val runs = JsonRunStore(temporary.root)
        val executor = Executor(handler, summarizeActionInput = ::summarizeActionInput)
        val record = executor.run(macro, RunContext(TriggerEvent("manual"))) { runs.save(it.withoutHttpRequestPayloads(), macroYamlHash(yaml)) }
        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(mapOf("to" to "***5678", "textLength" to "비밀 인증번호 987654".length), record.steps.single().input)

        val saved = requireNotNull(runs.load("texter", record.id))
        val diskJson = temporary.root.resolve("texter").listFiles()!!.filter { it.extension == "json" }.joinToString { it.readText() }
        val clipboardJson = requireNotNull(RunRecordJson.forClipboardIfSmall(saved.record))
        for (json in listOf(diskJson, clipboardJson)) {
            for (privateValue in listOf("1234-5678", "+82 10", "비밀", "987654")) assertFalse("$privateValue in $json", privateValue in json)
            assertTrue(json, "***5678" in json)
        }
        // A record written before this rule held the whole values: reading it gives the same short form.
        val old = record.copy(steps = record.steps.map { it.copy(input = mapOf("to" to "+82 10-1234-5678", "text" to "비밀 인증번호 987654")) })
        assertEquals(record.steps.single().input, old.withoutHttpRequestPayloads().steps.single().input)
    }

    @Test
    fun httpLiteralsAreRemovedBeforeStorageAndClipboardEncodingEvenWhenTheHeadersKeyIsMasked() = runBlocking {
        val yaml = """
            dalkak: 1
            id: macro
            name: Demo
            version: 1.0.0
            vars:
              collision: { type: string, default: headers, secret: true }
            when: [{ manual: {} }]
            do:
              - http.request:
                  method: POST
                  url: https://example.invalid/
                  headers: { Authorization: literal credential, X-Note: never recorded }
                  body: [비공개, true]
                  timeout: 1s
                  retry: { max: 1 }
                  save_as: response
                  continue_on_error: true
              - log: { message: '{{vars.collision}}' }
        """.trimIndent()
        val macro = (MacroParser().parse(yaml) as ParseResult.Success).document
        val handler = ActionHandler { _, parameters ->
            assertEquals("literal credential", (parameters["headers"] as Map<*, *>)["Authorization"])
            assertEquals(listOf("비공개", true), parameters["body"])
            mapOf("status" to 200, "body" to "{\"ok\":true}")
        }
        val context = RunContext(TriggerEvent("manual"))
        val original = Executor(handler).run(macro, context)
        assertTrue(original.steps.first().input.containsKey("***"))

        val runs = JsonRunStore(temporary.root)
        val executor = Executor(handler, summarizeActionInput = ::summarizeActionInput)
        val record = executor.run(macro, context) { runs.save(it.withoutHttpRequestPayloads(), macroYamlHash(yaml)) }
        assertEquals(RunStatus.SUCCESS, record.status)
        val input = record.steps.first().input
        assertEquals(setOf("method", "url", "timeout", "retry", "save_as", "continue_on_error", "headerCount", "bodyBytes"), input.keys)
        assertEquals(2, input["headerCount"])
        assertEquals("[\"비공개\",true]".toByteArray().size, input["bodyBytes"])
        assertEquals("{\"ok\":true}", record.steps.first().output["body"])
        assertEquals("***", record.steps.last().input["message"])

        val saved = requireNotNull(runs.load("macro", record.id))
        assertEquals(record, saved.record)
        val diskJson = temporary.root.resolve("macro").listFiles()!!.single {
            it.extension == "json" && !it.name.endsWith(".summary.json")
        }.readText()
        val clipboardJson = requireNotNull(RunRecordJson.forClipboardIfSmall(saved.record))
        for (json in listOf(diskJson, clipboardJson)) {
            for (privateValue in listOf("Authorization", "literal credential", "X-Note", "never recorded", "비공개")) {
                assertFalse(json, privateValue in json)
            }
        }
    }
}
