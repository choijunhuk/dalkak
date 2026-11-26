package app.dalkak.ui.editor

import app.dalkak.R
import app.dalkak.engine.model.MAX_RETRIES
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.VarDecl
import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.validate.IssueCode
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One test per item of the third review. The inputs are the ones the review gave. */
class ThirdReviewFixesTest {
    private fun macroText(extra: String = "", steps: String = "  - log: {message: hi}\n") =
        "dalkak: 1\nid: sample\nname: S\nversion: 1.0.0\n${extra}when: [{manual: {}}]\ndo:\n$steps"

    private fun parse(text: String): MacroDoc = (MacroParser().parse(text) as ParseResult.Success).document

    private fun parts(d: VarDecl) = listOf(d.name, d.type, d.default, d.secret)

    // 1
    @Test
    fun aSecretIntegerSurvivesOpeningAndClosingTheSheet() {
        val doc = parse(macroText(extra = "vars:\n  pin: {type: integer, default: 123456, secret: true}\n"))
        val initial = doc.variables
        val after = declsAfterOpening(initial)
        assertEquals(initial.map(::parts), after.map(::parts))
        assertTrue(after.single().secret)
        // nothing changed and the row reads fine, so the sheet just closes; the document is the same
        assertEquals(CloseAction.Close, closeAction(changed = after.map(::parts) != initial.map(::parts), valid = true))
        // opened again: still a masked box
        val again = declsAfterOpening(after)
        assertEquals(initial.map(::parts), again.map(::parts))
        val draft = draftsFor(after).single()
        assertEquals(DefaultInput.MaskedText, defaultFormOf(draft.type, draft.secret, draft.defaultText).input)
        assertEquals("", defaultFormOf(draft.type, draft.secret, draft.defaultText).announced)
    }

    @Test
    fun changingTheTypeKeepsTheSecretAndClearsTheValue() {
        val draft = draftsFor(parse(macroText(extra = "vars:\n  pin: {type: string, default: abcdef, secret: true}\n")).variables).single()
        draft.type = "integer"
        draft.defaultText = ""
        val decl = draft.toDecl()
        assertTrue(decl.secret)
        assertNull(decl.default)
        draft.secret = false
        assertFalse(draft.toDecl().secret)
    }

    @Test
    fun aDefaultTheBoxCannotShowExactlyIsHandedBackAsItWas() {
        val doc = parse(macroText(extra = "vars:\n  a: {type: string, default: {k: 1}, secret: true}\n  b: {type: number, default: 1.0}\n"))
        assertEquals(doc.variables.map(::parts), declsAfterOpening(doc.variables).map(::parts))
    }

    // 5
    @Test
    fun aComputedVariableNameIsCountedAndTheDefaultIsLeftAlone() {
        val doc = parse(macroText(
            extra = "vars:\n  target: {type: string, default: old}\n  old: {type: string}\n",
            steps = "  - var.set: {name: \"{{vars.target}}\", value: x}\n",
        ))
        assertEquals(1, app.dalkak.engine.model.VariableRefs.computedNameUses(doc))
        val renamed = doc.renameVariableRefs(mapOf("old" to "fresh"))
        assertEquals("old", renamed.variables.first { it.name == "target" }.default)
        assertTrue(VisibleText.of(R.string.variable_computed_names, 1).contains("1곳"))
    }

    // 6
    @Test
    fun aReferenceGoesIntoAnAnchoredQuotedScalarWithoutNewQuotes() {
        val text = "&n \"before after\""
        val at = text.indexOf("after")
        assertTrue(insideQuotedScalar(text, at))
        val inserted = fragmentRefInsert(text, at, at, "{{vars.x}}")
        assertEquals("{{vars.x}}", inserted)
        val next = text.replaceRange(at, at, inserted)
        assertEquals(app.dalkak.engine.yaml.ValueResult.Success("before {{vars.x}}after"), MacroParser().parseValue(next))
        val tagged = "[!!str \"a b\", &k 'c d']"
        assertTrue(insideQuotedScalar(tagged, tagged.indexOf("b")))
        assertTrue(insideQuotedScalar(tagged, tagged.indexOf("d")))
        assertFalse(insideQuotedScalar(tagged, tagged.indexOf("&k")))
        // plain text after an anchor is not quoted
        assertEquals("\"{{vars.x}}\"", fragmentRefInsert("&n ", 3, 3, "{{vars.x}}"))
    }

    @Test
    fun whenTheQuoteGuessGivesUnreadableTextTheOtherChoiceIsTaken() {
        // "x" is read as quoted by the scan, but inserting inside it would not matter here; a case the scan gets wrong:
        // the guess is quoted (not inside a scalar) and the quoted result does not read, the bare one does.
        val text = "{a: 1, b: "
        val inserted = fragmentRefInsert(text + "}", text.length, text.length, "{{vars.x}}")
        assertTrue(MacroParser().parseValue((text + "}").replaceRange(text.length, text.length, inserted)) is app.dalkak.engine.yaml.ValueResult.Success)
    }

