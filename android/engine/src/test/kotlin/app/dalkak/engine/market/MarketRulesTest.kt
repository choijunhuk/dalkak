package app.dalkak.engine.market

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.registry.Risk
import app.dalkak.engine.validate.IssueCode
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Review round 1 rules: fail-closed addresses, request headers, credential bypasses, address position, macro control. */
class MarketRulesTest {
    private fun macro(vars: String = "", doSteps: String): MacroDoc = assertIs<ParseResult.Success>(MacroParser().parse(buildString {
        appendLine("dalkak: 1\nid: t\nname: t\nversion: 1.0.0")
        if (vars.isNotEmpty()) appendLine("vars:\n$vars")
        appendLine("when:\n  - manual: {}\ndo:\n$doSteps")
    })).document

    private fun http(url: String, extra: String = "") = "  - http.request: {url: \"$url\"$extra}"
    private fun issues(doc: MacroDoc) = MarketCheck.check(doc).map { it.code to it.path }

    // 1. A URL that does not normalize is dynamic and high risk.
    @Test
    fun urlsWithoutAReadableHostAreDynamicAndHigh() {
        listOf(" https://evil.com/x", "url:https://evil.com/x", "https:evil.com/x", "https:/evil.com/x", "https://evil%2ecom/x", "http://2130706433/")
            .forEach { url ->
                val facts = MarketFacts.derive(macro(doSteps = http(url)))
                assertEquals(emptyList(), facts.domains, url)
                assertEquals(listOf(DynamicUrl("do[0]", "http.request")), facts.dynamicUrls, url)
                assertEquals(Risk.HIGH, facts.risk, url)
                assertEquals(listOf(MarketIssueCode.URL_NOT_HTTP to "do[0].url"), issues(macro(doSteps = http(url))), url)
            }
    }

    // 3. Host header and map-valued headers.
    @Test
    fun hostHeaderIsRefusedWhateverTheCaseOrSpacing() {
        listOf("Host", "host", "HOST", " Host ").forEach { name ->
            val doc = macro(doSteps = http("https://a.example.com/", ", headers: {\"$name\": evil.example}"))
            assertEquals(listOf(MarketIssueCode.HOST_HEADER to "do[0].headers.$name"), issues(doc), name)
        }
        assertEquals(emptyList(), issues(macro(doSteps = http("https://a.example.com/", ", headers: {Hosting: x}"))))
    }

    @Test
    fun headersGivenAsOneTemplateAreRefused() {
        val doc = macro("  h: {type: map, default: {Host: x}}", http("https://a.example.com/", ", headers: \"{{vars.h}}\""))
        assertEquals(listOf(MarketIssueCode.HEADERS_NOT_LITERAL to "do[0].headers"), issues(doc))
        // A body that is one template stays allowed.
        val body = macro("  b: {type: string, default: x}", http("https://a.example.com/", ", method: POST, body: \"{{vars.b}}\""))
        assertEquals(emptyList(), issues(body))
    }

    // 4. Credential rules.
    private val tokenVar = "  token: {type: string, secret: true}"

    @Test
    fun credentialValueMustBeOneSecretReferenceWithOptionalBearerOrBasic() {
        listOf("{{vars.token}}", "Bearer {{vars.token}}", "Basic {{ vars.token }}").forEach { value ->
            assertEquals(emptyList(), issues(macro(tokenVar, http("https://a.example.com/", ", headers: {Authorization: \"$value\"}"))), value)
        }
        listOf("LITERAL{{vars.token}}", "Bearer LITERAL {{vars.token}}", "{{vars.token}}LITERAL", "{{vars.token}}{{vars.token}}", "Bearer Bearer {{vars.token}}", "bearer {{vars.token}}")
            .forEach { value ->
                assertEquals(
                    listOf(MarketIssueCode.CREDENTIAL_HEADER to "do[0].headers.Authorization"),
                    issues(macro(tokenVar, http("https://a.example.com/", ", headers: {Authorization: \"$value\"}"))), value,
                )
            }
        assertEquals(
            listOf(MarketIssueCode.CREDENTIAL_QUERY to "do[0].url"),
            issues(macro(tokenVar, http("https://a.example.com/?token=LITERAL{{vars.token}}"))),
        )
        assertEquals(emptyList(), issues(macro(tokenVar, http("https://a.example.com/?token={{vars.token}}"))))
    }

    @Test
    fun queryKeyWrittenAsATemplateIsReadBeforeTheNameRule() {
        val known = macro("  k: {type: string, default: token}", http("https://a.example.com/?{{vars.k}}=LITERAL"))
        assertEquals(listOf(MarketIssueCode.CREDENTIAL_QUERY to "do[0].url"), issues(known))
        val harmless = macro("  k: {type: string, default: page}", http("https://a.example.com/?{{vars.k}}=1"))
        assertEquals(emptyList(), issues(harmless))
        // A key nobody can read might be a credential name.
        val unknown = macro(doSteps = http("https://a.example.com/?{{trigger.k}}=LITERAL"))
        assertEquals(listOf(MarketIssueCode.CREDENTIAL_QUERY to "do[0].url"), issues(unknown))
        // An encoded name is decoded first.
        assertEquals(listOf(MarketIssueCode.CREDENTIAL_QUERY to "do[0].url"), issues(macro(doSteps = http("https://a.example.com/?to%6Ben=LITERAL"))))
    }

