package app.dalkak.engine.validate

import app.dalkak.engine.model.Condition
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.RetryPolicy
import app.dalkak.engine.model.SourcePosition
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.model.VarDecl
import app.dalkak.engine.registry.Risk
import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.MacroLookup
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MacroValidatorTest {
    private fun document(
        id: String = "demo",
        steps: List<Step> = listOf(Step.Action("log", mapOf("message" to "ok"))),
        variables: List<VarDecl> = emptyList(),
        conditions: List<Condition> = emptyList(),
        triggers: List<Trigger> = listOf(Trigger("manual")),
        onError: List<Step> = emptyList(),
    ) = MacroDoc(MacroMetadata(id, "Demo", "1.0.0"), variables, triggers, conditions, steps, onError)

    @Test
    fun invalidIdentityAndEmptyListsAreReported() {
        val issues = MacroValidator.validate(document(id = "Bad_ID", triggers = emptyList(), steps = emptyList()))
        assertEquals(setOf("id", "when", "do"), issues.map { it.path }.toSet())
        assertTrue(issues.all { it.severity == Severity.ERROR })
    }

    @Test
    fun macroIdLongerThanSixtyFourCharactersIsRejected() {
        val valid = "a".repeat(64)
        assertTrue(MacroValidator.validate(document(id = valid)).isEmpty())
        val issue = MacroValidator.validate(document(id = valid + "a")).single()
        assertEquals("id", issue.path)
        assertEquals(Severity.ERROR, issue.severity)
        assertEquals("do[0].macro", MacroValidator.validate(document(steps = listOf(Step.Call(valid + "a")))).single().path)
    }

    @Test
    fun credentialLiteralsWarnOnlyWhenASecretVariableIsAbsent() {
        val doc = document(
            variables = listOf(VarDecl("token", "string", "long-secret", secret = true), VarDecl("plain", "string", "visible")),
            steps = listOf(
                Step.Action("http.request", mapOf("url" to "https://example.com/?api_key=literal", "headers" to mapOf("Authorization" to "Bearer plain"))),
                Step.Action("http.request", mapOf("url" to "https://example.com/?access_token={{vars.plain}}", "headers" to mapOf("Cookie" to "{{vars.plain}}"))),
                Step.Action("http.request", mapOf("url" to "https://example.com/?access_token={{vars.token}}", "headers" to mapOf("X-Auth-Token" to "Bearer {{vars.token}}"))),
                Step.Action("http.request", mapOf("url" to "https://example.com/#section?api_key=not-a-query")),
            ),
        )
        val issues = MacroValidator.validate(doc)
        assertEquals(setOf("do[0].url", "do[0].headers.Authorization", "do[1].url", "do[1].headers.Cookie"), issues.map { it.path }.toSet())
        assertTrue(issues.all { it.severity == Severity.WARNING && "secret: true" in it.message })
        assertTrue(issues.none { "literal" in it.message || "plain" in it.message })
    }

    @Test
    fun credentialNameVariantsAreRecognizedCaseInsensitively() {
        val headers = listOf("authorization", "Proxy-Authorization", "Cookie", "X-Api-Key", "X-Auth-Token", "X-SECRET-Value", "Password-Hint")
            .associateWith { "credential" }
        val doc = document(steps = listOf(Step.Action("http.request", mapOf(
            "url" to "https://example.com/?pa%73sword=credential&safe=visible",
            "headers" to headers + ("X-Trace" to "visible"),
        ))))
        val paths = MacroValidator.validate(doc).map { it.path }.toSet()
        assertEquals(headers.keys.map { "do[0].headers.$it" }.toSet() + "do[0].url", paths)
    }

    @Test
    fun nonBreakingSpaceUsesTheSameTemplateWhitespaceRule() {
        val doc = document(
            variables = listOf(VarDecl("limit", "integer", 50L)),
            conditions = listOf(Condition("battery.above", mapOf("percent" to "{{\u00a0vars.limit\u00a0}}"))),
        )
        assertTrue(MacroValidator.validate(doc).isEmpty())
    }

    @Test
    fun unsupportedHttpMethodFailsValidation() {
        val doc = document(steps = listOf(
            Step.Action("http.request", mapOf("method" to "REPORT", "url" to "https://example.com")),
            Step.Action("http.request", mapOf("method" to "POST", "url" to "https://example.com")),
            Step.Action("http.request", mapOf("method" to "PATCH", "url" to "https://example.com")),
        ))
        assertEquals(listOf("do[0].method"), MacroValidator.validate(doc).map { it.path })
    }

    @Test
    fun unknownTypesMissingAndWrongParametersAreReportedAtTheirPaths() {
        val issues = MacroValidator.validate(document(
            triggers = listOf(Trigger("unknown.trigger")),
            conditions = listOf(Condition("battery.above", mapOf("percent" to "five"))),
            steps = listOf(
                Step.Action("http.request"),
                Step.Action("missing.action"),
                Step.Action("notify", mapOf("title" to "hello", "text" to "world", "extra" to 1)),
            ),
        ))
        assertEquals(
            setOf("when[0]", "if[0].percent", "do[0].url", "do[1]", "do[2].extra"),
            issues.map { it.path }.toSet(),
        )
    }

    @Test
    fun durationAndRetryErrorsKeepFieldPosition() {
        val position = SourcePosition(15, 9)
        val doc = document(steps = listOf(
            Step.Action("log", mapOf("message" to "ok"), StepOptions(timeout = "0s", retry = RetryPolicy(-1, "oops"))),
            Step.Action("wait", mapOf("for" to "1d")),
        )).copy(positions = mapOf("do[0].timeout" to position))
        val issues = MacroValidator.validate(doc)
        assertEquals(setOf("do[0].timeout", "do[0].retry.max", "do[0].retry.backoff", "do[1].for"), issues.map { it.path }.toSet())
        assertEquals(position, issues.single { it.path == "do[0].timeout" }.position)
    }

    @Test
    fun retryLimitsRejectElevenRetriesAndBackoffOverOneHour() {
        val doc = document(steps = listOf(
            Step.Action("log", mapOf("message" to "ok"), StepOptions(retry = RetryPolicy(11, "1h"))),
            Step.Action("log", mapOf("message" to "ok"), StepOptions(retry = RetryPolicy(10, "3600001ms"))),
        ))
        val issues = MacroValidator.validate(doc)
        assertEquals(listOf("do[0].retry.max", "do[1].retry.backoff"), issues.map { it.path })
        assertTrue(issues.all { it.severity == Severity.ERROR })
        assertTrue(MacroValidator.validate(document(steps = listOf(
            Step.Action("log", mapOf("message" to "ok"), StepOptions(retry = RetryPolicy(10, "1h"))),
        ))).isEmpty())
    }

    @Test
    fun exactTemplatePassesTypedParameterValidation() {
        val condition = Condition("battery.above", mapOf("percent" to "{{ vars.limit }}"))
        val doc = document(conditions = listOf(condition), variables = listOf(VarDecl("limit", "integer", 50L)))
        assertTrue(MacroValidator.validate(doc).isEmpty())
        val mixed = doc.copy(conditions = listOf(condition.copy(parameters = mapOf("percent" to "{{ vars.limit }} extra"))))
        assertTrue(MacroValidator.validate(mixed).any { it.path == "if[0].percent" && it.severity == Severity.ERROR })
    }

    @Test
    fun futureAndUndeclaredReferencesAreReported() {
        val issues = MacroValidator.validate(document(steps = listOf(
            Step.Action("log", mapOf("message" to "{{later.id}} {{vars.absent}}")),
            Step.Action("http.request", mapOf("url" to "https://example.com"), StepOptions(saveAs = "later")),
        )))
        assertEquals(listOf("do[0].message", "do[0].message"), issues.map { it.path })
        assertTrue(issues.any { "absent" in it.message })
        assertTrue(issues.any { "later" in it.message })
    }

    @Test
    fun saveAsInOneBranchIsNotDefinitelyAvailable() {
        val issues = MacroValidator.validate(document(steps = listOf(
            Step.If("true == true", listOf(Step.Action("log", mapOf("message" to "x"), StepOptions(saveAs = "result")))),
            Step.Action("log", mapOf("message" to "{{result.message}}")),
        )))
        assertEquals("do[1].message", issues.single().path)
    }

    @Test
    fun saveAsFromBothBranchesCanBeRead() = runBlocking {
        val save = Step.Action("log", mapOf("message" to "x"), StepOptions(saveAs = "result"))
        val doc = document(steps = listOf(
            Step.If("true == true", listOf(save), listOf(save)),
            Step.Action("log", mapOf("message" to "{{result.message}}")),
        ))
        val issues = MacroValidator.validate(doc)
        assertTrue(issues.isEmpty(), issues.toString())
        val result = Executor().run(doc, RunContext(TriggerEvent("manual")))
        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals("x", result.steps.last().output["message"])
    }

    @Test
    fun selfCallRepeatAndVariableErrorsAreReported() {
        val issues = MacroValidator.validate(document(
            variables = listOf(VarDecl("count", "integer", default = "bad"), VarDecl("bad-name", "unknown")),
            steps = listOf(
                Step.Call("demo"),
                Step.Repeat(times = 10_001, steps = listOf(Step.Stop())),
                Step.Action("var.set", mapOf("name" to "missing", "value" to 3)),
                Step.Action("log", mapOf("message" to "ok"), StepOptions(saveAs = "vars")),
            ),
        ))
        assertEquals(
            setOf("vars.count.default", "vars.bad-name", "vars.bad-name.type", "do[0].macro", "do[1].times", "do[2].name", "do[3].save_as"),
            issues.map { it.path }.toSet(),
        )
    }

    @Test
    fun explicitNullVarSetIsRejectedForStringVariable() {
        val doc = document(
            variables = listOf(VarDecl("text", "String", default = "{{unresolved.literal}}")),
            steps = listOf(Step.Action("var.set", mapOf("name" to "text", "value" to null))),
        )
        assertEquals("do[0].value", MacroValidator.validate(doc).single().path)
    }

    @Test
    fun secretRequiresStringAndShortDefaultWarns() {
        val doc = document(variables = listOf(
            VarDecl("number", "number", 987654.0, secret = true),
            VarDecl("short", "string", "o", secret = true),
            VarDecl("empty", "string", "", secret = true),
        ))
        val issues = MacroValidator.validate(doc)
        assertEquals(listOf("vars.number.secret", "vars.short.default", "vars.empty.default"), issues.map { it.path })
        assertEquals(listOf(Severity.ERROR, Severity.WARNING, Severity.WARNING), issues.map { it.severity })
        assertTrue(issues[1].message.contains("4"))
        assertTrue(issues[2].message.contains("마스킹되지"))
    }

    @Test
    fun literalVarSetChecksDeclaredTypeButReferencesStayDynamic() {
        val doc = document(
            variables = listOf(VarDecl("count", "integer"), VarDecl("text", "string")),
            steps = listOf(
                Step.Action("var.set", mapOf("name" to "count", "value" to "bad")),
                Step.Action("var.set", mapOf("name" to "text", "value" to 7)),
                Step.Action("var.set", mapOf("name" to "count", "value" to "{{vars.count}}")),
            ),
        )
        assertEquals(listOf("do[0].value", "do[1].value"), MacroValidator.validate(doc).map { it.path })
    }

    @Test
    fun registryLimitsRejectInvalidLiterals() {
        val doc = document(
            triggers = listOf(Trigger("battery.level", mapOf("percent" to 101))),
            conditions = listOf(Condition("battery.above", mapOf("percent" to -1))),
            steps = listOf(
                Step.Action("ringer.set", mapOf("mode" to "nonsense")),
                Step.Action("http.request", mapOf("method" to "BAD METHOD", "url" to "https://example.com")),
            ),
        )
        assertEquals(
            setOf("when[0].percent", "if[0].percent", "do[0].mode", "do[1].method"),
            MacroValidator.validate(doc).filter { it.severity == Severity.ERROR }.map { it.path }.toSet(),
        )
    }

    @Test
    fun registryLimitsCoverFixedSetsTimesAndNonNegativeVolume() {
        val doc = document(
            triggers = listOf(
                Trigger("manual", mapOf("source" to "unknown")),
                Trigger("time.at", mapOf("at" to "25:00")),
                Trigger("time.every", mapOf("interval" to "0ms")),
            ),
            conditions = listOf(
                Condition("day.of_week", mapOf("days" to listOf("funday"))),
                Condition("time.between", mapOf("start" to "12:60", "end" to "12:00")),
            ),
            steps = listOf(
                Step.Action("volume.set", mapOf("level" to -1, "stream" to "unknown")),
                Step.Action("settings.open_panel", mapOf("panel" to "unknown")),
            ),
        )
        assertEquals(setOf("when[0].source", "when[1].at", "when[2].interval", "if[0].days", "if[1].start",
            "do[0].level", "do[0].stream", "do[1].panel"), MacroValidator.validate(doc).map { it.path }.toSet())
    }

    @Test
    fun quotedTemplateInConditionWarnsWithoutSubstitution() {
        val doc = document(
            variables = listOf(VarDecl("v", "string", "hi")),
            conditions = listOf(Condition("expr", mapOf("cond" to "'{{vars.v}}' == 'hi'"))),
            steps = listOf(Step.If("'{{vars.v}}' == 'hi'", listOf(Step.Stop()))),
        )
        val issues = MacroValidator.validate(doc)
        assertEquals(listOf("if[0].cond", "do[0].cond"), issues.map { it.path })
        assertTrue(issues.all { it.severity == Severity.WARNING })
    }

    @Test
    fun knownBuiltInOutputFieldsAreChecked() {
        val doc = document(steps = listOf(
            Step.Action("log", mapOf("message" to "x"), StepOptions(saveAs = "logResult")),
            Step.Action("var.set", mapOf("name" to "text", "value" to "x"), StepOptions(saveAs = "setResult")),
            Step.Action("log", mapOf("message" to "{{logResult.value}} {{setResult.message}}")),
        ), variables = listOf(VarDecl("text", "string")))
        assertEquals(listOf("do[2].message", "do[2].message"), MacroValidator.validate(doc).map { it.path })
    }

    @Test
    fun optionalSavedOutputOverwriteNarrowsKnownFields() {
        val prior = Step.Action("log", mapOf("message" to "first"), StepOptions(saveAs = "saved"))
        val overwrite = Step.Action("var.set", mapOf("name" to "text", "value" to "second"),
            StepOptions(saveAs = "saved", continueOnError = true))
        val followup = Step.Action("log", mapOf("message" to "{{saved.message}}"))
        val retryDoc = document(variables = listOf(VarDecl("text", "string")),
            steps = listOf(prior, overwrite, followup))
        val loopDoc = retryDoc.copy(steps = listOf(prior,
            Step.Repeat(whileCondition = "{{vars.go}} == true", steps = listOf(overwrite.copy(
                options = overwrite.options.copy(continueOnError = false)))), followup),
            variables = listOf(VarDecl("text", "string"), VarDecl("go", "boolean", false)))
        assertEquals("do[2].message", MacroValidator.validate(retryDoc).single().path)
        assertEquals("do[2].message", MacroValidator.validate(loopDoc).single().path)
    }

    @Test
    fun templatedWeekdaysDeferEnumCheckButMixedNumericTemplateIsWrongType() {
        val doc = document(
            variables = listOf(VarDecl("day", "string", "monday")),
            conditions = listOf(
                Condition("day.of_week", mapOf("days" to listOf("{{vars.day}}"))),
                Condition("battery.above", mapOf("percent" to "prefix{{vars.day}}")),
            ),
        )
        val issue = MacroValidator.validate(doc).single()
        assertEquals("if[1].percent", issue.path)
        assertTrue(issue.message.contains("integer"), issue.message)
    }

    @Test
    fun templatedWeekdaysStillRejectOtherInvalidLiterals() {
        val doc = document(
            variables = listOf(VarDecl("day", "string", "monday")),
            conditions = listOf(Condition("day.of_week", mapOf("days" to listOf("{{vars.day}}", "funday")))),
        )
        assertEquals("if[0].days", MacroValidator.validate(doc).single().path)
    }

    @Test
    fun duplicateProgrammaticVariableNamesAreRejected() {
        val doc = document(variables = listOf(VarDecl("token", "string"), VarDecl("token", "string")))
        assertEquals("vars.token", MacroValidator.validate(doc).single().path)
    }

    @Test
    fun malformedExpressionsAndUnknownTopLevelKeysAreReported() {
        val expressionIssues = MacroValidator.validate(document(steps = listOf(Step.If("{{vars.x}} or (", listOf(Step.Stop())))))
        assertEquals("do[0].cond", expressionIssues.single().path)

        val yamlIssues = MacroValidator.validate("""
            dalkak: 1
            id: demo
            name: Demo
            version: 1.0.0
            when: [{manual: {}}]
            do: [{stop: {}}]
            surprise: true
        """.trimIndent())
        assertTrue(yamlIssues.any { it.path == "surprise" }, yamlIssues.toString())
    }

    @Test
    fun permissionAndRiskIncludeNestedErrorActions() {
        val doc = document(
            triggers = listOf(Trigger("notification.received")),
            steps = listOf(Step.If("true == true", listOf(Step.Action("notify", mapOf("title" to "x", "text" to "y"))))),
            onError = listOf(Step.Action("sms.send", mapOf("to" to "123", "text" to "oops"))),
        )
        assertEquals(setOf("notification-listener", "android.permission.POST_NOTIFICATIONS", "android.permission.SEND_SMS"), MacroValidator.permissions(doc))
        assertEquals(Risk.HIGH, MacroValidator.risk(doc))
    }

    @Test
    fun permissionLookupIncludesCalleesAndRejectsMissingOrCircularTargets(): Unit = runBlocking {
        val parent = document(steps = listOf(Step.Call("child")))
        val child = document(id = "child", steps = listOf(Step.Action("sms.send", mapOf("to" to "123", "text" to "hi"))))
        assertEquals(setOf("android.permission.SEND_SMS"), MacroValidator.permissions(parent, MacroLookup { if (it == "child") child else null }))
        assertEquals(Risk.HIGH, MacroValidator.risk(parent))
        assertFailsWith<IllegalArgumentException> { MacroValidator.permissions(parent, MacroLookup { null }) }
        assertFailsWith<IllegalArgumentException> { MacroValidator.permissions(parent, MacroLookup { document(id = "unexpected") }) }
        val cycle = child.copy(steps = listOf(Step.Call("demo")))
        assertFailsWith<IllegalArgumentException> {
            MacroValidator.permissions(parent, MacroLookup { if (it == "child") cycle else parent })
        }
    }

    @Test
    fun wifiSsidFilterAddsTheLocationPermission() {
        val trigger = Trigger("wifi.connected")
        val plain = document(triggers = listOf(trigger), steps = listOf(Step.Stop()))
        val filtered = plain.copy(triggers = listOf(trigger.copy(parameters = mapOf("ssid" to "office"))))
        assertEquals(setOf("android.permission.ACCESS_WIFI_STATE"), MacroValidator.permissions(plain))
        assertEquals(
            setOf("android.permission.ACCESS_WIFI_STATE", "android.permission.ACCESS_FINE_LOCATION"),
            MacroValidator.permissions(filtered),
        )
    }

    @Test
    fun exactReferenceMeansOneWholeReference() {
        assertTrue(MacroValidator.isExactReference("{{vars.x}}"))
        assertTrue(MacroValidator.isExactReference("{{ a.b }}"))
        assertTrue(!MacroValidator.isExactReference("{{a}} x {{b}}"))
        assertTrue(!MacroValidator.isExactReference("x {{a}}"))
        assertTrue(!MacroValidator.isExactReference("{{}}"))
        assertTrue(!MacroValidator.isExactReference("{{a b}}"))
    }

    private fun parsed(body: String): MacroDoc =
        (app.dalkak.engine.yaml.MacroParser().parse("dalkak: 1\nid: sample\nname: S\nversion: 1.0.0\n" + body.trimIndent() + "\n")
            as app.dalkak.engine.yaml.ParseResult.Success).document

    @Test
    fun namesOnlySetInOneBranchAreNotAvailableAfterTheIf() {
        val doc = parsed("""
            when: [{manual: {}}]
            do:
              - http.request: {url: "https://x", save_as: res}
              - if:
                  cond: "1 == 1"
                  then: [{log: {message: a, save_as: inner}}, {log: {message: b, save_as: both}}]
                  else: [{log: {message: c, save_as: both}}]
              - log: {message: later}
        """)
        assertEquals(emptyList(), MacroValidator.validate(doc).filter { it.severity == Severity.ERROR })
        val after = MacroValidator.availableOutputs(doc, "do[2]")!!
        assertEquals(setOf("res", "both"), after.keys)
        assertEquals(setOf("message"), after["both"])
        assertEquals(null, after["res"])
        assertEquals(setOf("res", "inner"), MacroValidator.availableOutputs(doc, "do[1].then[1]")!!.keys)
        assertEquals(setOf("res"), MacroValidator.availableOutputs(doc, "do[1].else[0]")!!.keys)
        assertEquals(null, MacroValidator.availableOutputs(doc, "do[9]"))
    }

    @Test
    fun namesSetAfterAStopAreStillOfferedToTheStepsBehindIt() {
        val doc = parsed("""
            when: [{manual: {}}]
            do:
              - log: {message: a, save_as: before}
              - stop: {}
              - log: {message: b, save_as: behind}
              - log: {message: c}
        """)
        assertEquals(setOf("before", "behind"), MacroValidator.availableOutputs(doc, "do[3]")!!.keys)
    }

    @Test
    fun issuesCarryACodeSoCallersNeedNotReadTheMessage() {
        val doc = parsed("""
            vars:
              n: {type: integer, default: x}
            when: []
            do:
              - repeat: {times: 99999, do: [{log: {message: a}}]}
              - http.request: {method: GET}
        """)
        val codes = MacroValidator.validate(doc).associate { it.path to it.code }
        assertEquals(IssueCode.WHEN_EMPTY, codes["when"])
        assertEquals(IssueCode.VARIABLE_DEFAULT_MISMATCH, codes["vars.n.default"])
        assertEquals(IssueCode.REPEAT_TIMES_RANGE, codes["do[0].times"])
        assertEquals(IssueCode.PARAM_REQUIRED, codes["do[1].url"])
        assertEquals("integer", MacroValidator.validate(doc).first { it.path == "vars.n.default" }.detail)
    }
}
