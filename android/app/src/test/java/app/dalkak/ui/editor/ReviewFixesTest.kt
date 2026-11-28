package app.dalkak.ui.editor

import app.dalkak.R
import app.dalkak.engine.model.Condition
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.model.VarDecl
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewFixesTest {
    private fun macroText(extra: String = "", name: String = "Sample", steps: String = "  - log: {message: hi}\n") =
        "dalkak: 1\nid: sample\nname: $name\nversion: 1.0.0\nwhen: [{manual: {}}]\n${extra}do:\n$steps"

    private fun parse(text: String) = (MacroParser().parse(text) as ParseResult.Success).document

    // 1
    @Test
    fun closingKeepsValidInputAndAsksOtherwise() {
        assertEquals(CloseAction.Close, closeAction(changed = false, valid = true))
        assertEquals(CloseAction.Close, closeAction(changed = false, valid = false))
        assertEquals(CloseAction.Apply, closeAction(changed = true, valid = true))
        assertEquals(CloseAction.Ask, closeAction(changed = true, valid = false))
    }

    // 2
    @Test
    fun codeEditsSurviveABlockEditMadeFromAnOlderParse() {
        // The sheet was opened on this parse ...
        val stale = parse(macroText(extra = "if:\n  - power.is_charging: {}\n"))
        // ... then the code tab changed the name and the text, before the sheet's apply.
        val typedInCode = macroText(name = "Typed in code", extra = "if:\n  - power.is_charging: {}\n")
        // The change is the one the sheet builds, applied through the function the screen calls.
        val change = applyItemParams(ItemId.TriggerAt(0), mapOf("source" to "widget"), null)
        assertEquals("manual", stale.triggers[0].typeId)
        val result = applyBlockEdit(typedInCode, change)
        assertTrue(result is BlockEditResult.Applied)
        val applied = parse((result as BlockEditResult.Applied).text)
        assertEquals("Typed in code", applied.metadata.name)
        assertEquals("widget", applied.triggers[0].parameters["source"])
        assertEquals(1, applied.conditions.size)
        assertEquals("Sample", stale.metadata.name)
        assertTrue(applyBlockEdit("not: [valid", change) is BlockEditResult.Rejected)
        // The target is gone from the text the code tab left: nothing is applied.
        val gone = applyBlockEdit(typedInCode, applyItemParams(ItemId.ConditionAt(3), emptyMap(), null))
        assertEquals(RejectReason.EditNoLongerFits, (gone as BlockEditResult.Rejected).reason)
    }

    // 3
    @Test
    fun emptyAndRepeatedKeysAreFieldErrors() {
        assertEquals(FieldValue.Unset, mapFromPairs(listOf("" to "", " " to "")))
        assertEquals(FieldValue.Value(mapOf("A" to "1")), mapFromPairs(listOf("A" to "1", "" to "")))
        assertEquals(FieldValue.Invalid(R.string.field_map_key_empty), mapFromPairs(listOf("A" to "1", "" to "x")))
        assertEquals(FieldValue.Invalid(R.string.field_map_key_duplicate), mapFromPairs(listOf("A" to "1", "A " to "2")))
        assertEquals(listOf(null, R.string.field_map_key_empty, R.string.field_map_key_duplicate, R.string.field_map_key_duplicate),
            mapRowErrors(listOf("A" to "1", "" to "x", "B" to "", "B" to "")))
    }

    // 4
    @Test
    fun repeatedVariableNamesAreFound() {
        assertEquals(setOf("a"), duplicateNames(listOf("a", "b", " a ", "")))
        assertEquals(emptySet<String>(), duplicateNames(listOf("a", "b", "", "")))
    }

    // 5
    @Test
    fun commentWarningIsConservative() {
        // A `#` inside a value in a text that is already canonical is not a comment.
        val canonical = MacroWriter().write(parse(macroText(steps = "  - log: {message: \"a # b\"}\n")))
        assertTrue("#" in canonical)
        assertFalse(commentsMayBeLost(canonical))
        assertFalse(commentsMayBeLost(macroText()))
        assertTrue(commentsMayBeLost(macroText() + "# note\n"))
        assertTrue(commentsMayBeLost(macroText().replace("hi}", "hi} # trailing")))
        // a quote at the start of a line inside a | block must not hide the comment after it
        val block = macroText(steps = "  - log:\n      message: |\n        \"quoted start\n  - log: {message: x} # real comment\n")
        assertTrue(commentsMayBeLost(block))
        // a value with an apostrophe in the middle, then a real comment
        assertTrue(commentsMayBeLost(macroText(name = "rock-'n-roll # c")))
        assertTrue(commentsMayBeLost("not: [valid # x"))
    }

    // 6
    @Test
    fun addSheetIgnoresPicksRightAfterOpening() {
        assertFalse(acceptsPick(1_000, 1_100))
        assertFalse(acceptsPick(1_000, 1_299))
        assertTrue(acceptsPick(1_000, 1_300))
    }

    // 7
    @Test
    fun renamingAVariableFixesEveryReference() {
        val doc = parse(
            "dalkak: 1\nid: sample\nname: S\nversion: 1.0.0\nvars:\n  old: {type: string}\n  old2: {type: string}\n" +
                "when: [{notification.received: {app: \"{{vars.old}}\"}}]\n" +
                "if:\n  - expr: {cond: \"{{vars.old}} == 1\"}\n  - var.equals: {name: old, value: \"{{ vars.old }}\"}\n" +
                "do:\n  - var.set: {name: old, value: \"x\"}\n  - http.request: {url: \"{{vars.old2}}/{{vars.old.a}}\", headers: {H: \"{{vars.old}}\"}, body: {list: [\"{{vars.old}}\", 1]}}\n" +
                "  - if: {cond: \"{{vars.old}} != 2\", then: [{log: {message: \"{{vars.old}}\"}}], else: [{repeat: {while: \"{{vars.old}} == 3\", do: [{call: {macro: other, args: {k: \"{{vars.old}}\"}}}]}}]}\n" +
                "on_error:\n  - log: {message: \"{{vars.old}}\"}\n",
        )
        val renamed = doc.renameVariableRefs(mapOf("old" to "fresh"))
        val text = MacroWriter().write(renamed)
        assertFalse(text, "vars.old}" in text || "vars.old " in text || "vars.old.a" in text || "{{vars.old}}" in text)
        assertTrue("{{vars.old2}}/{{vars.fresh.a}}" in text)
        assertEquals(0, renamed.countVariableUses("old"))
        assertEquals(1, renamed.countVariableUses("old2"))
        assertEquals(doc.countVariableUses("old"), renamed.countVariableUses("fresh"))
        assertEquals(13, doc.countVariableUses("old"))
        assertEquals(doc, doc.renameVariableRefs(mapOf("old" to "old")))
        val swapped = doc.renameVariableRefs(mapOf("old" to "old2", "old2" to "old"))
        assertEquals(1, swapped.countVariableUses("old"))
    }

    @Test
    fun variableRenamesPairOriginalAndNewNames() {
        val initial = listOf(VarDecl("a", "string"), VarDecl("b", "string"))
        assertEquals(mapOf("a" to "z"), variableRenames(initial, listOf(0 to " z ", 1 to "b", null to "new")))
        assertEquals(emptyMap<String, String>(), variableRenames(initial, listOf(0 to "a")))
    }

    // 8, 9
    @Test
    fun nonMapFragmentsAreRejectedWhereAMapIsNeeded() {
        assertEquals(FieldValue.Invalid(R.string.field_invalid_map), parseMapFragment("[1, 2]"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_map), parseMapFragment("hello"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_map), parseMapFragment("null"))
        assertEquals(FieldValue.Value(mapOf("a" to 1L)), parseMapFragment("{a: 1}"))
        assertEquals(FieldValue.Unset, parseMapFragment(" "))
    }

    @Test
    fun explicitNullStaysAndEmptyRemoves() {
        assertEquals(FieldValue.Value(null), parseFragment("null"))
        val params = mapOf("name" to "x").withField("value", FieldValue.Value(null))
        assertTrue(params.containsKey("value"))
        assertNull(params["value"])
        assertFalse(params.withField("value", FieldValue.Unset).containsKey("value"))
        assertEquals(params, params.withField("value", FieldValue.Invalid(R.string.field_invalid_yaml)))
        // a macro with that null passes the validator for var.equals
        val doc = MacroDoc(MacroMetadata("s", "S", "1.0.0"), listOf(VarDecl("x", "string")), listOf(Trigger("manual")),
            listOf(Condition("var.equals", params)), listOf(Step.Action("log", mapOf("message" to "m"))))
        assertEquals(emptyList<Any>(), MacroValidator.validate(doc).filter { it.path.startsWith("if") })
    }

    // 10
    @Test
    fun referenceRuleMatchesTheValidator() {
        assertTrue(isReference("{{a}}"))
        assertTrue(isReference(" {{ vars.n }} "))
        assertFalse(isReference("{{a}} x {{b}}"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_integer), parseField(ParameterType.INTEGER, "{{a}} x {{b}}"))
        assertEquals(FieldValue.Value("{{a}}"), parseField(ParameterType.INTEGER, "{{a}}"))
    }

    // 11
    @Test
    fun referencesInFragmentBoxesAreQuoted() {
        assertEquals("\"{{vars.x}}\"", fragmentRefInsert("[]", 1, 1, "{{vars.x}}"))
        assertEquals("{{vars.x}}", fragmentRefInsert("[\"\"]", 2, 2, "{{vars.x}}"))
        assertEquals("\"{{vars.x}}\"", fragmentRefInsert("", 0, 0, "{{vars.x}}"))
        val inserted = "[" + fragmentRefInsert("[]", 1, 1, "{{vars.x}}") + "]"
        assertEquals(FieldValue.Value(listOf("{{vars.x}}")), parseFragment(inserted))
    }

    // 14
    @Test
    fun blockTabShowsTheFormNameOfAParameter() {
        val doc = parse(macroText(steps = "  - http.request: {method: GET}\n"))
        val issue = MacroValidator.validate(doc).first { it.path == "do[0].url" }
        assertEquals("필수 파라미터가 없습니다: url", issue.message)
        assertEquals(app.dalkak.engine.validate.IssueCode.PARAM_REQUIRED, issue.code)
        assertEquals(BlockText(R.string.block_issue_required, listOf("요청 URL")), blockIssueText(issue, doc.definitionAt("do[0]")))
        assertNotNull(doc.definitionAt("do[0]"))
        assertEquals("manual", doc.definitionAt("when[0]")?.id)
        assertNull(doc.definitionAt("do[5]"))
    }

    @Test
    fun definitionLookupFollowsNestedPaths() {
        val doc = parse(macroText(steps = "  - if: {cond: \"1 == 1\", then: [{http.request: {}}], else: []}\n"))
        assertEquals("http.request", doc.definitionAt("do[0].then[0]")?.id)
        assertNull(doc.definitionAt("do[0]"))
    }

    // 16
    @Test
    fun runnableSetsAreTheHandlerTablesPlusBuiltIns() {
        // The id sets are the keys of the tables the handlers dispatch on (actions/Android*.kt), so
        // they cannot list an id the handler has no branch for.
        assertEquals(
            setOf(
                "notify", "http.request", "app.open", "url.open", "settings.open_panel", "clipboard.set", "flashlight.set",
                "volume.set", "ringer.set", "tts.speak", "macro.enable", "macro.disable", "vibrate",
            ) + if (app.dalkak.BuildConfig.IS_FULL) setOf("sms.send") else emptySet(),
            app.dalkak.actions.ANDROID_ACTION_IDS,
        )
        assertEquals(setOf("battery.above", "battery.below", "power.is_charging", "time.between", "day.of_week", "wifi.is_connected"),
            app.dalkak.actions.ANDROID_CONDITION_IDS)
        val runnable = Registry.definitions.filter { it.runsToday() }
        assertEquals(
            app.dalkak.actions.ANDROID_ACTION_IDS + app.dalkak.engine.run.BuiltIns.actions,
            runnable.filter { it.kind == Kind.ACTION }.map { it.id }.toSet(),
        )
        assertEquals(
            app.dalkak.actions.ANDROID_CONDITION_IDS + app.dalkak.engine.run.BuiltIns.conditions,
            runnable.filter { it.kind == Kind.CONDITION }.map { it.id }.toSet(),
        )
    }

    // 17
    @Test
    fun renameOnlyFollowsIdsTheAppMade() {
        fun meta(id: String, name: String) = MacroDoc(MacroMetadata(id, name, "1.0.0"))
        val existing = emptySet<String>()
        assertEquals("my-own", meta("my-own", "Old").rename("New Name", null, existing, false) { "zz" }.metadata.id)
        assertEquals("new-name", meta("old", "Old").rename("New Name", null, existing, false) { "zz" }.metadata.id)
        assertEquals("new-name", meta("macro-1a2b", "x").rename("New Name", null, existing, false) { "zz" }.metadata.id)
        assertEquals("another", meta("old-name", "Old Name").rename("Another", null, existing, false) { "zz" }.metadata.id)
        assertEquals("old-name-2", meta("old-name-2", "Old Name").rename("Old Name", null, setOf("old-name"), false) { "zz" }.metadata.id)
        assertTrue(followsName("macro-1a2b", "x"))
        assertTrue(followsName("old-name", "Old Name"))
        assertTrue(followsName("old-name-2", "Old Name"))
        assertFalse(followsName("my-own", "Old Name"))
    }
}
