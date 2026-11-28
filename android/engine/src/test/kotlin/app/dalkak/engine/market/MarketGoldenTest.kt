package app.dalkak.engine.market

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.registry.Risk
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Every YAML file in `market-golden` must give exactly the facts and issues in its `.expected.json` twin. The server's tests read
 * the same files, so a rule change that moves one output has to be made on both sides.
 */
class MarketGoldenTest {
    private val corpus = File(requireNotNull(javaClass.getResource("/market-golden")).toURI())
    private val cases = corpus.listFiles { file -> file.name.endsWith(".yaml") }.orEmpty().sortedBy { it.name }

    private fun parse(text: String): MacroDoc = assertIs<ParseResult.Success>(MacroParser().parse(text)).document
    private fun json(text: String): Any? = Load(LoadSettings.builder().build()).loadFromString(text)

    @Test
    fun corpusHasEnoughCasesAndEveryYamlHasItsExpectedFile() {
        assertTrue(cases.size >= 25, "corpus has ${cases.size} cases")
        val expected = corpus.listFiles { file -> file.name.endsWith(".expected.json") }.orEmpty().map { it.name }.sorted()
        assertEquals(cases.map { it.name.removeSuffix(".yaml") + ".expected.json" }, expected)
    }

    @Test
    fun everyCaseMatchesItsExpectedOutput() {
        cases.forEach { file ->
            val text = file.readText()
            val doc = parse(text)
            val actual = linkedMapOf(
                "facts" to MarketFacts.derive(doc).toJsonValue(),
                "issues" to MarketCheck.check(doc).map { it.toJsonValue() },
            )
            val expected = File(corpus, file.name.removeSuffix(".yaml") + ".expected.json").readText()
            assertEquals(json(expected), json(MarketJson.write(actual)), file.name)
        }
    }

    @Test
    fun deriveGivesTheValidatorsRiskUnlessAnAddressIsDynamic() {
        cases.forEach { file ->
            val doc = parse(file.readText())
            val facts = MarketFacts.derive(doc)
            val expected = if (facts.hasDynamicUrls || facts.domains.any(MarketDomains::isPrivate)) Risk.HIGH else MacroValidator.risk(doc)
            assertEquals(expected, facts.risk, file.name)
            assertEquals(MacroValidator.permissions(doc).sorted(), facts.permissions, file.name)
        }
    }

    @Test
    fun deriveIsDeterministic() {
        cases.forEach { file ->
            val doc = parse(file.readText())
            assertEquals(MarketFacts.derive(doc), MarketFacts.derive(parse(file.readText())), file.name)
            assertEquals(MarketJson.write(MarketFacts.derive(doc).toJsonValue()), MarketJson.write(MarketFacts.derive(doc).toJsonValue()))
        }
    }

    private fun macro(vars: String = "", doSteps: String, onError: String = ""): MacroDoc = parse(buildString {
        appendLine("dalkak: 1\nid: t\nname: t\nversion: 1.0.0")
        if (vars.isNotEmpty()) appendLine("vars:\n$vars")
        appendLine("when:\n  - manual: {}\ndo:\n$doSteps")
        if (onError.isNotEmpty()) appendLine("on_error:\n$onError")
    })

    private val urlVar = "  u: {type: string, default: \"https://u.example.com\"}"
    private val useUrl = "  - http.request: {url: \"{{vars.u}}\"}"

    @Test
    fun aVariableIsStaticUntilSomeVarSetWritesIt() {
        val before = MarketFacts.derive(macro(urlVar, useUrl))
        assertEquals(listOf("u.example.com"), before.domains)
        assertFalse(before.hasDynamicUrls)
        assertEquals(Risk.MEDIUM, before.risk)

        val after = MarketFacts.derive(macro(urlVar, "  - var.set: {name: u, value: \"https://x.example.com\"}\n$useUrl"))
        assertEquals(emptyList(), after.domains)
        assertEquals(listOf(DynamicUrl("do[1]", "http.request")), after.dynamicUrls)
        assertEquals(Risk.HIGH, after.risk)

        // A write to a different variable does not matter.
        val other = MarketFacts.derive(macro("$urlVar\n  v: {type: string, default: a}", "  - var.set: {name: v, value: b}\n$useUrl"))
        assertEquals(listOf("u.example.com"), other.domains)
    }