    @Test
    fun secretVariablesTakeOnlySecretsOrTriggerValuesFromVarSet() {
        fun set(value: String, name: String = "token") = macro("$tokenVar\n  other: {type: string, secret: true}", "  - var.set: {name: \"$name\", value: \"$value\"}")
        assertEquals(listOf(MarketIssueCode.SECRET_LITERAL_SET to "do[0].value"), issues(set("REAL-SECRET")))
        assertEquals(listOf(MarketIssueCode.SECRET_LITERAL_SET to "do[0].value"), issues(set("Bearer {{vars.other}}")))
        assertEquals(listOf(MarketIssueCode.SECRET_LITERAL_SET to "do[0].value"), issues(set("{{vars.plain}}")))
        // The target may be computed, so any literal could land in a secret.
        assertEquals(listOf(MarketIssueCode.SECRET_LITERAL_SET to "do[0].value"), issues(set("REAL-SECRET", "{{trigger.n}}")))
        assertEquals(emptyList(), issues(set("{{vars.other}}")))
        assertEquals(emptyList(), issues(set("{{trigger.text}}")))
        // A plain variable takes anything.
        assertEquals(emptyList(), issues(macro("  plain: {type: string}", "  - var.set: {name: plain, value: LITERAL}")))
    }

    @Test
    fun validatorKeepsItsLooseCredentialWarning() {
        val doc = macro(tokenVar, http("https://a.example.com/", ", headers: {Authorization: \"Bearer LITERAL {{vars.token}}\"}"))
        assertEquals(emptyList(), MacroValidator.validate(doc).filter { it.code == IssueCode.CREDENTIAL_UNPROTECTED })
        assertEquals(listOf(MarketIssueCode.CREDENTIAL_HEADER to "do[0].headers.Authorization"), issues(doc))
    }

    // 5. Private addresses.
    @Test
    fun privateAndLoopbackHostsAreDomainsWithAnIssueAndHighRisk() {
        listOf("http://127.0.0.1:8080/", "http://10.1.2.3/", "http://172.16.0.1/", "http://192.168.1.1/", "http://169.254.169.254/",
            "http://[::1]/", "http://[fd00::1]/", "http://[fe80::1]/", "http://localhost/", "http://printer.local/").forEach { url ->
            val doc = macro(doSteps = http(url))
            val facts = MarketFacts.derive(doc)
            assertEquals(1, facts.domains.size, url)
            assertEquals(Risk.HIGH, facts.risk, url)
            assertEquals(listOf(MarketIssueCode.PRIVATE_ADDRESS to "do[0].url"), issues(doc), url)
        }
        listOf("http://172.32.0.1/", "http://192.169.0.1/", "http://8.8.8.8/", "http://localhost.example.com/", "http://[2001:db8::1]/").forEach { url ->
            assertEquals(emptyList(), issues(macro(doSteps = http(url))), url)
        }
    }

    // 7. Position of references in an address.
    @Test
    fun referencesAfterTheAuthorityCannotChangeTheHost() {
        listOf(
            "https://api.example.com/x?key={{vars.token}}", "https://api.example.com?key={{vars.token}}", "https://api.example.com#{{trigger.x}}",
            "https://api.example.com:8443/{{trigger.p}}", "https://user@api.example.com/{{trigger.p}}",
        ).forEach { url ->
            val facts = MarketFacts.derive(macro(tokenVar, http(url)))
            assertEquals(listOf("api.example.com"), facts.domains, url)
            assertFalse(facts.hasDynamicUrls, url)
            assertEquals(Risk.MEDIUM, facts.risk, url)
        }
    }

    @Test
    fun referencesInsideOrBeforeTheAuthorityKeepTheOldRule() {
        listOf(
            "https://{{trigger.h}}/x", "https://api.example.com{{trigger.p}}", "https://api.example.com:{{trigger.p}}/x", "{{trigger.u}}/x",
            "https://api.example.com@{{trigger.h}}/x", "https://api.example.com/{{trigger.p}}://x/{{",
        ).forEach { url ->
            assertTrue(MarketFacts.derive(macro(doSteps = http(url))).hasDynamicUrls, url)
        }
    }

    @Test
    fun aVariableDefaultThatIsATemplateOrARealIsNotRead() {
        val template = macro("  u: {type: string, default: \"https://{{trigger.h}}/\"}", http("{{vars.u}}"))
        assertTrue(MarketFacts.derive(template).hasDynamicUrls)
        val real = macro("  p: {type: number, default: 8443.0}", http("https://a.example.com:{{vars.p}}/"))
        assertTrue(MarketFacts.derive(real).hasDynamicUrls)
    }

    // 8. macro.enable and macro.disable.
    @Test
    fun macroEnableAndDisableAreRefused() {
        val doc = macro(doSteps = "  - macro.enable: {macro: other}\n  - macro.disable: {macro: other}")
        assertEquals(listOf(MarketIssueCode.USES_MACRO_CONTROL to "do[0]", MarketIssueCode.USES_MACRO_CONTROL to "do[1]"), issues(doc))
    }
}
