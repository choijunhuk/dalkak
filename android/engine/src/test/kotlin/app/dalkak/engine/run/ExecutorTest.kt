package app.dalkak.engine.run

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.model.VarDecl
import app.dalkak.engine.registry.Risk
import app.dalkak.engine.spi.ActionFailure
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.engine.spi.Clock
import app.dalkak.engine.spi.ConditionProbe
import app.dalkak.engine.spi.MacroLookup
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.util.Base64
import java.util.spi.ToolProvider
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

@OptIn(ExperimentalCoroutinesApi::class)
class ExecutorTest {
    private val event = TriggerEvent("manual")
    private val now = Instant.parse("2026-11-25T01:23:45Z")

    @Test
    fun fullSpecExampleParsesValidatesRoundTripsAndRuns() = runTest {
        val yaml = checkNotNull(javaClass.getResource("/booth-deposit.yaml")).readText()
        val document = parse(yaml)
        val writer = MacroWriter()
        val canonical = writer.write(document)
        val reparsed = parse(canonical)
        assertEquals(emptyList(), MacroValidator.validate(document))
        assertEquals(document.withoutPositions(), reparsed.withoutPositions())
        assertEquals(canonical, writer.write(reparsed))
        assertEquals(Risk.MEDIUM, MacroValidator.risk(reparsed))
        assertEquals(
            setOf("notification-listener", "android.permission.INTERNET", "android.permission.POST_NOTIFICATIONS"),
            MacroValidator.permissions(reparsed),
        )

        val token = "9f18c6ea4f5d4cafbe1b2f021a84de90"
        val calls = mutableListOf<Pair<String, Map<String, Any?>>>()
        val executor = Executor(
            actionHandler = ActionHandler { type, params ->
                calls += type to params
                if (type == "http.request") {
                    mapOf("status" to 503, "body" to mapOf("ref-$token" to "temporarily unavailable"))
                } else emptyMap()
            },
            conditionProbe = ConditionProbe { id, params ->
                assertEquals("battery.above", id)
                assertEquals(5L, params["percent"])
                true
            },
            clock = Clock { now },
        )
        val record = executor.run(reparsed, RunContext(
            TriggerEvent("notification.received", mapOf("text" to "입금 5,000원")),
            variables = mapOf("token" to token),
            runId = "fixture-run",
        ))
        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals("fixture-run", record.id)
        assertEquals("booth-deposit", record.macroId)
        assertEquals("1.0.0", record.macroVersion)
        assertEquals("notification.received", record.triggerType)
        assertEquals(now, record.startedAt)
        assertEquals(now, record.endedAt)
        assertEquals(listOf("http.request", "notify"), calls.map { it.first })
        assertEquals("POST", calls[0].second["method"])
        assertEquals("https://example.com/deposit", calls[0].second["url"])
        assertEquals(mapOf("Authorization" to "Bearer $token"), calls[0].second["headers"])
        assertEquals(mapOf("text" to "입금 5,000원", "at" to now.toString()), calls[0].second["body"])
        assertEquals(15_000L, calls[0].second["timeout"])
        assertEquals("서버 응답 503", calls[1].second["text"])
        assertEquals(listOf("do[0]", "do[1]", "do[1].then[0]"), record.steps.map { it.path })
        assertEquals(listOf("http.request", "if", "notify"), record.steps.map { it.typeId })
        assertEquals(calls[0].second - "timeout" + ("headers" to mapOf("Authorization" to "Bearer ***")), record.steps[0].input)
        assertEquals(mapOf("status" to 503, "body" to mapOf("ref-***" to "temporarily unavailable")), record.steps[0].output)
        assertEquals(mapOf("cond" to "{{res.status}} >= 400"), record.steps[1].input)
        assertEquals(mapOf("matched" to true), record.steps[1].output)
        assertEquals(mapOf("title" to "전달 실패", "text" to "서버 응답 503"), record.steps[2].input)
        assertEquals(emptyMap(), record.steps[2].output)
        assertFalse(token in record.toString())
    }

    @Test
    fun conditionsAreAndedAndShortCircuit() = runTest {
        val document = macro("""
            if:
              - battery.above: {percent: 10}
              - power.is_charging: {}
            do:
              - notify: {title: test, text: body}
        """)
        val evaluated = mutableListOf<String>()
        val executor = Executor(
            ActionHandler { _, _ -> error("skipped macro executed") },
            ConditionProbe { id, _ -> evaluated += id; false },
        )
        val result = executor.run(document, RunContext(event))
        assertEquals(RunStatus.SKIPPED, result.status)
        assertEquals(listOf("battery.above"), evaluated)
        assertTrue(result.steps.isEmpty())
    }

    @Test
    fun disabledMacroSkipsBeforeProbingOrDispatching() = runTest {
        val document = macro("""
            enabled: false
            if:
              - battery.above: {percent: 10}
            do:
              - notify: {title: test, text: body}
        """)
        val executor = Executor(
            ActionHandler { _, _ -> error("disabled macro executed") },
            ConditionProbe { _, _ -> error("disabled macro probed") },
        )
        assertEquals(RunStatus.SKIPPED, executor.run(document, RunContext(event)).status)
    }