    // 7
    @Test
    fun aReferenceWithSpacesAroundItIsSavedAsTheExactReference() {
        assertEquals(FieldValue.Value("{{vars.old}}"), parseField(ParameterType.LIST, "  {{vars.old}}  "))
        assertEquals(FieldValue.Value("{{vars.old}}"), parseField(ParameterType.MAP, "  {{vars.old}}  "))
        assertEquals(FieldValue.Value("{{vars.old}}"), parseField(ParameterType.LIST, "\"  {{vars.old}}  \""))
        assertEquals(FieldValue.Value("{{vars.old}}"), parseField(ParameterType.ANY, " {{vars.old}} "))
        assertTrue(MacroValidator.isExactReference((parseField(ParameterType.LIST, "  {{vars.old}}  ") as FieldValue.Value).value as String))
    }

    // 8
    @Test
    fun aVariableNameTheEngineCannotReferenceIsNotOffered() {
        val doc = MacroDoc(app.dalkak.engine.model.MacroMetadata("s", "S", "1.0.0"),
            listOf(VarDecl("old-foo", "string"), VarDecl("ok", "string")), emptyList(), emptyList(), emptyList())
        val templates = availableRefs(doc, null).map { it.template }
        assertFalse("{{vars.old-foo}}" in templates)
        assertTrue("{{vars.ok}}" in templates)
        assertTrue(templates.all { MacroValidator.isExactReference(it) })
    }

    // 9
    @Test
    fun aRetryIntervalOverTheEngineLimitKeepsThePreviousValue() {
        assertEquals("5s" to R.string.field_retry_backoff_too_long, backoffAfter("5s", FieldValue.Value("999h")))
        assertEquals("1h" to null, backoffAfter("5s", FieldValue.Value("1h")))
        assertEquals("3600s" to null, backoffAfter("5s", FieldValue.Value("3600s")))
        assertEquals("5s" to R.string.field_retry_backoff_too_long, backoffAfter("5s", FieldValue.Value("3601s")))
        assertEquals("5s" to R.string.field_retry_backoff_too_long, backoffAfter("5s", FieldValue.Value("61m")))
        // the app and the validator draw the line in the same place
        for (value in listOf("0ms", "999h", "1h", "60m", "61m", "3600s", "3601s", "3600000ms", "3600001ms", "99999999999999999999h")) {
            val doc = parse(macroText(steps = "  - log: {message: hi, retry: {max: 1, backoff: $value}}\n"))
            val outOfRange = MacroValidator.validate(doc).any { it.code == IssueCode.RETRY_BACKOFF_RANGE }
            val app = (durationMillisOf(value) ?: Long.MAX_VALUE) > app.dalkak.engine.model.MAX_RETRY_BACKOFF_MILLIS
            assertEquals(value, outOfRange, app)
        }
    }

    @Test
    fun theRetryCountAndTimeoutFollowTheSameRule() {
        assertNull(retryMaxProblem("0"))
        assertNull(retryMaxProblem("$MAX_RETRIES"))
        assertEquals(R.string.field_retry_max_range, retryMaxProblem("${MAX_RETRIES + 1}"))
        assertEquals(R.string.field_retry_max_range, retryMaxProblem("-1"))
        assertEquals(R.string.field_invalid_integer, retryMaxProblem("x"))
        assertNull(durationMillisOf("99999999999999999999h"))
        assertEquals(5_000L, durationMillisOf("5s"))
    }

    // 10
    @Test
    fun aDeclinedCommentWarningSaysNothingButEveryOtherRejectionHasAMessage() {
        assertNull(rejectionText(RejectReason.CommentsDeclined))
        RejectReason.entries.filter { it != RejectReason.CommentsDeclined }.forEach { assertNotNull(it.name, rejectionText(it)) }
    }

    // 11
    @Test
    fun theEmptyWhenMessageNamesAStartMethodNotACondition() {
        val doc = parse(macroText().replace("when: [{manual: {}}]\n", "when: []\n"))
        val issue = MacroValidator.validate(doc).first { it.code == IssueCode.WHEN_EMPTY }
        assertEquals("언제 구역에 시작 방법을 하나 이상 추가해 주세요.", VisibleText.of(blockIssueText(issue, null)!!))
    }

    // 13
    @Test
    fun theBlockTabShowsTheFinalKoreanWords() {
        val doc = parse(macroText(extra = "vars:\n  n: {type: integer, default: abc}\n", steps = "  - http.request: {method: GET}\n"))
        fun shown(path: String) = MacroValidator.validate(doc).first { it.path == path }.let { VisibleText.of(blockIssueText(it, doc.definitionAt(ownerKey(path)))!!) }
        assertEquals("필수 입력이 비어 있어요: 요청 URL", shown("do[0].url"))
        assertEquals("기본값이 변수 타입(정수)과 맞지 않아요.", shown("vars.n.default"))
        val typed = parse(macroText(steps = "  - http.request: {url: 5}\n"))
        val typeIssue = MacroValidator.validate(typed).first { it.path == "do[0].url" }
        assertEquals("요청 URL에는 글자 형식의 값을 넣어 주세요.",
            VisibleText.of(blockIssueText(typeIssue, typed.definitionAt("do[0]"))!!))
        val repeat = parse(macroText(steps = "  - repeat: {do: [{log: {message: x}}]}\n"))
        assertEquals("반복은 횟수와 반복 조건 중 하나만 정해 주세요.",
            VisibleText.of(blockIssueText(MacroValidator.validate(repeat).first { it.code == IssueCode.REPEAT_COUNT_OR_WHILE }, null)!!))
    }
}
