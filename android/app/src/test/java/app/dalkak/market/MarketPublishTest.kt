package app.dalkak.market

import app.dalkak.engine.market.MarketIssueCode
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Upload and report: the device decides first, the server is asked only for what passed, and what is sent is the shared text. */
class MarketPublishTest {
    private val server = FakePublishServer()
    private val publisher = MarketPublisher(server)

    private fun macro(version: String = "1.2.0", steps: String = HTTP_STEP, vars: String = SECRET_VAR) =
        listOf("dalkak: 1", "id: deposit", "name: 입금 알림", "version: $version", vars, "when:", "  - manual: {}", "do:", steps).joinToString("\n") + "\n"

    private fun ready(yaml: String, fork: ForkInput? = null) = (publisher.prepare(yaml, fork) as PublishPrep.Ready).draft

    private fun failure(block: () -> Unit): MarketException = try {
        block()
        fail("expected a MarketException")
        throw AssertionError()
    } catch (failure: MarketException) {
        failure
    }

    @Test
    fun aMacroTheDeviceRefusesNeverReachesTheServer() {
        val call = macro(steps = "  - call: {macro: other}")
        val refused = publisher.prepare(call, null) as PublishPrep.Refused
        assertEquals(listOf(MarketIssueCode.USES_CALL), refused.issues.map { it.code })
        assertEquals("do[0]", refused.issues.single().path)

        // A macro the validator rejects is refused too, with no engine issue to list.
        val invalid = publisher.prepare(macro(steps = "  - log: {}"), null) as PublishPrep.Refused
        assertTrue(invalid.issues.isEmpty())
        // A text that is not a macro at all.
        assertTrue((publisher.prepare("dalkak: 1\nid: [unclosed", null) as PublishPrep.Refused).issues.isEmpty())

        // A literal credential in a header.
        val literal = macro(steps = "  - http.request: {url: \"https://api.example.com/x\", headers: {Authorization: \"Bearer abcdef\"}}")
        val issues = (publisher.prepare(literal, null) as PublishPrep.Refused).issues
        assertEquals(listOf(MarketIssueCode.CREDENTIAL_HEADER), issues.map { it.code })

        assertEquals("the server was not asked", 0, server.calls)
    }

    @Test
    fun theSharedTextHasNoSecretValueAndIsWhatTheServerGets() {
        val draft = ready(macro())
        assertFalse(draft.shareYaml.contains("abc-real-secret"))
        assertEquals(listOf("token"), draft.removedSecretValues)
        // What the screen derives is from that text.
        val shared = (MacroParser().parse(draft.shareYaml) as ParseResult.Success).document
        assertNull(shared.variables.single { it.name == "token" }.default)
        assertEquals("medium", draft.facts.risk.name.lowercase())
        assertEquals(listOf("api.example.com"), draft.facts.domains)

        val result = publisher.publish(draft, " 입금 알림 ", "요약", "첫 버전")
        val sent = server.published.single()
        assertEquals(draft.shareYaml, sent.yaml)
        assertFalse(sent.yaml.contains("abc-real-secret"))
        assertEquals("deposit", sent.slug)
        assertEquals("1.2.0", sent.version)
        assertEquals("입금 알림", sent.title)
        assertEquals("요약", sent.summary)
        assertEquals("첫 버전", sent.changelog)
        assertEquals("auto", result.review)
        assertEquals("published", result.status)
    }

    @Test
    fun anEmptyTitleBecomesTheMacrosName() {
        val draft = ready(macro())
        publisher.publish(draft, "  ", "", "")
        assertEquals("입금 알림", server.published.single().title)
    }

    @Test
    fun aVersionThatDoesNotGrowIsStoppedWithAHintAndNothingIsSent() {
        server.mine = listOf(MyMacro("id-1", "deposit", "published", "1.2.0", null, null, null))
        val same = ready(macro("1.2.0"))
        assertEquals(PublishProblem.VERSION_NOT_INCREASED, same.problem)
        assertEquals("1.2.0", same.serverVersion)
        assertEquals("VERSION_NOT_INCREASED", failure { publisher.publish(same, "", "", "") }.code)
        assertEquals(PublishProblem.VERSION_NOT_INCREASED, ready(macro("1.1.9")).problem)
        // 1.10.0 is bigger than 1.9.0 (numbers, not text).
        server.mine = listOf(MyMacro("id-1", "deposit", "published", "1.9.0", null, null, null))
        assertNull(ready(macro("1.10.0")).problem)
        // A version waiting for review counts: the server holds it.
        server.mine = listOf(MyMacro("id-1", "deposit", "published", "1.2.0", "1.3.0", null, null))
        assertEquals(PublishProblem.VERSION_NOT_INCREASED, ready(macro("1.3.0")).problem)
        assertNull(ready(macro("1.4.0")).problem)
        assertTrue(server.published.isEmpty())
    }