    @Test
    fun conditionAndTemplateUseUntrustedTextAsData() = runTest {
        val document = macro("""
            if:
              - var.equals: {name: allowed, value: true}
              - expr: {cond: '{{trigger.should_run}} == true'}
            vars:
              allowed: {type: boolean, default: true}
              token: {type: string, secret: true}
            do:
              - if:
                  cond: '{{trigger.text}} == "ok"'
                  then:
                    - log: {message: injected}
                  else:
                    - log: {message: 'echo {{trigger.text}}'}
        """)
        val payload = "ok\" or (true) or \"{{vars.token}}"
        val trigger = TriggerEvent("notification.received", mapOf("text" to payload, "should_run" to true))
        val record = Executor().run(document, RunContext(trigger, variables = mapOf("token" to "protected")))
        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(listOf("do[0]", "do[0].else[0]"), record.steps.map { it.path })
        assertEquals("echo $payload", record.steps.last().output["message"])
    }

    @Test
    fun repeatWhileSetsVariablesSequentiallyAndStopEndsTheCurrentMacro() = runTest {
        val document = macro("""
            vars:
              again: {type: boolean, default: true}
            do:
              - repeat:
                  while: '{{vars.again}}'
                  do:
                    - var.set: {name: again, value: false, save_as: update}
                    - log: {message: 'set {{update.value}}'}
              - if:
                  cond: 'not {{vars.again}}'
                  then:
                    - stop: {}
                    - log: {message: unreachable}
              - log: {message: also unreachable}
        """)
        val result = Executor().run(document, RunContext(event))
        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(
            listOf("do[0]", "do[0].do[0]", "do[0].do[1]", "do[1]", "do[1].then[0]"),
            result.steps.map { it.path },
        )
        assertEquals(1, result.steps.first().output["iterations"])
        assertEquals("set false", result.steps[2].output["message"])
    }

    @Test
    fun fixedAndWhileRepeatsEnforceTheCap() = runTest {
        val fixed = macro("""
            do:
              - repeat:
                  times: 10000
                  do:
                    - log: {message: repeat}
        """)
        val executor = Executor()
        val fixedResult = executor.run(fixed, RunContext(event))
        assertEquals(RunStatus.SUCCESS, fixedResult.status)
        assertEquals(2_000, fixedResult.steps.size)
        assertEquals(8_001, fixedResult.droppedStepCount)
        assertEquals(10_000, fixedResult.steps.first().output["iterations"])

        val infinite = fixed.copy(steps = listOf(Step.Repeat(
            whileCondition = "true", steps = listOf(Step.Action("log", mapOf("message" to "repeat"))),
        )))
        val result = executor.run(infinite, RunContext(event))
        assertEquals(RunStatus.FAILED, result.status)
        assertEquals(2_000, result.steps.size)
        assertEquals(8_001, result.droppedStepCount)
        assertEquals(10_000, result.steps.first().output["iterations"])
        assertContains(result.steps.first().errorMessage.orEmpty(), "10000")
    }

    @Test
    fun nestedCallsAndRepeatsShareTheRunLimitAndStillRecover() = runTest {
        val parent = macro("""
            do:
              - repeat:
                  times: 11
                  do:
                    - call: {macro: child}
              - log: {message: unreachable}
            on_error:
              - log: {message: '{{error.message}}'}
        """)
        val child = macro("""
            do:
              - repeat:
                  times: 10000
                  do:
                    - notify: {title: test, text: iteration}
        """, id = "child")
        var calls = 0
        val executor = Executor(
            actionHandler = ActionHandler { _, _ -> mapOf("sequence" to ++calls) },
            macroLookup = MacroLookup { child },
        )
        val record = executor.run(parent, RunContext(event))

        assertEquals(RunStatus.FAILED, record.status)
        assertContains(record.errorMessage.orEmpty(), "100000")
        assertEquals(99_979, calls)
        assertEquals(2_000, record.steps.size)
        assertEquals(98_001, record.droppedStepCount)
        assertEquals("do[0]", record.steps.first().path)
        assertEquals(997, record.steps[999].output["sequence"])
        assertEquals(calls, record.steps[1998].output["sequence"])
        assertEquals("on_error[0]", record.steps.last().path)
        assertEquals(record.errorMessage, record.steps.last().output["message"])
    }

    @Test
    fun recordKeepsFirstAndLastThousandInExecutionOrder() = runTest {
        val doc = macro("""
            do:
              - repeat:
                  times: 2001
                  do:
                    - notify: {title: test, text: iteration}
        """)
        var calls = 0
        val record = Executor(ActionHandler { _, _ -> mapOf("sequence" to ++calls) }).run(doc, RunContext(event))

        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(2_001, calls)
        assertEquals(2_000, record.steps.size)
        assertEquals(2, record.droppedStepCount)
        assertEquals("do[0]", record.steps.first().path)
        assertEquals((1..999).toList() + (1002..2001).toList(), record.steps.drop(1).map { it.output["sequence"] })
    }

