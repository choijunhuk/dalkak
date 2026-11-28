package app.dalkak.market

import app.dalkak.R
import app.dalkak.ui.screens.marketErrorText
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Email OTP link, account deletion and what they leave alone (installs and links). The transport is a script; the clock is a variable. */
class MarketAccountTest {
    private val directory = Files.createTempDirectory("market-account").toFile()
    private val sessionFile = File(directory, "session.json")
    private val sessions = SessionStore(sessionFile)
    private val links = MarketLinks(File(directory, "links"))
    private var now = 1_000L
    private val config = MarketConfig(FakeTransport.BASE, "anon-key", allowCleartext = true)

    /** The answers by path; a path not here is a test mistake. */
    private val answers = mutableMapOf<String, (MarketRequest) -> MarketResponse>()
    private var signups = 0
    private val transport = FakeTransport { request ->
        val path = request.url.removePrefix(FakeTransport.BASE)
        answers[path]?.invoke(request) ?: error("no answer for $path")
    }
    private val client = MarketClient(config, transport, sessions) { now }
    private val account = MarketAccount(client)

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun session(access: String, userId: String, email: String? = null, anonymous: Boolean = email == null) = MarketResponse(
        200,
        JSONObject().put("access_token", access).put("refresh_token", "r-$access").put("expires_at", now + 3600)
            .put("user", JSONObject().put("id", userId).put("email", email ?: "").put("is_anonymous", anonymous)).toString(),
    )

    private fun anonymousSignup(userId: String = "u1") {
        answers["/auth/v1/signup"] = { signups++; session("anon-$signups", userId) }
    }

    private fun code(block: () -> Unit): String = try {
        block()
        fail("expected a MarketException")
        ""
    } catch (failure: MarketException) {
        failure.code
    }

    @Test
    fun theCodeIsAskedForWithThePutAndConfirmedWithTheVerifyThatStoresANewSession() {
        anonymousSignup()
        answers["/auth/v1/user"] = { MarketResponse(200, """{"id":"u1","new_email":"a@b.kr"}""") }
        answers["/auth/v1/verify"] = { session("linked", "u1", "a@b.kr") }

        assertNull(account.email)
        account.requestCode(" a@b.kr ")
        val put = transport.requests.single { it.method == "PUT" }
        assertEquals("""{"email":"a@b.kr"}""", put.body)
        assertEquals("Bearer anon-1", put.headers["Authorization"])

        account.confirm("a@b.kr", " 123456 ")
        val verify = transport.requests.single { it.url.endsWith("/auth/v1/verify") }
        assertEquals("POST", verify.method)
        val body = JSONObject(verify.body!!)
        assertEquals("email_change", body.getString("type"))
        assertEquals("a@b.kr", body.getString("email"))
        assertEquals("123456", body.getString("token"))
        // The code is the credential: no account token goes with it.
        assertNull(verify.headers["Authorization"])

        assertEquals("a@b.kr", account.email)
        // The new session is the one on disk and the next call uses it.
        assertEquals("linked", sessions.read()?.accessToken)
        assertEquals("a@b.kr", SessionStore(sessionFile).read()?.email)
    }

    @Test
    fun theUserIdStaysAndInstallsAndLinksAreUntouchedAndTheNextSyncKeepsReportingThem() = runBlocking {
        anonymousSignup()
        answers["/auth/v1/user"] = { MarketResponse(200, "{}") }
        answers["/auth/v1/verify"] = { session("linked", "u1", "a@b.kr") }
        answers["/functions/v1/heartbeat"] = {
            MarketResponse(200, """{"results":[{"install_id":"i-1","result":"ok","macro_status":"published","published_version":"1.0.0"}]}""")
        }
        val before = MarketLink(
            macroId = "market-1", slug = "m1", title = "m1", version = "1.0.0", installId = "i-1", yamlSha256 = "h",
            installedAtMs = now, risk = "low", reportedUntilMs = now, serverStatus = "published", publishedVersion = "1.0.0",
            lastSyncedAtMs = now, userId = "u1",
        )
        links.put("m1", before)
        assertEquals("u1", client.userId())

        account.requestCode("a@b.kr")
        account.confirm("a@b.kr", "123456")

        assertEquals("u1", client.userId())
        assertEquals(before, links.get("m1"))
        // The install id is the same one, reported by the same user: no "register again".
        val host = FakeHost().also { it.enabled["m1"] = true }
        val sync = MarketSync(RestMarketServer(client), links, { "device" }, host, RecordingNotifier(), SyncStateStore(File(directory, "sync.json"))) { now + 1000 }
        assertEquals(SyncResult.OK, sync.sync())
        assertFalse(links.get("m1")!!.reregister)
        assertEquals("i-1", links.get("m1")!!.installId)
        assertEquals(1, transport.requests.count { it.url.endsWith("/functions/v1/heartbeat") })
        assertEquals("Bearer linked", transport.requests.last { it.url.endsWith("/functions/v1/heartbeat") }.headers["Authorization"])
        assertEquals(1, signups)
    }

