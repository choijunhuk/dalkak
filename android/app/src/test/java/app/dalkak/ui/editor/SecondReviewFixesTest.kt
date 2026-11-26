package app.dalkak.ui.editor

import app.dalkak.R
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.VarDecl
import app.dalkak.engine.validate.IssueCode
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.Severity
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One test per item of the second review. The inputs are the ones the review gave. */
class SecondReviewFixesTest {
    private fun macroText(extra: String = "", name: String = "Sample", steps: String = "  - log: {message: hi}\n") =
        "dalkak: 1\nid: sample\nname: $name\nversion: 1.0.0\nwhen: [{manual: {}}]\n${extra}do:\n$steps"

    private fun parse(text: String): MacroDoc = (MacroParser().parse(text) as ParseResult.Success).document

    // 1
    @Test
    fun anEscapedHashInAValueDoesNotHideAComment() {
        assertTrue(commentsMayBeLost(macroText(name = "\"\\x23\" # keep this note")))
    }

    @Test
    fun aliasExpansionDoesNotHideAComment() {
        val text = macroText(name = "&n \"a # b\" # note") .replace("when:", "description: *n\nwhen:")
        assertTrue(MacroParser().parse(text).toString(), MacroParser().parse(text) is ParseResult.Success)
        assertTrue(commentsMayBeLost(text))
    }

    @Test
    fun noHashOrAlreadyCanonicalMeansNoWarning() {
        assertFalse(commentsMayBeLost(macroText()))
        val canonical = MacroWriter().write(parse(macroText(name = "\"a # b\"")))
        assertTrue("#" in canonical)
        assertFalse(commentsMayBeLost(canonical))
        assertTrue(commentsMayBeLost(canonical + "# tail\n"))
    }

    // 2 (the engine tests hold the full set; this checks the app calls them)
    @Test
    fun renamingLeavesQuotedConditionTextAlone() {
        val doc = parse(macroText(
            extra = "vars:\n  payload: {type: string, default: \"{{vars.old}}\"}\n  old: {type: string}\n",
            steps = "  - if: {cond: \"{{vars.payload}} == '{{vars.old}}'\", then: [{log: {message: x}}]}\n",
        ))
        val renamed = doc.renameVariableRefs(mapOf("old" to "fresh"))
        assertEquals("{{vars.payload}} == '{{vars.old}}'", (renamed.steps.single() as Step.If).cond)
        assertEquals(0, doc.countVariableUses("old"))
    }

    // 3
    @Test
    fun aBlockEditThatCannotBeReopenedIsNotApplied() {
        val zeros = List(10_001) { 0L }
        val text = macroText(steps = "  - call: {macro: other, args: {a: [${zeros.joinToString(", ")}]}}\n")
        val first = applyBlockEdit(text) { it }
        assertTrue(first is BlockEditResult.Applied)
        val second = applyBlockEdit(text) { doc -> doc.insertStep(StepList(Root.DO), 1, Step.Call("other", mapOf("a" to zeros))) }
        assertEquals(RejectReason.WouldNotReopen, (second as BlockEditResult.Rejected).reason)
        // a small edit of the same file still goes through
        assertTrue(applyBlockEdit(text) { it.insertStep(StepList(Root.DO), 1, Step.Stop()) } is BlockEditResult.Applied)
    }

    // 4
    @Test
    fun aMisdeclaredSecretNeverShowsItsDefault() {
        val doc = parse(macroText(extra = "vars:\n  demo: {type: boolean, secret: true, default: DEMO_ONLY}\n"))
        val issues = MacroValidator.validate(doc).filter { it.path.startsWith("vars.demo") }
        assertEquals(2, issues.count { it.severity == Severity.ERROR })
        val decl = doc.variables.single()
        assertEquals(DefaultInput.MaskedText, defaultInputFor(decl.type, decl.secret))
        for (type in VARIABLE_TYPES) assertEquals(DefaultInput.MaskedText, defaultInputFor(type, true))
        assertEquals(DefaultInput.Choice, defaultInputFor("boolean", false))
        val invalid = parseVariableDefault("boolean", "DEMO_ONLY") as FieldValue.Invalid
        assertEquals(R.string.field_invalid_boolean, invalid.message)
        val texts = issues.flatMap { issue ->
            listOfNotNull(issue.message, issue.detail, blockIssueText(issue, null)?.args?.joinToString { it.toString() })
        }
        assertTrue(texts.toString(), texts.none { "DEMO_ONLY" in it })
    }

    // 6
    @Test
    fun aSelectShowsTheDraftNotTheOpeningValue() {
        val initial = mapOf("method" to "GET", "url" to "https://x")
        val draft = initial.withField("method", FieldValue.Value("POST"))
        assertEquals("GET", selectedOf(initial, "method"))
        assertEquals("POST", selectedOf(draft, "method"))
        assertEquals(null, selectedOf(draft.withField("method", FieldValue.Unset), "method"))
    }