    @Test
    fun callUsesArgsAndIsolatesStateAndStop() = runTest {
        val parent = macro("""
            vars:
              message: {type: string, default: parent}
            do:
              - call: {macro: child, args: {message: '{{vars.message}}'}}
              - log: {message: '{{vars.message}}'}
        """)
        val child = macro("""
            vars:
              message: {type: string, default: child}
            do:
              - log: {message: '{{macro.id}} got {{vars.message}}'}
              - var.set: {name: message, value: changed}
              - stop: {}
              - log: {message: unreachable}
        """, id = "child")
        val result = Executor(macroLookup = MacroLookup { if (it == "child") child else null })
            .run(parent, RunContext(event))
        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(listOf("do[0]", "do[0].call.do[0]", "do[0].call.do[1]", "do[0].call.do[2]", "do[1]"),
            result.steps.map { it.path })
        assertEquals("child got parent", result.steps[1].output["message"])
        assertEquals("parent", result.steps.last().output["message"])
    }

    @Test
    fun eighthCallIsAllowedAndNinthIsRecordedAsFailure() = runTest {
        fun chain(last: Int) = (0..last).associate { index ->
            val id = "macro-$index"
            val step = if (index == last) Step.Stop() else Step.Call("macro-${index + 1}")
            id to MacroDoc(MacroMetadata(id, id, "1.0.0"), triggers = listOf(Trigger("manual")), steps = listOf(step))
        }
        for (last in listOf(8, 9)) {
            val chain = chain(last)
            val result = Executor(macroLookup = MacroLookup { chain[it] })
                .run(chain.getValue("macro-0"), RunContext(event))
            assertEquals(9, result.steps.size)
            if (last == 8) assertEquals(RunStatus.SUCCESS, result.status)
            else {
                assertEquals(RunStatus.FAILED, result.status)
                assertEquals(StepStatus.FAILED, result.steps.last().status)
                assertContains(result.steps.last().errorMessage.orEmpty(), "depth exceeds 8")
            }
        }
    }

    @Test
    fun unavailableCalleeTriggersRecovery() = runTest {
        val document = macro("""
            do:
              - call: {macro: missing}
              - log: {message: unreachable}
            on_error:
              - log: {message: '{{error.message}}'}
        """)
        val result = Executor().run(document, RunContext(event))
        assertEquals(RunStatus.FAILED, result.status)
        assertEquals(listOf("do[0]", "on_error[0]"), result.steps.map { it.path })
        assertContains(result.steps.last().output["message"].toString(), "was not found")
    }

    @Test
    fun dryRunPlansPathsWithoutHandlersProbesOrVirtualWaits() = runTest {
        val document = macro("""
            if:
              - battery.above: {percent: 10}
            do:
              - http.request: {url: 'https://example.com', save_as: response}
              - if:
                  cond: '{{response.status}} == 200'
                  then:
                    - wait: {for: 2h}
                  else:
                    - notify: {title: failed, text: '{{response.status}}'}
              - log: {message: after}
            on_error:
              - log: {message: '{{error.message}}'}
        """)
        val executor = Executor(
            ActionHandler { _, _ -> error("dry run dispatched an action") },
            ConditionProbe { _, _ -> error("dry run probed the device") },
        )
        val result = executor.run(document, RunContext(event, dryRun = true))
        assertTrue(result.dryRun)
        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(
            listOf("do[0]", "do[1]", "do[1].then[0]", "do[1].else[0]", "do[2]", "on_error[0]"),
            result.steps.map { it.path },
        )
        assertTrue(result.steps.all { it.status == StepStatus.POSSIBLE })
        assertEquals("<unresolved>", result.steps[3].input["text"])
    }

    @Test
    fun dryRunCanTakeAKnownBranchAndUpdateLocalState() = runTest {
        val doc = macro("""
            vars:
              take: {type: boolean, default: false}
            do:
              - var.set: {name: take, value: true}
              - if:
                  cond: '{{vars.take}}'
                  then:
                    - log: {message: chosen}
                  else:
                    - log: {message: unreachable}
        """)
        val result = Executor().run(doc, RunContext(event, dryRun = true))
        assertEquals(listOf("do[0]", "do[1]", "do[1].then[0]"), result.steps.map { it.path })
        assertTrue(result.steps.all { it.status == StepStatus.WOULD_RUN })
    }