    @Test
    fun theCaptchaTokenHasItsPlaceInTheBodyAndIsLeftOutWhileThereIsNone() {
        anonymousSignup()
        answers["/auth/v1/user"] = { MarketResponse(200, "{}") }
        answers["/auth/v1/verify"] = { session("linked", "u1", "a@b.kr") }
        account.requestCode("a@b.kr")
        account.confirm("a@b.kr", "123456")
        for (request in transport.requests.filter { it.url.endsWith("/user") || it.url.endsWith("/verify") }) {
            assertFalse(request.body!!.contains("gotrue_meta_security"))
        }
        account.requestCode("a@b.kr", captchaToken = "turnstile-token")
        val last = JSONObject(transport.requests.last { it.method == "PUT" }.body!!)
        assertEquals("turnstile-token", last.getJSONObject("gotrue_meta_security").getString("captcha_token"))
    }

    @Test
    fun aBadAddressOrCodeIsRefusedBeforeAnyRequest() {
        assertEquals(MarketException.EMAIL_INVALID, code { account.requestCode("no-at-sign") })
        assertEquals(MarketException.EMAIL_INVALID, code { account.requestCode("a b@c.kr") })
        assertEquals(MarketException.OTP_INVALID, code { account.confirm("a@b.kr", "12345") })
        assertEquals(MarketException.OTP_INVALID, code { account.confirm("a@b.kr", "12345a") })
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun theAuthServersFailuresBecomeFixedCodesWithWordsOfTheirOwn() {
        anonymousSignup()
        val cases = listOf(
            Triple(403, """{"code":403,"error_code":"otp_expired","msg":"Token has expired or is invalid"}""", MarketException.OTP_INVALID),
            Triple(422, """{"code":422,"error_code":"email_exists","msg":"A user with this email address has already been registered"}""", MarketException.EMAIL_IN_USE),
            Triple(429, """{"code":429,"error_code":"over_email_send_rate_limit","msg":"email rate limit exceeded"}""", MarketException.RATE_LIMITED),
            Triple(422, """{"code":422,"error_code":"validation_failed","msg":"Unable to validate email address"}""", MarketException.EMAIL_INVALID),
            Triple(400, """{"code":400,"error_code":"captcha_failed","msg":"captcha protection: request disallowed"}""", MarketException.CAPTCHA_FAILED),
        )
        for ((status, body, expected) in cases) {
            answers["/auth/v1/user"] = { MarketResponse(status, body) }
            answers["/auth/v1/verify"] = { MarketResponse(status, body) }
            assertEquals(expected, code { account.requestCode("a@b.kr") })
            assertEquals(expected, code { account.confirm("a@b.kr", "123456") })
            // Each has a sentence of its own, not the unknown-error one.
            assertNotEquals(R.string.market_error_unknown, marketErrorText(expected))
        }
        // A failed code does not link the account.
        assertNull(account.email)
        assertNull(sessions.read()?.email)
    }

    @Test
    fun theWordsOfTheOtherAccountAndPublishAndReportCodesAreThere() {
        for (code in listOf(
            "REPORT_NOT_ALLOWED", "ALREADY_REPORTED", "ANONYMOUS_NOT_ALLOWED", "VERSION_NOT_INCREASED", "FORKED_FROM_NOT_INSTALLED",
            "FORKED_FROM_IMMUTABLE", "FORBIDDEN", "ID_MISMATCH", "VERSION_MISMATCH", "INVALID_DOCUMENT", "CHECK_FAILED", "CHANGED", "NOT_UPDATABLE",
        )) {
            assertNotEquals(code, R.string.market_error_unknown, marketErrorText(code))
        }
    }

    @Test
    fun deletingTheAccountCallsTheServerThenDropsTheSessionAndLeavesTheLinks() {
        anonymousSignup()
        answers["/auth/v1/user"] = { MarketResponse(200, "{}") }
        answers["/auth/v1/verify"] = { session("linked", "u1", "a@b.kr") }
        answers["/functions/v1/delete_account"] = { MarketResponse(200, """{"deleted":true}""") }
        account.requestCode("a@b.kr")
        account.confirm("a@b.kr", "123456")
        links.put("m1", MarketLink("market-1", "m1", "m1", "1.0.0", "i-1", "h", now, "low", now, lastSyncedAtMs = now, userId = "u1"))

        account.delete()

        val call = transport.requests.single { it.url.endsWith("/functions/v1/delete_account") }
        assertEquals("Bearer linked", call.headers["Authorization"])
        assertFalse(sessionFile.exists())
        assertNull(account.email)
        assertEquals("i-1", links.get("m1")!!.installId)
        // Nothing is signed in until the next call, which makes a new anonymous account.
        assertEquals(1, signups)
    }

    @Test
    fun aFailedDeletionKeepsTheSession() {
        anonymousSignup()
        answers["/functions/v1/delete_account"] = { MarketResponse(500, """{"error":"INTERNAL"}""") }
        client.userId()
        assertEquals("INTERNAL", code { account.delete() })
        assertTrue(sessionFile.exists())
    }

    @Test
    fun aRegistrationAgainSendsThePreviousInstallIdAndReadsWhatTheServerSaysOfTheMacro() {
        anonymousSignup()
        var body = JSONObject()
        answers["/functions/v1/install"] = {
            body = JSONObject(it.body!!)
            MarketResponse(200, """{"install_id":"i-old","version":"1.0.0","adopted":true,"macro_status":"blocked","published_version":"1.0.0","block_reason":"steals data"}""")
        }
        val server = RestMarketServer(client)
        val answer = server.reinstall("m", "1.0.0", "device", "i-old")
        assertEquals("i-old", body.getString("previous_install_id"))
        assertEquals(InstallAnswer("i-old", true, "blocked", "1.0.0", "steals data"), answer)
        // The first registration has none, and an ordinary answer is not an adoption.
        answers["/functions/v1/install"] = {
            body = JSONObject(it.body!!)
            MarketResponse(200, """{"install_id":"i-new","version":"1.0.0"}""")
        }
        assertEquals("i-new", server.install("m", "1.0.0", "device"))
        assertFalse(body.has("previous_install_id"))
        assertFalse(server.reinstall("m", "1.0.0", "device", "i-old").adopted)
    }

    @Test
    fun aDeletionWhoseTokenCannotBeRenewedFailsAndDoesNotMakeANewAccount() {
        anonymousSignup()
        client.userId()
        // The access token is refused and the refresh token is refused too: other calls would start a new account here.
        answers["/functions/v1/delete_account"] = { MarketResponse(401, """{"error":"UNAUTHENTICATED"}""") }
        answers["/auth/v1/token?grant_type=refresh_token"] = { MarketResponse(400, """{"error":"invalid_grant"}""") }
        assertEquals("UNAUTHENTICATED", code { account.delete() })
        assertEquals("only the signup of the start", 1, signups)
        // The session is not touched: the user can try again.
        assertTrue(sessionFile.exists())
        assertEquals("anon-1", sessions.read()?.accessToken)
    }

    @Test
    fun aDeletionWithoutAnyAccountMakesNoneEither() {
        anonymousSignup()
        assertEquals("UNAUTHENTICATED", code { account.delete() })
        assertEquals(0, signups)
    }

    @Test
    fun anAnswerOfAnotherUserDoesNotReplaceTheSessionWhenLinkingAnEmail() {
        anonymousSignup()
        answers["/auth/v1/verify"] = { session("other", "u-other", "a@b.kr") }
        client.userId()
        assertEquals("UNAUTHENTICATED", code { account.confirm("a@b.kr", "123456") })
        assertEquals("anon-1", sessions.read()?.accessToken)
        assertNull(account.email)
    }

    @Test
    fun theLinkedEmailIsReadWhileACallIsOnTheNetwork() {
        anonymousSignup()
        client.userId()
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        answers["/auth/v1/verify"] = {
            started.countDown()
            release.await()
            session("linked", "u1", "a@b.kr")
        }
        val worker = Thread { account.confirm("a@b.kr", "123456") }
        worker.start()
        assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // The call holds the client's lock; reading the email does not wait for it.
        var read: String? = "not read"
        val reader = Thread { read = account.email }
        reader.start()
        reader.join(2000)
        assertFalse("the email read waited for the network call", reader.isAlive)
        assertNull(read)
        release.countDown()
        worker.join(5000)
        assertEquals("a@b.kr", account.email)
    }

    @Test
    fun afterTheDeletionTheNextSyncRegistersTheInstallsAgainWithTheNewAnonymousAccount() = runBlocking {
        var user = "u1"
        answers["/auth/v1/signup"] = { signups++; session("anon-$signups", user) }
        answers["/functions/v1/delete_account"] = { MarketResponse(200, """{"deleted":true}""") }
        answers["/functions/v1/heartbeat"] = {
            MarketResponse(200, """{"results":[{"install_id":"i-1","result":"not_found"}]}""")
        }
        answers["/functions/v1/install"] = { MarketResponse(200, """{"install_id":"i-2","version":"1.0.0"}""") }
        links.put("m1", MarketLink("market-1", "m1", "m1", "1.0.0", "i-1", "h", now, "low", now, serverStatus = "published", publishedVersion = "1.0.0", lastSyncedAtMs = now, userId = "u1"))
        val host = FakeHost().also { it.enabled["m1"] = true }
        assertEquals("u1", client.userId())

        account.delete()
        user = "u2"
        val sync = MarketSync(RestMarketServer(client), links, { "device" }, host, RecordingNotifier(), SyncStateStore(File(directory, "sync.json"))) { now + 1000 }
        sync.sync()

        // The macro keeps its switch; the install is registered by the new account under a new install id.
        assertTrue(host.disabled.isEmpty())
        val link = links.get("m1")!!
        assertEquals("i-2", link.installId)
        assertEquals("u2", link.userId)
        assertFalse(link.reregister)
        assertEquals(2, signups)
    }
}
