package app.dalkak.ui.editor

import app.dalkak.engine.model.Condition
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.RetryPolicy
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.model.VarDecl
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.Severity
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MacroEditTest {
    private val meta = MacroMetadata("sample", "Sample", "1.0.0")
    private val root = StepList(Root.DO)
    private fun log(text: String) = Step.Action("log", mapOf("message" to text))

    /** What saving does: the text must parse back to the same model. */
    private fun assertRoundTrips(doc: MacroDoc) {
        val parsed = MacroParser().parse(MacroWriter().write(doc))
        assertTrue(parsed.toString(), parsed is ParseResult.Success)
        assertEquals(doc, (parsed as ParseResult.Success).document)
    }

    @Test
    fun editsStepsInsideNestedIfAndRepeat() {
        val a = log("a")
        val b = log("b")
        val c = log("c")
        var doc = MacroDoc(meta, steps = listOf(Step.If("{{vars.x}} == 1", emptyList()), Step.Repeat(times = 2, steps = emptyList())))
        val thenList = root.inside(0, Branch.THEN)
        doc = doc.insertStep(thenList, 0, a)!!.insertStep(thenList, 99, b)!!
        assertEquals(listOf(a, b), (doc.steps[0] as Step.If).thenSteps)

        val body = root.inside(1, Branch.BODY)
        doc = doc.insertStep(body, 0, Step.If("{{vars.y}} == 2", emptyList()))!!
        val deepElse = body.inside(0, Branch.ELSE)
        doc = doc.insertStep(deepElse, 0, c)!!
        assertEquals(c, doc.stepAt(StepRef(deepElse, 0)))
        assertEquals("do[1].do[0].else[0]", StepRef(deepElse, 0).path)
        assertRoundTrips(doc)

        doc = doc.moveStep(StepRef(thenList, 0), 1)!!
        assertEquals(listOf(b, a), (doc.steps[0] as Step.If).thenSteps)
        assertNull(doc.moveStep(StepRef(thenList, 0), -1))
        assertNull(doc.moveStep(StepRef(thenList, 1), 1))

        doc = doc.replaceStep(StepRef(deepElse, 0), log("changed"))!!
        assertEquals("changed", (doc.stepAt(StepRef(deepElse, 0)) as Step.Action).parameters["message"])
        doc = doc.removeStep(StepRef(thenList, 0))!!
        assertEquals(listOf(a), (doc.steps[0] as Step.If).thenSteps)
        doc = doc.removeStep(StepRef(deepElse, 0))!!
        assertTrue(doc.stepsAt(deepElse)!!.isEmpty())
        assertRoundTrips(doc)
    }

    @Test
    fun movingNeverCrossesListsAndTopLevelStepsReorder() {
        val doc = MacroDoc(meta, steps = listOf(log("1"), Step.If("x", listOf(log("in"))), log("3")), onError = listOf(log("e1"), log("e2")))
        val moved = doc.moveStep(StepRef(root, 2), -1)!!
        assertTrue(moved.steps[0] is Step.Action)
        assertTrue(moved.steps[1] is Step.Action)
        assertTrue(moved.steps[2] is Step.If)
        val errorMoved = doc.moveStep(StepRef(StepList(Root.ON_ERROR), 1), -1)!!
        assertEquals("e2", (errorMoved.onError[0] as Step.Action).parameters["message"])
        assertEquals(doc.steps, errorMoved.steps)
    }

    @Test
    fun missingTargetsReturnNull() {
        val doc = MacroDoc(meta, steps = listOf(log("1"), Step.If("x", emptyList())))
        assertNull(doc.stepsAt(root.inside(0, Branch.THEN)))
        assertNull(doc.stepsAt(root.inside(1, Branch.BODY)))
        assertNull(doc.stepsAt(root.inside(9, Branch.THEN)))
        assertNull(doc.insertStep(root.inside(0, Branch.THEN), 0, log("x")))
        assertNull(doc.removeStep(StepRef(root, 5)))
        assertNull(doc.replaceStep(StepRef(root, 5), log("x")))
        assertNull(doc.removeTrigger(0))
        assertNull(doc.replaceCondition(0, Condition("expr")))
    }

    @Test
    fun triggerAndConditionEditsKeepOrder() {
        var doc = MacroDoc(meta).addTrigger(Trigger("manual")).addTrigger(Trigger("power.connected"))
        doc = doc.addCondition(Condition("power.is_charging"))
        doc = doc.replaceTrigger(0, Trigger("time.at", mapOf("at" to "18:00")))!!.removeTrigger(1)!!
        assertEquals(listOf("time.at"), doc.triggers.map { it.typeId })
        assertEquals(doc.removeCondition(0), doc.remove(ItemId.ConditionAt(0)))
        assertTrue(doc.remove(ItemId.ConditionAt(0))!!.conditions.isEmpty())
    }

    @Test
    fun withParamSetsAndClears() {
        val params = mapOf("a" to 1L).withParam("b", "x")
        assertEquals(mapOf("a" to 1L, "b" to "x"), params)
        assertEquals(mapOf("a" to 1L), params.withParam("b", null))
    }

    /** The spec's example macro, built only with the editor's operations, equals the parsed file. */
    @Test
    fun boothDepositBuiltFromScratchEqualsTheSpecExample() {
        val expected = (MacroParser().parse(boothYaml()) as ParseResult.Success).document

        var doc = MacroDoc(MacroMetadata("macro-12345678", "새 매크로", "1.0.0"))
        doc = doc.rename("입금 알림 전달", "은행 입금 알림을 서버로 보낸다.", emptySet(), idLocked = false) { "unused" }
        assertEquals("macro-12345678", doc.metadata.id)
        doc = doc.withVariables(listOf(
            VarDecl("endpoint", "string", "https://example.com/deposit"),
            VarDecl("token", "string", null, secret = true),
        ))

        val notification = AddChoice.Item(Registry.find("notification.received", Kind.TRIGGER)!!)
        doc = doc.add(notification, root)!!.doc
        doc = doc.replaceTrigger(0, Trigger("notification.received",
            mapOf("app" to "com.shinhan.sbanking", "text_contains" to "입금")))!!

        val battery = AddChoice.Item(Registry.find("battery.above", Kind.CONDITION)!!)
        val addedCondition = doc.add(battery, root)!!
        assertEquals(ItemId.ConditionAt(0), addedCondition.id)
        doc = addedCondition.doc.replaceCondition(0, Condition("battery.above", mapOf("percent" to 5L)))!!

        val http = doc.add(AddChoice.Item(Registry.find("http.request", Kind.ACTION)!!), root)!!
        assertEquals("do[0]", http.id.path)
        doc = http.doc.replaceStep(StepRef(root, 0), Step.Action(
            "http.request",
            mapOf(
                "method" to "POST",
                "url" to "{{vars.endpoint}}",
                "headers" to mapOf("Authorization" to "Bearer {{vars.token}}"),
                "body" to mapOf("text" to "{{trigger.text}}", "at" to "{{run.started_at}}"),
            ),
            StepOptions(timeout = "15s", retry = RetryPolicy(3, "10s"), saveAs = "res"),
        ))!!

        val branch = doc.add(AddChoice.Control(ControlStep.If), root)!!
        doc = branch.doc.replaceStep(StepRef(root, 1), Step.If("{{res.status}} >= 400", emptyList()))!!
        val inThen = doc.add(AddChoice.Item(Registry.find("notify", Kind.ACTION)!!), root.inside(1, Branch.THEN))!!
        assertEquals("do[1].then[0]", inThen.id.path)
        doc = inThen.doc.replaceStep(StepRef(root.inside(1, Branch.THEN), 0),
            Step.Action("notify", mapOf("title" to "전달 실패", "text" to "서버 응답 {{res.status}}")))!!

        val onError = doc.add(AddChoice.Item(Registry.find("notify", Kind.ACTION)!!), StepList(Root.ON_ERROR))!!
        assertEquals("on_error[0]", onError.id.path)
        doc = onError.doc.replaceStep(StepRef(StepList(Root.ON_ERROR), 0),
            Step.Action("notify", mapOf("title" to "{{macro.name}} 실패", "text" to "{{error.message}}")))!!

        val text = MacroWriter().write(doc)
        val reparsed = (MacroParser().parse(text) as ParseResult.Success).document
        assertEquals(doc, reparsed)
        assertEquals(expected.copy(metadata = expected.metadata.copy(id = "macro-12345678")), reparsed)
        assertTrue(MacroValidator.validate(text).none { it.severity == Severity.ERROR })
    }

    @Test
    fun oneBlockEditLeavesTextThatParsesAndValidates() {
        val start = MacroDoc(meta, triggers = listOf(Trigger("manual")), steps = listOf(log("hi")))
        val edited = start.add(AddChoice.Item(Registry.find("notify", Kind.ACTION)!!), root)!!.doc
            .let { it.replaceStep(StepRef(root, 1), Step.Action("notify", mapOf("title" to "t", "text" to "x")))!! }
        val text = MacroWriter().write(edited)
        assertEquals(edited, (MacroParser().parse(text) as ParseResult.Success).document)
        assertTrue(MacroValidator.validate(text).isEmpty())
    }

    @Test
    fun renameLocksSavedIdAndDerivesNewOnes() {
        val doc = MacroDoc(MacroMetadata("macro-1a2b3c4d", "새 매크로", "1.0.0"))
        assertEquals("wifi", doc.rename("WiFi 끄기", "  ", emptySet(), false) { "zz" }.metadata.id)
        assertNull(doc.rename("WiFi 끄기", "  ", emptySet(), false) { "zz" }.metadata.description)
        assertEquals("macro-1a2b3c4d", doc.rename("입금 알림", null, emptySet(), false) { "zz" }.metadata.id)
        assertEquals("macro-1a2b3c4d", doc.rename("WiFi 끄기", "d", emptySet(), true) { "zz" }.metadata.id)
        assertEquals("d", doc.rename("WiFi 끄기", "d", emptySet(), true) { "zz" }.metadata.description)
    }

    @Test
    fun idRuleHandlesSymbolsCollisionsAndLength() {
        val random = { "abcd1234" }
        assertEquals("hello-world", idFromName("Hello, World!!", emptySet(), "x", random))
        assertEquals("macro-abcd1234", idFromName("가나다", emptySet(), "custom-id", random))
        assertEquals("macro-0f0f", idFromName("가나다", emptySet(), "macro-0f0f", random))
        assertEquals("wifi-2", idFromName("wifi", setOf("wifi"), "x", random))
        assertEquals("wifi-3", idFromName("wifi", setOf("wifi", "wifi-2"), "x", random))
        val long = idFromName("a".repeat(100), emptySet(), "x", random)
        assertTrue(long.length <= 64)
        assertTrue(Regex("[a-z0-9]+(?:-[a-z0-9]+)*").matches(idFromName("  --A__B--  ", emptySet(), "x", random)))
        assertEquals("a-b", idFromName("  --A__B--  ", emptySet(), "x", random))
    }

    private fun boothYaml(): String {
        val start = generateSequence(File(".").absoluteFile) { it.parentFile }
            .first { File(it, "engine/src/test/resources/booth-deposit.yaml").isFile }
        return File(start, "engine/src/test/resources/booth-deposit.yaml").readText()
    }
}