    @Test
    fun secretIsRedactedFromNestedValuesOutputAndEveryAttemptError() = runTest {
        val document = macro("""
            vars:
              token: {type: string, secret: true}
            do:
              - http.request:
                  url: 'https://example.com/{{vars.token}}'
                  headers: {Authorization: 'Bearer {{vars.token}}'}
                  body: {items: ['prefix {{vars.token}} suffix']}
                  retry: {max: 1}
                  save_as: response
              - log: {message: 'repeat {{response.echo}}'}
              - notify: {title: failed, text: '{{vars.token}}'}
            on_error:
              - log: {message: 'caught {{error.message}}'}
        """)
        val secret = "credential-example"
        var calls = 0
        val executor = Executor(ActionHandler { id, params ->
            if (id == "notify") throw ActionFailure("notification rejected: ${params["text"]}")
            assertEquals("https://example.com/$secret", params["url"])
            if (++calls == 1) throw ActionFailure("server echoed $secret")
            mapOf("echo" to secret, "key-$secret" to listOf("value-$secret"))
        })
        val result = executor.run(document, RunContext(event, variables = mapOf("token" to secret)))
        assertEquals(RunStatus.FAILED, result.status)
        assertFalse(secret in result.toString())
        assertEquals("https://example.com/***", result.steps[0].input["url"])
        assertEquals(mapOf("Authorization" to "Bearer ***"), result.steps[0].input["headers"])
        assertEquals(mapOf("items" to listOf("prefix *** suffix")), result.steps[0].input["body"])
        assertEquals(mapOf("echo" to "***", "key-***" to listOf("value-***")), result.steps[0].output)
        assertEquals(listOf("server echoed ***"), result.steps[0].attemptErrors)
        assertEquals("repeat ***", result.steps[1].output["message"])
        assertEquals("notification rejected: ***", result.errorMessage)
        assertEquals("caught notification rejected: ***", result.steps.last().output["message"])
    }

    @Test
    fun redactsCollidingMapKeysFromTriggerInputsAndHandlerOutputs() = runTest {
        val doc = macro("""
            vars:
              token: {type: string, default: demo-key, secret: true}
            do:
              - http.request: {url: 'https://example.com', body: '{{trigger.payload}}'}
        """)
        val payload = linkedMapOf(
            "key-demo-key" to "first",
            "key-***" to "second",
            "key-***#2" to "third",
            "nested" to listOf(mapOf("demo-key" to "fourth", "***" to "fifth")),
        )
        val record = Executor(ActionHandler { _, params ->
            assertEquals(payload, params["body"])
            payload
        }).run(doc, RunContext(event.copy(values = mapOf("payload" to payload))))

        val recorded = assertIs<Map<*, *>>(record.steps.single().input["body"])
        assertEquals(recorded, record.steps.single().output)
        assertEquals(payload.values.take(3), recorded.values.take(3))
        assertEquals(4, recorded.size)
        assertEquals(listOf("fourth", "fifth"), assertIs<Map<*, *>>(assertIs<List<*>>(recorded["nested"]).single()).values.toList())
        assertFalse("demo-key" in record.toString())
    }

    @Test
    fun redactsExactNumericAndBooleanSecretEchoes() = runTest {
        val doc = macro("""
            vars:
              longPin: {type: string, default: '7654321', secret: true}
              intPin: {type: string, default: '42', secret: true}
              decimalPin: {type: string, default: '987654', secret: true}
              flag: {type: string, default: 'true', secret: true}
            do:
              - http.request: {url: 'https://example.com', body: '{{trigger.payload}}'}
        """)
        val payload = mapOf(
            "pin" to 7654321L,
            "nested" to listOf(7654321L, mapOf("value" to 42), 987654.0, true, false, 76543210L, 987654.5),
        )
        val record = Executor(ActionHandler { _, params ->
            assertEquals(payload, params["body"])
            payload
        }).run(doc, RunContext(event.copy(values = mapOf("payload" to payload))))
        val expected = mapOf(
            "pin" to "***",
            "nested" to listOf("***", mapOf("value" to "***"), "***", "***", false, 76543210L, 987654.5),
        )
        assertEquals(expected, record.steps.single().input["body"])
        assertEquals(expected, record.steps.single().output)
    }

    @Test
    fun arbitraryPercentEncodingsMaskWholeValuesAndTolerateMalformedEscapes() {
        val mask = SecretMask().apply {
            add("demo-key")
            add("demo key")
            add("a+b")
            add("demo+key")
        }
        val forms = listOf("demo%2Dkey", "%64%65%6D%6F%2D%6B%65%79", "demo+%6Bey", "demo%2b%6Bey")
        for (form in forms) {
            assertEquals("***", mask.text("prefix %GG-$form suffix %"))
            assertEquals(mapOf("***" to "public"), mask.fields(mapOf("prefix $form suffix" to "public")))
        }
        assertEquals("***", mask.text("%61+%62"))
        assertEquals("prefix %61+%62 suffix", mask.text("prefix %61+%62 suffix"))
        assertEquals("unrelated %GG %", mask.text("unrelated %GG %"))
        val plusAsSpace = SecretMask().apply { add("demo key") }
        assertEquals("***", plusAsSpace.text("prefix demo+%6Bey suffix"))
        val overlapping = SecretMask().apply {
            add("demo")
            add("demo-key")
        }
        assertEquals("***", overlapping.text("prefix demo%2Dkey suffix"))
    }

    @Test
    fun jsonEscapeAfterLiteralBackslashIsRedactedInValuesKeysAndErrors() = runTest {
        val doc = macro("""
            do:
              - http.request: {url: 'https://example.com'}
              - notify: {title: test, text: fail}
        """).copy(variables = listOf(VarDecl("token", "string", "\ndemo", secret = true)))
        val echoed = "prefix \\\\ndemo suffix"
        val masked = "prefix \\*** suffix"
        val record = Executor(ActionHandler { type, _ ->
            if (type == "notify") throw ActionFailure(echoed)
            mapOf(echoed to listOf(echoed))
        }).run(doc, RunContext(event))

        assertEquals(mapOf(masked to listOf(masked)), record.steps.first().output)
        assertEquals(masked, record.errorMessage)
        assertEquals(listOf(masked), record.steps.last().attemptErrors)
    }