    // 8
    @Test
    fun backWithAValidationErrorAsksButDoneStillApplies() {
        val doc = parse(macroText(extra = "if:\n  - battery.above: {percent: 50}\n"))
        val edited = applyItemParams(ItemId.ConditionAt(0), mapOf("percent" to 101L), null)(doc)!!
        val issues = MacroValidator.validate(edited).filter { ownerKey(it.path) == "if[0]" }
        assertTrue(issues.hasErrors())
        assertEquals(CloseAction.Ask, closeAction(changed = true, valid = true, hasErrors = issues.hasErrors()))
        val fine = MacroValidator.validate(applyItemParams(ItemId.ConditionAt(0), mapOf("percent" to 60L), null)(doc)!!)
            .filter { ownerKey(it.path) == "if[0]" }
        assertEquals(CloseAction.Apply, closeAction(changed = true, valid = true, hasErrors = fine.hasErrors()))
        assertEquals(CloseAction.Close, closeAction(changed = false, valid = true, hasErrors = true))
    }

    // 9
    @Test
    fun aBadRetryIntervalKeepsTheLastGoodOneAndReportsIt() {
        val (kept, problem) = backoffAfter("5s", parseField(app.dalkak.engine.registry.ParameterType.DURATION, "abc"))
        assertEquals("5s", kept)
        assertEquals(R.string.field_invalid_duration, problem)
        assertEquals("0ms" to R.string.field_invalid_duration, backoffAfter("0ms", FieldValue.Invalid(R.string.field_invalid_duration)))
        assertEquals("10s" to null, backoffAfter("5s", FieldValue.Value("10s")))
        assertEquals("0ms" to null, backoffAfter("5s", FieldValue.Unset))
    }

    // 10
    @Test
    fun typedFragmentBoxesKeepTheirShape() {
        val list = app.dalkak.engine.registry.ParameterType.LIST
        val map = app.dalkak.engine.registry.ParameterType.MAP
        assertEquals(FieldValue.Invalid(R.string.field_invalid_list), parseField(list, "42"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_map), parseField(map, "42"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_list), parseField(list, "{a: 1}"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_map), parseField(map, "[1]"))
        assertEquals(FieldValue.Value(listOf(1L)), parseField(list, "[1]"))
        assertEquals(FieldValue.Value("{{vars.x}}"), parseField(list, "{{vars.x}}"))
        assertEquals(FieldValue.Value("{{vars.x}}"), parseField(map, "{{vars.x}}"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_map_key), parseMapFragment("{'': 1}"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_map_key), parseField(map, "{'': 1}"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_list), parseVariableDefault("list", "42"))
        assertEquals(FieldValue.Invalid(R.string.field_invalid_map), parseVariableDefault("map", "42"))
    }

    // 11
    @Test
    fun insertingAReferenceInsideQuotesAddsNoQuotes() {
        val text = "[\"prefix suffix\"]"
        val at = text.indexOf(' ')
        val inserted = fragmentRefInsert(text, at, at, "{{vars.x}}")
        assertEquals("{{vars.x}}", inserted)
        val next = text.replaceRange(at, at, inserted)
        assertEquals(FieldValue.Value(listOf("prefix{{vars.x}} suffix")), parseFragment(next))
        // after an escaped quote the cursor is still inside
        val escaped = "[\"a \\\" b\"]"
        assertEquals("{{vars.x}}", fragmentRefInsert(escaped, escaped.indexOf(" b"), escaped.indexOf(" b"), "{{vars.x}}"))
        // single quotes with a doubled quote
        val single = "['it''s fine']"
        assertEquals("{{vars.x}}", fragmentRefInsert(single, single.indexOf("fine"), single.indexOf("fine"), "{{vars.x}}"))
        // outside, or after a closed pair, it is quoted
        assertEquals("\"{{vars.x}}\"", fragmentRefInsert("[\"a\", ]", 6, 6, "{{vars.x}}"))
        assertEquals("\"{{vars.x}}\"", fragmentRefInsert("[it's, ]", 7, 7, "{{vars.x}}"))
    }

    // 12
    @Test
    fun referenceCandidatesFollowTheValidator() {
        val doc = parse(macroText(steps = """
              - if:
                  cond: "1 == 1"
                  then: [{log: {message: a, save_as: inner}}, {log: {message: b, save_as: both}}]
                  else: [{log: {message: c, save_as: both}}]
              - log: {message: later}
        """.trimIndent().lines().joinToString("\n") { "  $it" } + "\n"))
        val templates = availableRefs(doc, StepRef(StepList(Root.DO), 1)).map { it.template }
        assertFalse("{{inner.message}}" in templates)
        assertTrue("{{both.message}}" in templates)
        val offered = templates.filter { it.startsWith("{{both") || it.startsWith("{{inner") }
        val use = parse(macroText(steps = "  - log: {message: \"{{inner.message}}\"}\n"))
        assertTrue(offered.isNotEmpty() && MacroValidator.validate(use).any { it.code == IssueCode.REF_UNDEFINED_SAVE_AS })
    }