    @Test
    fun aBlockedOrWithdrawnMacroCannotGetANewVersion() {
        server.mine = listOf(MyMacro("id-1", "deposit", "blocked", "1.0.0", null, "악성", null))
        assertEquals(PublishProblem.MACRO_BLOCKED, ready(macro("2.0.0")).problem)
        server.mine = listOf(MyMacro("id-1", "deposit", "withdrawn", "1.0.0", null, null, null))
        assertEquals(PublishProblem.MACRO_WITHDRAWN, ready(macro("2.0.0")).problem)
        assertEquals("MACRO_WITHDRAWN", failure { publisher.publish(ready(macro("2.0.0")), "", "", "") }.code)
        assertTrue(server.published.isEmpty())
    }

    @Test
    fun aMacroInstalledFromTheMarketIsSentWithItsOriginalForNewMacrosOnly() {
        val fork = ForkInput("market-original", ForkNote.SENT)
        publisher.publish(ready(macro(), fork), "", "", "")
        assertEquals("market-original", server.published.single().forkedFrom)

        // A macro of this account that exists already keeps the original it was made with: nothing is sent.
        server.mine = listOf(MyMacro("id-1", "deposit", "published", "1.0.0", null, null, "market-original"))
        publisher.publish(ready(macro("1.3.0"), fork), "", "", "")
        assertNull(server.published.last().forkedFrom)
        // Not a copy of a market macro: no original.
        server.mine = emptyList()
        publisher.publish(ready(macro(), null), "", "", "")
        assertNull(server.published.last().forkedFrom)
        // The device cannot tell the original is this account's: uploaded without it, and the draft says why.
        val unknown = ready(macro(), ForkInput(null, ForkNote.UNKNOWN))
        assertEquals(ForkNote.UNKNOWN, unknown.forkNote)
        publisher.publish(unknown, "", "", "")
        assertNull(server.published.last().forkedFrom)
        // A blocked original stops the upload.
        val denied = ready(macro(), ForkInput(null, ForkNote.ORIGIN_DENIED))
        assertEquals(PublishProblem.ORIGIN_DENIED, denied.problem)
        assertEquals("ORIGIN_DENIED", failure { publisher.publish(denied, "", "", "") }.code)
    }

    private fun link(macroId: String, installId: String? = "i-1", userId: String? = "u1", reregister: Boolean = false, status: String = "published") =
        MarketLink(macroId, "slug-$macroId", "t", "1.0.0", installId, "h", 0, "low", 0, serverStatus = status, lastSyncedAtMs = 0, userId = userId, reregister = reregister)