    @Test
    fun redactsWrappedBase64AndRepeatedPercentEncoding() {
        val mask = SecretMask().apply {
            add("ab?>")
            add("demo-key")
        }
        val echoes = listOf(
            "t=YWI%2FPg%3D%3D&x=1",
            "t=YWi%2fpg%3d%3d&x=1",
            """{"t":"YWI\/Pg=="}""",
            "%2564%2565%256D%256F%252D%256B%2565%2579",
        )
        assertEquals(listOf("t=***&x=1", "***", """{"t":"***"}""", "***"), echoes.map(mask::text))
        val unrelatedEscape = "t=YWi/pg==&x=%20"
        assertEquals(unrelatedEscape, mask.text(unrelatedEscape))
    }

    @Test
    fun redactsJsonWrappedEncodingsAndPercentWrappedJson() {
        val mask = SecretMask().apply {
            add("demo key")
            add("\ndemo\ttest")
        }
        val echoes = listOf(
            """prefix demo\u002520key suffix""",
            """prefix \\ndemo\\ttest suffix""",
            """prefix \\ndemo\ttest suffix""",
            "prefix %5Cndemo%5Cttest suffix",
        )
        assertEquals(listOf("prefix *** suffix", "prefix *** suffix", "prefix \\*** suffix", "***"),
            echoes.map(mask::text))
    }

    @Test
    fun redactionPreservesKnownSpansAndHidesUnmappedValuesCompletely() {
        val mask = SecretMask().apply { add("demo key") }
        assertEquals(listOf("prefix *** suffix", "prefix *** suffix", "***"), listOf(
            "prefix demo%20key suffix",
            "prefix demo%2520key suffix",
            "prefix demo%2520%256Bey suffix",
        ).map(mask::text))
    }

    @Test
    fun wrappedShortSecretMatchesOnlyTheWholeValue() {
        val mask = SecretMask().apply { add("😀éx") }
        val wrapped = "%38%4A%2B%59%67%4D%4F%70%65%41%3D%3D"
        assertEquals("***", mask.text(wrapped))
        assertEquals("prefix $wrapped suffix", mask.text("prefix $wrapped suffix"))
    }

    @Test
    fun redactionStopsAtThreePercentLayersAndDoesNotDecodeCompositeBase64() {
        val mask = SecretMask().apply { add("demo-key") }
        val threeLayers = "%252564%252565%25256D%25256F%25252D%25256B%252565%252579"
        val fourLayers = threeLayers.replace("%", "%25")
        val basicAuth = Base64.getEncoder().encodeToString("user:demo-key".toByteArray())
        assertEquals(listOf("***", fourLayers, basicAuth), listOf(threeLayers, fourLayers, basicAuth).map(mask::text))
    }

    @Test
    fun urlEncodingUsesTheAndroid26MethodSignature() {
        val output = StringWriter()
        val javap = ToolProvider.findFirst("javap").orElseThrow()
        val engineClasses = java.io.File(SecretMask::class.java.protectionDomain.codeSource.location.toURI())
        PrintWriter(output).use { writer ->
            assertEquals(0, javap.run(writer, writer, "-c", "-p", "-classpath", engineClasses.path, SecretMask::class.java.name))
        }
        val calls = output.toString()
        assertContains(calls, "URLEncoder.encode:(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;")
        assertFalse("URLEncoder.encode:(Ljava/lang/String;Ljava/nio/charset/Charset;)" in calls)
    }

    @Test
    fun masksLongNearMatchesWithinTwoSeconds() {
        val mask = SecretMask().apply {
            add("a".repeat(32_000) + "b")
            add("a".repeat(17_000) + "c")
            add("finish-token")
        }
        val input = "\\" + "a".repeat(256_000) + "finish-token"
        val (recorded, elapsed) = measureTimedValue { mask.text(input) }
        assertTrue(elapsed < 2.seconds, "Masking took $elapsed")
        assertEquals("\\" + "a".repeat(8_191) + "… [247812 characters dropped]", recorded)

        mask.add("\nfinish-token")
        val overlappingEscape = "\\\\" + "a".repeat(256_000) + "\\\\nfinish-token"
        val (escapedRecord, escapedElapsed) = measureTimedValue { mask.text(overlappingEscape) }
        assertTrue(escapedElapsed < 2.seconds, "Masking overlapping JSON starts took $escapedElapsed")
        assertEquals("\\\\" + "a".repeat(8_190) + "… [247814 characters dropped]", escapedRecord)
    }