    // 13
    @Test
    fun blockTabWordsEveryIssueByItsCode() {
        val doc = parse("dalkak: 1\nid: sample\nname: \" \"\nversion: \" \"\nvars:\n  n: {type: integer, default: x}\nwhen: []\ndo: []\n")
        val issues = MacroValidator.validate(doc)
        fun text(path: String) = blockIssueText(issues.first { it.path == path }, doc.definitionAt(ownerKey(path)))
        assertEquals(BlockText(R.string.block_issue_when_empty), text("when"))
        assertEquals(BlockText(R.string.block_issue_do_empty), text("do"))
        assertEquals(BlockText(R.string.block_issue_name_empty), text("name"))
        assertEquals(BlockText(R.string.block_issue_version_empty), text("version"))
        assertEquals(BlockText(R.string.block_issue_variable_default, listOf(ResArg(R.string.type_integer))), text("vars.n.default"))
        val repeat = parse(macroText(steps = "  - repeat: {times: 99999, while: \"1 == 1\", do: [{log: {message: a}}]}\n"))
        val repeatIssues = MacroValidator.validate(repeat)
        assertEquals(BlockText(R.string.block_issue_repeat_either), blockIssueText(repeatIssues.first { it.path == "do[0]" }, null))
        assertEquals(BlockText(R.string.block_issue_repeat_range, listOf(10_000)), blockIssueText(repeatIssues.first { it.path == "do[0].times" }, null))
        val typed = parse(macroText(steps = "  - http.request: {url: 5}\n"))
        val typeIssue = MacroValidator.validate(typed).first { it.path == "do[0].url" }
        assertEquals(BlockText(R.string.block_issue_param_type, listOf("요청 URL", ResArg(R.string.type_string))),
            blockIssueText(typeIssue, typed.definitionAt("do[0]")))
        val range = parse(macroText(extra = "if:\n  - battery.above: {percent: 101}\n"))
        val rangeIssue = MacroValidator.validate(range).first { it.path == "if[0].percent" }
        assertEquals(BlockText(R.string.block_issue_range, listOf("기준 배터리 잔량(0~100)", 0L, 100L)),
            blockIssueText(rangeIssue, range.definitionAt("if[0]")))
    }

    @Test
    fun blockTabStringsNameNoYamlKey() {
        val strings = File("src/main/res/values/strings.xml").readText()
        val mine = Regex("<string name=\"(block_issue_[a-z_]+|type_[a-z]+)\"[^>]*>(.*?)</string>").findAll(strings).toList()
        assertTrue(mine.size > 30)
        val keys = Regex("\\b(when|do|if|times|while|version|name|retry|save_as|on_error|integer|string|boolean|number|duration)\\b")
        for (entry in mine) {
            val found = keys.find(entry.groupValues[2])
            assertTrue("${entry.groupValues[1]} shows `${found?.value}`: ${entry.groupValues[2]}", found == null)
        }
    }

    // 14
    @Test
    fun anEmptyStringDefaultSurvivesOpeningTheSheet() {
        val empty = VarDecl("s", "string", "")
        val none = VarDecl("t", "string", null)
        assertTrue(hasEmptyStringDefault(empty))
        assertFalse(hasEmptyStringDefault(none))
        assertEquals(FieldValue.Value(""), parseVariableDefault("string", plainText(empty.default), emptyIsValue = hasEmptyStringDefault(empty)))
        assertEquals(FieldValue.Unset, parseVariableDefault("string", plainText(none.default), emptyIsValue = hasEmptyStringDefault(none)))
        assertEquals(FieldValue.Unset, parseVariableDefault("string", ""))
        assertEquals(FieldValue.Value("x"), parseVariableDefault("string", "x", emptyIsValue = true))
    }

    // 15
    @Test
    fun aHandlerIdOutsideTheListIsNotRunnable() {
        assertFalse("sms.send" in app.dalkak.actions.ANDROID_ACTION_IDS)
        val notRunnable = app.dalkak.engine.registry.Registry.find("sms.send", app.dalkak.engine.registry.Kind.ACTION)
        assertNotNull(notRunnable)
        assertFalse(notRunnable!!.runsToday())
    }

    // 17
    @Test
    fun theSheetsApplyPathTakesTheFreshTextNotTheOpeningParse() {
        val sheetDoc = parse(macroText())
        val change = applyItemParams(ItemId.StepAt(StepRef(StepList(Root.DO), 0)), mapOf("message" to "changed"), StepOptions(saveAs = "r"))
        val codeEdited = macroText(name = "Edited in code")
        val applied = applyBlockEdit(codeEdited, change) as BlockEditResult.Applied
        assertEquals("Edited in code", applied.document.metadata.name)
        assertEquals("changed", (applied.document.steps[0] as Step.Action).parameters["message"])
        assertEquals("Sample", sheetDoc.metadata.name)
    }
}