    @Test
    fun varSetIsFoundInEveryNestedPlace() {
        val write = "var.set: {name: u, value: \"https://x.example.com\"}"
        val places = mapOf(
            "if then" to "  - if:\n      cond: \"{{vars.u}} == 1\"\n      then:\n        - $write",
            "if else" to "  - if:\n      cond: \"{{vars.u}} == 1\"\n      then:\n        - log: {message: a}\n      else:\n        - $write",
            "repeat" to "  - repeat:\n      times: 1\n      do:\n        - $write",
        )
        places.forEach { (name, step) ->
            assertTrue(MarketFacts.derive(macro(urlVar, "$step\n$useUrl")).hasDynamicUrls, name)
        }
        assertTrue(MarketFacts.derive(macro(urlVar, useUrl, onError = "  - $write")).hasDynamicUrls, "on_error")
    }

    @Test
    fun urlsInsideNestedStepsAndOnErrorAreFoundWithTheirPaths() {
        val facts = MarketFacts.derive(macro(
            doSteps = "  - if:\n      cond: \"{{trigger.x}} == 1\"\n      then:\n        - repeat:\n            times: 1\n            do:\n              - url.open: {url: \"{{trigger.go}}\"}\n      else:\n        - http.request: {url: \"{{trigger.go}}\"}",
            onError = "  - url.open: {url: \"{{trigger.go}}\"}",
        ))
        assertEquals(
            listOf(
                DynamicUrl("do[0].else[0]", "http.request"),
                DynamicUrl("do[0].then[0].do[0]", "url.open"),
                DynamicUrl("on_error[0]", "url.open"),
            ),
            facts.dynamicUrls,
        )
    }

    @Test
    fun unreadableTemplatesAndUnsetVariablesAreDynamic() {
        listOf(
            "{{vars.nope}}/x", // not declared
            "{{vars.noDefault}}/x", // declared without a default
            "{{vars.u.field}}/x", // a field of a plain value
            "https://a.example.com/{{", // template that does not parse
        ).forEach { url ->
            val doc = macro("$urlVar\n  noDefault: {type: string}", "  - http.request: {url: '$url'}")
            assertTrue(MarketFacts.derive(doc).hasDynamicUrls, url)
        }
    }

    @Test
    fun sharedCredentialRuleKeepsTheValidatorWarning() {
        val doc = macro(doSteps = "  - http.request: {url: \"https://a.example.com/?token=abc\", headers: {Authorization: x}}")
        val warnings = MacroValidator.validate(doc).filter { it.code == app.dalkak.engine.validate.IssueCode.CREDENTIAL_UNPROTECTED }
        assertEquals(listOf("do[0].headers.Authorization", "do[0].url"), warnings.map { it.path })
    }

    @Test
    fun sizeLimitIsInUtf8BytesOfTheSharedText() {
        fun withMessage(message: String) = macro(doSteps = "  - log: {message: a}").let { base ->
            base.copy(steps = listOf(Step.Action("log", mapOf("message" to message))))
        }
        val limit = 256 * 1024
        assertEquals(emptyList(), MarketCheck.check(withMessage("x")))
        assertEquals(listOf(MarketIssue(MarketIssueCode.TOO_LARGE)), MarketCheck.check(withMessage("x".repeat(limit))))
        // 87382 three-byte characters are fewer than 256 KiB characters but more than 256 KiB bytes.
        assertEquals(listOf(MarketIssue(MarketIssueCode.TOO_LARGE)), MarketCheck.check(withMessage("가".repeat(limit / 3 + 1))))
    }

    @Test
    fun secretDefaultsDoNotCountTowardTheSize() {
        val secret = "x".repeat(256 * 1024)
        val doc = macro("  t: {type: string, secret: true}", "  - log: {message: a}")
            .copy(variables = listOf(app.dalkak.engine.model.VarDecl("t", "string", secret, true)))
        assertEquals(listOf(MarketIssue(MarketIssueCode.SECRET_DEFAULT, "vars.t")), MarketCheck.check(doc))
    }
}