    @Test
    fun recordLimitsKeepWholeMasksAndLeaveLiveValuesIntact() = runTest {
        val doc = macro("""
            vars:
              token: {type: string, default: demo-key, secret: true}
            do:
              - http.request: {url: 'https://example.com', body: '{{trigger.payload}}', save_as: response}
              - log: {message: '{{response.payload.late}}'}
              - notify: {title: test, text: fail}
        """)
        val message = "x".repeat(8_190) + "demo-key" + "tail"
        val values = List(203) { if (it == 0) message else it }
        val payload = linkedMapOf<String, Any?>("list" to values, "… [3 entries dropped]" to "existing")
        repeat(200) { payload["entry-$it"] = it }
        payload["late"] = message
        val record = Executor(ActionHandler { type, params ->
            if (type == "notify") throw ActionFailure(message)
            assertEquals(payload, params["body"])
            mapOf("payload" to payload)
        }).run(doc, RunContext(event.copy(values = mapOf("payload" to payload))))

        val expected = "x".repeat(8_190) + "***… [4 characters dropped]"
        val fields = assertIs<Map<*, *>>(record.steps.first().input["body"])
        assertEquals(fields, record.steps.first().output["payload"])
        assertEquals(201, fields.size)
        assertEquals("existing", fields["… [3 entries dropped]"])
        assertEquals("… [3 entries dropped]#2", fields.entries.last().key)
        assertEquals(3, fields.entries.last().value)
        assertEquals(197, fields["entry-197"])
        assertFalse("entry-198" in fields)
        assertFalse("late" in fields)
        val list = assertIs<List<*>>(fields["list"])
        assertEquals(201, list.size)
        assertEquals(expected, list.first())
        assertEquals(199, list[199])
        assertEquals("… [3 entries dropped]", list.last())
        assertEquals(expected, record.steps[1].output["message"])
        assertEquals(expected, record.errorMessage)
        assertEquals(listOf(expected), record.steps.last().attemptErrors)
        assertFalse("demo-key" in record.toString())
    }

    @Test
    fun laterMutationOfHandlerOutputCannotRewriteAnEarlierRecordOrSaveAs() = runTest {
        val original = mutableMapOf("status" to "before")
        val doc = macro("""
            do:
              - http.request: {url: 'https://example.com', save_as: response}
              - notify: {title: test, text: mutate}
              - log: {message: '{{response.payload.status}}'}
        """)
        val executor = Executor(ActionHandler { type, _ ->
            if (type == "http.request") mapOf("payload" to original)
            else {
                original["status"] = "after"
                emptyMap()
            }
        })
        val result = executor.run(doc, RunContext(event))
        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(mapOf("payload" to mapOf("status" to "before")), result.steps.first().output)
        assertEquals("before", result.steps.last().output["message"])
    }

    @Test
    fun secretsAssignedDuringTheRunAreRedactedFromEarlierRecordsToo() = runTest {
        val doc = macro("""
            vars:
              token: {type: string, secret: true}
            do:
              - log: {message: '{{trigger.text}}'}
              - var.set: {name: token, value: '{{trigger.text}}'}
              - log: {message: 'secret {{vars.token}}'}
        """)
        val secret = "assigned-credential"
        val result = Executor().run(doc, RunContext(TriggerEvent("manual", mapOf("text" to secret))))
        assertEquals(RunStatus.SUCCESS, result.status)
        assertFalse(secret in result.toString())
        assertEquals("***", result.steps.first().output["message"])
        assertEquals("secret ***", result.steps.last().output["message"])
    }

    @Test
    fun secretCollectionsAreRejectedBeforeAnyHandlerRuns() = runTest {
        val document = macro("""
            vars:
              auth: {type: map, secret: true}
            do:
              - http.request: {url: 'https://example.com', body: '{{vars.auth}}'}
              - log: {message: 'auth {{vars.auth}} includes {{vars.auth.key}}'}
        """)
        val privateValue = mapOf("key" to "private-value")
        var dispatched = false
        val executor = Executor(ActionHandler { _, _ -> dispatched = true; emptyMap() })
        val result = executor.run(document, RunContext(event, variables = mapOf("auth" to privateValue)))
        assertEquals(RunStatus.FAILED, result.status)
        assertContains(result.errorMessage.orEmpty(), "vars.auth")
        assertTrue(result.steps.isEmpty())
        assertFalse(dispatched)
    }

    @Test
    fun encodedSecretFormsAreRedactedInValuesAndErrors() = runTest {
        val secret = "😀 \"\n"
        val forms = listOf(
            secret, "😀 \\\"\\n",
            "\\uD83D\\ude00 \\u0022\\u000a", "😀 \\u0022\\n",
            "%F0%9F%98%80%20%22%0A", "%F0%9F%98%80+%22%0A",
            "%F0%9f%98%80%20%22%0a",
            "8J+YgCAiCg==", "8J+YgCAiCg", "8J-YgCAiCg==", "8J-YgCAiCg",
        )
        val messages = forms.map { "prefix $it suffix" }
        val doc = macro("""
            do:
              - http.request: {url: 'https://example.com', body: '{{trigger.payload}}', headers: '{{trigger.headers}}'}
              - notify: {title: test, text: fail}
        """).copy(variables = listOf(VarDecl("token", "string", secret, secret = true)))
        val record = Executor(ActionHandler { type, _ ->
            if (type == "notify") throw ActionFailure(messages.joinToString("|"))
            mapOf("nested" to mapOf("messages" to messages, "keys" to messages.associateWith { "public" }))
        }).run(doc, RunContext(event.copy(values = mapOf(
            "payload" to messages, "headers" to messages.associateWith { "public" },
        ))))

        val masked = List(forms.size) { "prefix *** suffix" }
        assertEquals(RunStatus.FAILED, record.status)
        assertEquals(masked, record.steps.first().input["body"])
        val keys = masked.indices.associate { index ->
            val suffix = if (index == 0) "" else "#${index + 1}"
            "${masked[index]}$suffix" to "public"
        }
        assertEquals(mapOf("nested" to mapOf("messages" to masked, "keys" to keys)), record.steps.first().output)
        assertEquals(keys, record.steps.first().input["headers"])
        for (form in forms) assertFalse(form in record.toString())
        assertEquals(masked.joinToString("|"), record.errorMessage)
        assertEquals(listOf(record.errorMessage), record.steps.last().attemptErrors)
    }

