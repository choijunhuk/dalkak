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
            Step.Wait("1d"),
        )).copy(positions = mapOf("do[0].timeout" to position))
        val issues = MacroValidator.validate(doc)
        assertEquals(setOf("do[0].timeout", "do[0].retry.max", "do[0].retry.backoff", "do[1].for"), issues.map { it.path }.toSet())
        assertEquals(position, issues.single { it.path == "do[0].timeout" }.position)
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
            Step.Action("log", mapOf("message" to "{{result.value}}")),
        )))
        assertEquals("do[1].message", issues.single().path)
    }

    @Test
    fun saveAsFromBothBranchesCanBeRead() {
        val save = Step.Action("log", mapOf("message" to "x"), StepOptions(saveAs = "result"))
        val issues = MacroValidator.validate(document(steps = listOf(
            Step.If("true == true", listOf(save), listOf(save)),
            Step.Action("log", mapOf("message" to "{{result.value}}")),
        )))
        assertTrue(issues.isEmpty(), issues.toString())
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
    fun explicitNullAnyAndLiteralVariableDefaultsAreValid() {
        val doc = document(
            variables = listOf(VarDecl("text", "String", default = "{{unresolved.literal}}")),
            steps = listOf(Step.Action("var.set", mapOf("name" to "text", "value" to null))),
        )
        assertTrue(MacroValidator.validate(doc).isEmpty())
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
}