    @Test
    fun forkedFromIsSentOnlyWhenTheOriginalIsRegisteredByTheAccountInUse() {
        val directory = java.nio.file.Files.createTempDirectory("fork-input").toFile()
        try {
            val links = MarketLinks(java.io.File(directory, "links"))
            links.put("orig", link("market-original"))
            fun input(origin: String? = "market-original", user: String? = "u1") = forkInputOf(origin, links) { user }
            assertEquals(ForkNote.SENT, input()!!.note)
            assertEquals("market-original", input()!!.macroId)
            assertNull(input(origin = null))
            // Another account is in use, the install waits, or it is registered again: not sure, so not sent.
            assertEquals(ForkNote.UNKNOWN, input(user = "u2")!!.note)
            assertNull(input(user = null)!!.macroId)
            links.update("orig") { it.copy(installId = null) }
            assertEquals(ForkNote.UNKNOWN, input()!!.note)
            links.update("orig") { it.copy(installId = "i-1", reregister = true) }
            assertEquals(ForkNote.UNKNOWN, input()!!.note)
            links.update("orig") { it.copy(reregister = false, userId = null) }
            assertEquals(ForkNote.UNKNOWN, input()!!.note)
            // The original was deleted: unknown. Blocked or unknown to the market: the copy is not uploaded.
            links.update("orig") { it.copy(userId = "u1", removed = true) }
            assertEquals(ForkNote.UNKNOWN, input()!!.note)
            links.update("orig") { it.copy(removed = false, serverStatus = "blocked") }
            assertEquals(ForkNote.ORIGIN_DENIED, input()!!.note)
            links.update("orig") { it.copy(serverStatus = "not_found") }
            assertEquals(ForkNote.ORIGIN_DENIED, input()!!.note)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aCopyRemembersItsOriginInAFileThatGoesWithTheMacro() {
        val directory = java.nio.file.Files.createTempDirectory("forks").toFile()
        try {
            val forks = MarketForks(java.io.File(directory, "forks"))
            assertNull(forks.get("copy"))
            forks.put("copy", "market-original")
            assertEquals("market-original", MarketForks(java.io.File(directory, "forks")).get("copy"))
            forks.delete("copy")
            assertNull(forks.get("copy"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun theServersCheckFailedKeepsItsIssuesNextToTheDeviceResult() {
        val draft = ready(macro())
        server.publishAnswer = { throw MarketException("CHECK_FAILED", listOf(ServerIssue("CREDENTIAL_HEADER", "do[0].headers.Authorization"))) }
        val error = failure { publisher.publish(draft, "", "", "") }
        assertEquals("CHECK_FAILED", error.code)
        assertEquals(listOf(ServerIssue("CREDENTIAL_HEADER", "do[0].headers.Authorization")), error.issues)
        // The device had passed it: the draft stands (facts, no problem).
        assertNull(draft.problem)
    }

    @Test
    fun theClientReadsOnlyFixedCodesAndPathsOutOfACheckFailedAnswer() {
        val directory = Files.createTempDirectory("market-publish").toFile()
        try {
            val sessions = SessionStore(File(directory, "session.json")).also { it.write(MarketSession("a", "r", 10_000, "u")) }
            val transport = FakeTransport {
                MarketResponse(
                    422,
                    """{"error":"CHECK_FAILED","issues":[{"code":"CREDENTIAL_HEADER","path":"do[0].headers.Authorization"},{"code":"not a code","path":"x"},{"code":"USES_CALL","path":"<script>"}]}""",
                )
            }
            val rest = RestMarketServer(MarketClient(MarketConfig(FakeTransport.BASE, "k", true), transport, sessions) { 1_000 })
            val error = failure { rest.publish(PublishRequest("deposit", "1.0.0", "y", "t", "s", "c", null)) }
            assertEquals("CHECK_FAILED", error.code)
            assertEquals(listOf(ServerIssue("CREDENTIAL_HEADER", "do[0].headers.Authorization")), error.issues)
            val body = org.json.JSONObject(transport.requests.single().body!!)
            assertEquals(setOf("slug", "version", "yaml", "title", "summary", "changelog"), body.keys().asSequence().toSet())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aVersionOfHighRiskIsAnnouncedAsReviewedFirstAndTheAnswerIsPassedOn() {
        val dynamic = macro(vars = "vars: {}", steps = "  - http.request: {url: \"{{trigger.target}}\"}").replace("manual: {}", "intent.received: {action: com.example.GO}")
        val draft = ready(dynamic)
        assertTrue(draft.needsReview)
        assertTrue(draft.facts.hasDynamicUrls)
        server.publishAnswer = { PublishResult(it.version, "pending", "pending_review", false) }
        val result = publisher.publish(draft, "", "", "")
        assertEquals("pending", result.review)
        assertEquals("pending_review", result.status)
        assertFalse(result.published)
        // A version of lower risk is not.
        assertFalse(ready(macro()).needsReview)
    }

    @Test
    fun aLongRandomLookingTextInAnHttpBodyIsOnlyAWarning() {
        val body = macro(steps = "  - http.request: {url: \"https://api.example.com/x\", method: POST, body: \"key=Zk3jD9sLq0Pa7XmN2vB8cR5tY1wE4uHg6\"}")
        val draft = ready(body)
        assertEquals(listOf("do[0].body"), draft.warnings)
        // Only a warning: nothing stops the upload.
        assertNull(draft.problem)
        assertNotNull(publisher.publish(draft, "", "", ""))

        for (quiet in listOf(
            "plain text that is long but has spaces in it so it is not a key at all",
            "abcdefghijklmnopqrstuvwxyzabcdefghijklmnop",
            "{{vars.token}} and {{vars.token}}",
            "short1234",
        )) {
            val steps = "  - http.request: {url: \"https://api.example.com/x\", method: POST, body: \"$quiet\"}"
            assertTrue(quiet, ready(macro(steps = steps)).warnings.isEmpty())
        }
        // Inside a nested step the path says where.
        val nested = macro(steps = "  - if:\n      cond: \"1 == 1\"\n      then:\n        - http.request: {url: \"https://api.example.com/x\", body: {k: \"Zk3jD9sLq0Pa7XmN2vB8cR5tY1wE4uHg6\"}}")
        assertEquals(listOf("do[0].then[0].body"), ready(nested).warnings)
    }

    @Test
    fun aLongRandomTextInTheUrlPathOrInAPlainVariableDefaultIsWarnedAboutToo() {
        val key = "Zk3jD9sLq0Pa7XmN2vB8cR5tY1wE4uHg6"
        val inPath = macro(steps = "  - http.request: {url: \"https://api.example.com/v1/$key/send\"}")
        assertEquals(listOf("do[0].url"), ready(inPath).warnings)
        // The host alone (letters and digits are common there) is not read as a key.
        assertTrue(ready(macro(steps = "  - http.request: {url: \"https://$key.example.com/x\"}")).warnings.isEmpty())
        val log = "  - log: {message: hi}"
        val inVariable = macro(steps = log, vars = "vars:\n  apikey: {type: string, default: \"$key\"}\n  plain: {type: string, default: hello}")
        assertEquals(listOf("variables.apikey"), ready(inVariable).warnings)
        // A secret variable's value is removed before it goes out, so it is not a warning.
        assertTrue(ready(macro(steps = log, vars = "vars:\n  apikey: {type: string, secret: true, default: \"$key\"}")).warnings.isEmpty())
    }

    @Test
    fun aReportNeedsAReasonOfAtMost500CharactersAndGoesToTheMacro() {
        val link = MarketLink("market-1", "m1", "t", "1.0.0", "i-1", "h", 0, "low", 0, lastSyncedAtMs = 0)
        publisher.report(link, "  안전하지 않아 보여요: 주소가 이상해요 ")
        assertEquals("market-1" to "안전하지 않아 보여요: 주소가 이상해요", server.reports.single())
        assertEquals("BAD_REQUEST", failure { publisher.report(link, "   ") }.code)
        assertEquals("BAD_REQUEST", failure { publisher.report(link, "가".repeat(501)) }.code)
        publisher.report(link, "가".repeat(500))
        assertEquals(2, server.reports.size)
    }

    @Test
    fun theReportCodesTheServerGivesComeThroughAsFixedCodes() {
        val directory = Files.createTempDirectory("market-report").toFile()
        try {
            val sessions = SessionStore(File(directory, "session.json")).also { it.write(MarketSession("a", "r", 10_000, "u")) }
            for ((status, code) in listOf(403 to "REPORT_NOT_ALLOWED", 409 to "ALREADY_REPORTED", 403 to "ANONYMOUS_NOT_ALLOWED", 429 to "RATE_LIMITED")) {
                val transport = FakeTransport { MarketResponse(status, """{"error":"$code"}""") }
                val rest = RestMarketServer(MarketClient(MarketConfig(FakeTransport.BASE, "k", true), transport, sessions) { 1_000 })
                assertEquals(code, failure { rest.report("11111111-1111-1111-1111-111111111111", "x") }.code)
            }
            val ok = FakeTransport { MarketResponse(200, """{"reported":true}""") }
            RestMarketServer(MarketClient(MarketConfig(FakeTransport.BASE, "k", true), ok, sessions) { 1_000 })
                .report("11111111-1111-1111-1111-111111111111", "x")
            assertEquals("POST /functions/v1/report", ok.paths().single())
            val sent = org.json.JSONObject(ok.requests.single().body!!)
            assertEquals("11111111-1111-1111-1111-111111111111", sent.getString("macro_id"))
            assertEquals("x", sent.getString("reason"))
            assertEquals(2, sent.length())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun theAccountsMacrosAreReadFromTheRpcWithNullsAllowed() {
        val directory = Files.createTempDirectory("market-mine").toFile()
        try {
            val sessions = SessionStore(File(directory, "session.json")).also { it.write(MarketSession("a", "r", 10_000, "u")) }
            val transport = FakeTransport {
                MarketResponse(
                    200,
                    """[{"id":"i1","slug":"deposit","status":"pending_review","published_version":null,"pending_version":"1.0.0","block_reason":null,"forked_from":null,"owner":"u"},
                       {"id":"i2","slug":"other","status":"blocked","published_version":"1.0.0","pending_version":null,"block_reason":"악성","forked_from":"o1"}]""",
                )
            }
            val rows = RestMarketServer(MarketClient(MarketConfig(FakeTransport.BASE, "k", true), transport, sessions) { 1_000 }).myMacros()
            assertEquals("POST /rest/v1/rpc/my_macros", transport.paths().single())
            assertEquals(MyMacro("i1", "deposit", "pending_review", null, "1.0.0", null, null), rows[0])
            assertEquals(MyMacro("i2", "other", "blocked", "1.0.0", null, "악성", "o1"), rows[1])
        } finally {
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val SECRET_VAR = "vars:\n  token: {type: string, secret: true, default: abc-real-secret}"
        const val HTTP_STEP = "  - http.request: {url: \"https://api.example.com/x\", headers: {Authorization: \"Bearer {{vars.token}}\"}}"
    }
}