    @Test
    fun shortSecretsMaskOnlyWholeValuesAndNeverStructuralFields() = runTest {
        val doc = macro("""
            vars:
              token: {type: string, default: o, secret: true}
              path: {type: string, default: 'do[0]', secret: true}
              kind: {type: string, default: notify, secret: true}
            do:
              - notify: {title: o, text: log}
        """, id = "demo").let { it.copy(metadata = it.metadata.copy(version = "o")) }
        val record = Executor(ActionHandler { _, _ ->
            mapOf("o" to listOf("o", "log", "bw==", "encoded bw==", "do[0]", "notify"))
        }).run(doc, RunContext(TriggerEvent("o"), runId = "o"))

        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(listOf("o", "demo", "o", "o"), listOf(record.id, record.macroId, record.macroVersion, record.triggerType))
        val step = record.steps.single()
        assertEquals("do[0]", step.path)
        assertEquals("notify", step.typeId)
        assertEquals(mapOf("title" to "***", "text" to "log"), step.input)
        assertEquals(mapOf("***" to listOf("***", "log", "***", "encoded bw==", "***", "***")), step.output)
    }

    @Test
    fun emptySecretLeavesEmptyStringsUnchanged() = runTest {
        val doc = macro("""
            vars:
              token: {type: string, default: '', secret: true}
            do:
              - log: {message: '{{vars.token}}'}
        """)
        val record = Executor().run(doc, RunContext(event))

        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(mapOf("message" to ""), record.steps.single().input)
        assertEquals(mapOf("message" to ""), record.steps.single().output)
    }

    @Test
    fun invalidResolvedRangeAndEnumFailBeforeActionDispatch() = runTest {
        val doc = macro("""
            do:
              - volume.set: {level: '{{trigger.level}}', continue_on_error: true}
              - ringer.set: {mode: '{{trigger.mode}}'}
        """)
        var dispatched = false
        val record = Executor(ActionHandler { _, _ -> dispatched = true; emptyMap() })
            .run(doc, RunContext(event.copy(values = mapOf("level" to -1L, "mode" to "nonsense"))))

        assertEquals(RunStatus.FAILED, record.status)
        assertFalse(dispatched)
        assertEquals(listOf(StepStatus.FAILED, StepStatus.FAILED), record.steps.map { it.status })
        assertContains(record.steps.first().errorMessage.orEmpty(), "level")
        assertContains(record.steps.first().errorMessage.orEmpty(), "0")
        assertContains(record.steps.last().errorMessage.orEmpty(), "mode")
        assertContains(record.steps.last().errorMessage.orEmpty(), "vibrate")
    }

    @Test
    fun waitResolvesADurationFromAVariable() = runTest {
        val document = macro("""
            vars:
              pause: {type: string, default: 20ms}
            do:
              - wait: {for: '{{vars.pause}}'}
        """)
        val result = Executor().run(document, RunContext(event))
        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(mapOf("for" to "20ms"), result.steps.single().input)
        assertEquals(20L, testScheduler.currentTime)
    }

    @Test
    fun unsetSecretFailsBeforeAnExternalActionIsDispatched() = runTest {
        val doc = macro("""
            vars:
              token: {type: string, secret: true}
            do:
              - notify: {title: test, text: 'token {{vars.token}}'}
        """)
        var dispatched = false
        val executor = Executor(ActionHandler { _, _ -> dispatched = true; emptyMap() })
        val result = executor.run(doc, RunContext(event))
        assertEquals(RunStatus.FAILED, result.status)
        assertFalse(dispatched)
        assertContains(result.steps.single().errorMessage.orEmpty(), "vars.token")
    }

    @Test
    fun builtInIdsNeverReachThePlatformHandlers() = runTest {
        val document = macro("""
            vars:
              x: {type: string, default: a}
            if:
              - expr: {cond: "1 == 1"}
              - var.equals: {name: x, value: a}
            do:
              - var.set: {name: x, value: b}
              - log: {message: hi}
              - wait: {for: 1ms}
        """, "builtin-only")
        val executor = Executor(
            ActionHandler { id, _ -> error("handler called for $id") },
            ConditionProbe { id, _ -> error("probe called for $id") },
        )
        assertEquals(RunStatus.SUCCESS, executor.run(document, RunContext(event)).status)
        assertEquals(setOf("var.set", "log", "wait"), BuiltIns.actions)
        assertEquals(setOf("expr", "var.equals"), BuiltIns.conditions)
    }

    @Test
    fun idsOutsideBuiltInsGoToThePlatformHandlers() = runTest {
        val seenActions = mutableListOf<String>()
        val seenConditions = mutableListOf<String>()
        val document = macro("""
            if:
              - power.is_charging: {}
            do:
              - notify: {title: t, text: x}
              - log: {message: hi}
        """, "platform")
        val executor = Executor(
            ActionHandler { id, _ -> seenActions += id; emptyMap() },
            ConditionProbe { id, _ -> seenConditions += id; true },
        )
        assertEquals(RunStatus.SUCCESS, executor.run(document, RunContext(event)).status)
        assertEquals(listOf("notify"), seenActions)
        assertEquals(listOf("power.is_charging"), seenConditions)
        assertEquals(emptySet(), seenActions.toSet() intersect BuiltIns.actions)
    }

    @Test
    fun smsSendIsNeverRetriedAndGetsTheStepTimeoutButAnotherActionStillRetries() = runTest {
        val document = macro("""
            do:
              - sms.send:
                  to: '+821012345678'
                  text: hi
                  retry: {max: 3}
                  timeout: 5s
        """)
        var attempts = 0
        var timeout: Any? = null
        val result = Executor(ActionHandler { _, params -> attempts++; timeout = params["timeout"]; throw ActionFailure("unknown") })
            .run(document, RunContext(event))
        assertEquals(RunStatus.FAILED, result.status)
        assertEquals(1, attempts)
        assertEquals(5_000L, timeout)

        var notifyAttempts = 0
        Executor(ActionHandler { _, _ -> notifyAttempts++; throw ActionFailure("no") })
            .run(macro("do:\n  - notify:\n      title: t\n      text: x\n      retry: {max: 2}"), RunContext(event))
        assertEquals(3, notifyAttempts)
    }

    @Test
    fun smsSendWithRetryGetsAValidatorWarning() {
        val document = macro("do:\n  - sms.send:\n      to: '+821012345678'\n      text: hi\n      retry: {max: 2}")
        val issues = MacroValidator.validate(document)
        assertTrue(issues.any { it.severity == app.dalkak.engine.validate.Severity.WARNING && it.path.endsWith("retry") })
        assertTrue(issues.none { it.severity == app.dalkak.engine.validate.Severity.ERROR })
    }

    private fun smsMacro(whenClause: String, steps: String = "do:\n  - sms.send: {to: '+821012345678', text: hi}") =
        parse("dalkak: 1\nid: echo\nname: Test\nversion: 1.0.0\nwhen: $whenClause\n$steps")

    private fun loopWarnings(document: MacroDoc) = MacroValidator.validate(document).filter {
        it.severity == app.dalkak.engine.validate.Severity.WARNING && "주고받기" in it.message
    }

    @Test
    fun aMacroThatAnswersAnyMessageWithAMessageGetsALoopWarning() {
        assertEquals(listOf("when[0]"), loopWarnings(smsMacro("[{sms.received: {}}]")).map { it.path })
        assertEquals(listOf("when[0]"), loopWarnings(smsMacro("[{sms.received: {from: '  '}}]")).map { it.path })
        // The send may be nested or in on_error.
        val nested = "do:\n  - if:\n      cond: 'true'\n      then:\n        - sms.send: {to: '+821012345678', text: hi}"
        assertEquals(1, loopWarnings(smsMacro("[{sms.received: {}}]", nested)).size)
        assertTrue(MacroValidator.validate(smsMacro("[{sms.received: {}}]")).none { it.severity == app.dalkak.engine.validate.Severity.ERROR })
    }

    @Test
    fun aNamedSenderOrAnotherTriggerOrNoSendGetsNoLoopWarning() {
        assertTrue(loopWarnings(smsMacro("[{sms.received: {from: '010-1234-5678'}}]")).isEmpty())
        assertTrue(loopWarnings(smsMacro("[{manual: {}}]")).isEmpty())
        assertTrue(loopWarnings(smsMacro("[{sms.received: {}}]", "do:\n  - log: {message: x}")).isEmpty())
    }

    @Test
    fun smsSendLearnsWhichMacroStartedTheRunButAnotherActionDoesNot() = runTest {
        val seen = mutableMapOf<String, Any?>()
        Executor(ActionHandler { type, params -> seen[type] = params["macro_id"]; emptyMap() })
            .run(macro("do:\n  - sms.send: {to: '+821012345678', text: hi}\n  - log: {message: x}", id = "root-id"), RunContext(event))
        assertEquals("root-id", seen["sms.send"])
        assertEquals(null, seen["log"])
    }

    private fun macro(body: String, id: String = "test-macro"): MacroDoc =
        parse("dalkak: 1\nid: $id\nname: Test\nversion: 1.0.0\nwhen: [{manual: {}}]\n" + body.trimIndent())

    private fun parse(yaml: String): MacroDoc {
        val result = MacroParser().parse(yaml)
        return assertIs<ParseResult.Success>(result, result.toString()).document
    }
}
