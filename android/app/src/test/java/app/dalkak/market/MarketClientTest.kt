package app.dalkak.market

import java.nio.file.Files
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MarketClientTest {
    private val directory = Files.createTempDirectory("market-client").toFile()
    private val sessions = SessionStore(java.io.File(directory, "session.json"))
    private var now = 1_000L
    private val config = MarketConfig(FakeTransport.BASE + "/", "anon-key", allowCleartext = true)

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun client(transport: MarketTransport) = MarketClient(config, transport, sessions) { now }

    private fun code(block: () -> Unit): String = try {
        block()
        fail("expected a MarketException")
        ""
    } catch (failure: MarketException) {
        failure.code
    }

    @Test
    fun theFirstCallSignsUpAnonymouslyAndKeepsTheSession() {
        val transport = FakeTransport { request ->
            if (request.url.endsWith("/auth/v1/signup")) tokens("access-1", "refresh-1", now + 3600) else MarketResponse(200, "[]")
        }
        val client = client(transport)
        assertEquals("[]", client.get("/rest/v1/macros"))
        assertEquals("[]", client.get("/rest/v1/macros"))

        assertEquals(listOf("POST /auth/v1/signup", "GET /rest/v1/macros", "GET /rest/v1/macros"), transport.paths())
        val signup = transport.requests[0]
        assertEquals("{}", signup.body)
        assertEquals("anon-key", signup.headers["apikey"])
        assertNull(signup.headers["Authorization"])
        assertEquals("Bearer access-1", transport.requests[1].headers["Authorization"])
        assertEquals("anon-key", transport.requests[1].headers["apikey"])
        // The session is on disk for the next start.
        assertEquals("refresh-1", sessions.read()?.refreshToken)
        assertEquals("access-1", SessionStore(java.io.File(directory, "session.json")).read()?.accessToken)
    }

    @Test
    fun aStoredSessionIsUsedWithoutSigningUpAgain() {
        sessions.write(MarketSession("stored", "refresh", now + 3600, "u"))
        val transport = FakeTransport { MarketResponse(200, "[]") }
        client(transport).get("/rest/v1/macros")
        assertEquals(listOf("GET /rest/v1/macros"), transport.paths())
        assertEquals("Bearer stored", transport.requests[0].headers["Authorization"])
    }

    @Test
    fun aSessionAboutToExpireIsRefreshedBeforeTheCall() {
        sessions.write(MarketSession("old", "refresh-old", now + 30, "u"))
        val transport = FakeTransport { request ->
            if (request.url.contains("grant_type=refresh_token")) tokens("new", "refresh-new", now + 3600) else MarketResponse(200, "[]")
        }
        client(transport).get("/rest/v1/macros")
        assertEquals(listOf("POST /auth/v1/token?grant_type=refresh_token", "GET /rest/v1/macros"), transport.paths())
        assertEquals("""{"refresh_token":"refresh-old"}""", transport.requests[0].body)
        assertEquals("Bearer new", transport.requests[1].headers["Authorization"])
        assertEquals("refresh-new", sessions.read()?.refreshToken)
    }

    @Test
    fun a401RefreshesOnceAndTriesAgain() {
        sessions.write(MarketSession("stale", "refresh", now + 3600, "u"))
        var dataCalls = 0
        val transport = FakeTransport { request ->
            when {
                request.url.contains("grant_type=refresh_token") -> tokens("fresh", "refresh-2", now + 3600)
                ++dataCalls == 1 -> MarketResponse(401, """{"error":"UNAUTHENTICATED"}""")
                else -> MarketResponse(200, """{"install_id":"i-1"}""")
            }
        }
        val answer = client(transport).post("/functions/v1/install", JSONObject().put("macro_id", "m"))
        assertEquals("i-1", answer.getString("install_id"))
        assertEquals(
            listOf("POST /functions/v1/install", "POST /auth/v1/token?grant_type=refresh_token", "POST /functions/v1/install"),
            transport.paths(),
        )
        assertEquals("Bearer stale", transport.requests[0].headers["Authorization"])
        assertEquals("Bearer fresh", transport.requests[2].headers["Authorization"])
    }

    @Test
    fun aSecond401AfterTheRefreshIsAnErrorNotALoop() {
        sessions.write(MarketSession("stale", "refresh", now + 3600, "u"))
        val transport = FakeTransport { request ->
            if (request.url.contains("grant_type=refresh_token")) tokens("fresh", "refresh-2", now + 3600) else MarketResponse(401, "{}")
        }
        assertEquals("UNAUTHENTICATED", code { client(transport).get("/rest/v1/macros") })
        assertEquals(3, transport.requests.size)
    }

    @Test
    fun aRefusedRefreshTokenStartsANewAnonymousAccount() {
        sessions.write(MarketSession("stale", "gone", now + 3600, "u"))
        var data = 0
        val transport = FakeTransport { request ->
            when {
                request.url.contains("grant_type=refresh_token") -> MarketResponse(400, """{"error":"invalid_grant"}""")
                request.url.endsWith("/auth/v1/signup") -> tokens("brand-new", "refresh-3", now + 3600)
                ++data == 1 -> MarketResponse(401, "{}")
                else -> MarketResponse(200, "[]")
            }
        }
        client(transport).get("/rest/v1/macros")
        assertEquals("Bearer brand-new", transport.requests.last().headers["Authorization"])
        assertEquals("refresh-3", sessions.read()?.refreshToken)
    }

    @Test
    fun theServersFixedCodeIsWhatTheCallerGets() {
        val transport = FakeTransport { request ->
            if (request.url.endsWith("/auth/v1/signup")) tokens("a", "r", now + 3600) else MarketResponse(409, """{"error":"VERSION_NOT_CURRENT"}""")
        }
        assertEquals("VERSION_NOT_CURRENT", code { client(transport).post("/functions/v1/install", JSONObject()) })
    }

    @Test
    fun anAnswerWithoutACodeGetsOneFromItsStatus() {
        sessions.write(MarketSession("t", "r", now + 3600, "u"))
        assertEquals("RATE_LIMITED", code { client(FakeTransport { MarketResponse(429, "<html>") }).get("/x") })
        assertEquals("SERVER", code { client(FakeTransport { MarketResponse(502, "") }).get("/x") })
        // Text that is not a plain code is never passed on.
        assertEquals("UNKNOWN", code { client(FakeTransport { MarketResponse(418, """{"error":"drop table; token=abc"}""") }).get("/x") })
    }

    @Test
    fun noConnectionIsNetworkAndNoAddressMeansNoCalls() {
        sessions.write(MarketSession("t", "r", now + 3600, "u"))
        assertEquals("NETWORK", code { client(failingTransport()).get("/x") })
        val transport = FakeTransport { MarketResponse(200, "[]") }
        val unconfigured = MarketClient(MarketConfig("", ""), transport, sessions) { now }
        assertFalse(unconfigured.configured)
        assertEquals("NOT_CONFIGURED", code { unconfigured.get("/x") })
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun noTokenIsInAnErrorOrARequestsText() {
        val transport = FakeTransport { request ->
            if (request.url.endsWith("/auth/v1/signup")) tokens("secret-access", "secret-refresh", now + 3600) else MarketResponse(500, "{}")
        }
        try {
            client(transport).get("/x")
            fail()
        } catch (failure: MarketException) {
            assertFalse(failure.toString().contains("secret"))
        }
        assertFalse(transport.requests.any { it.toString().contains("secret") })
        assertFalse(MarketSession("secret-access", "secret-refresh", 1, "u").toString().contains("secret"))
    }

    @Test
    fun theSessionFileIsReadBackAndABrokenOneIsNoSession() {
        val file = java.io.File(directory, "s.json")
        val store = SessionStore(file)
        assertNull(store.read())
        store.write(MarketSession("a", "r", 5L, "u"))
        assertEquals(MarketSession("a", "r", 5L, "u"), store.read())
        file.writeText("{not json")
        assertNull(store.read())
    }

    // ---- the session is replaced only when the server says the refresh token is dead -------------------

    private fun expiredSession() = sessions.write(MarketSession("stale", "refresh", now + 10, "u-old"))

    @Test
    fun aNetworkFailureOrAServerErrorOnRefreshKeepsTheSessionAndMakesNoNewAccount() {
        for (answer in listOf<(MarketRequest) -> MarketResponse>(
            { throw java.io.IOException("down") },
            { MarketResponse(503, "") },
            { MarketResponse(500, """{"error":"invalid_grant"}""") },
            { MarketResponse(429, "") },
            { MarketResponse(400, """{"error":"bad_request"}""") },
            { MarketResponse(400, "<html>") },
        )) {
            expiredSession()
            val transport = FakeTransport { request ->
                if (request.url.contains("grant_type=refresh_token")) answer(request) else MarketResponse(200, "[]")
            }
            val failure = code { client(transport).get("/rest/v1/macros") }
            assertTrue(failure, failure.isNotEmpty())
            assertTrue(transport.paths().none { it.endsWith("/auth/v1/signup") })
            assertEquals("refresh", sessions.read()?.refreshToken)
            assertEquals("u-old", sessions.read()?.userId)
        }
    }

    @Test
    fun aRefreshTokenTheServerCallsGoneStartsANewAccountAndTheUserIdChanges() {
        for (body in listOf(
            """{"error":"invalid_grant","error_description":"Invalid Refresh Token"}""",
            """{"code":400,"error_code":"refresh_token_not_found","msg":"x"}""",
        )) {
            expiredSession()
            val transport = FakeTransport { request ->
                when {
                    request.url.contains("grant_type=refresh_token") -> MarketResponse(400, body)
                    request.url.endsWith("/auth/v1/signup") -> tokens("fresh", "r2", now + 3600)
                    else -> MarketResponse(200, "[]")
                }
            }
            val client = client(transport)
            client.get("/rest/v1/macros")
            assertEquals("u1", client.userId())
            assertEquals("u1", sessions.read()?.userId)
        }
    }

    @Test
    fun aSignUpAnswerWithoutAUserIdIsNotKept() {
        val transport = FakeTransport { MarketResponse(200, """{"access_token":"a","refresh_token":"r","expires_at":99999}""") }
        assertEquals("BAD_RESPONSE", code { client(transport).get("/rest/v1/macros") })
        assertNull(sessions.read())
    }

    @Test
    fun aSessionFileWithAKeyMissingIsABrokenFile() {
        val file = java.io.File(directory, "s2.json")
        for (text in listOf(
            """{"access_token":"a","refresh_token":"r","expires_at":5}""",
            """{"access_token":"a","refresh_token":"r","expires_at":5,"user_id":""}""",
            """{"access_token":"a","expires_at":5,"user_id":"u"}""",
        )) {
            file.writeText(text)
            assertNull(text, SessionStore(file).read())
        }
    }

    @Test
    fun anAnswerNestedDeeperThanSixtyFourLevelsIsRefusedBeforeParsing() {
        sessions.write(MarketSession("t", "r", now + 3600, "u"))
        val deep = "[".repeat(65) + "]".repeat(65)
        val shallow = "[".repeat(63) + "]".repeat(63)
        assertEquals("BAD_RESPONSE", code { client(FakeTransport { MarketResponse(200, """{"a":$deep}""") }).post("/f", JSONObject()) })
        assertEquals("BAD_RESPONSE", code { RestMarketServer(client(FakeTransport { MarketResponse(200, deep) })).list("", true, 0) })
        // Only structure counts: brackets in a string do not.
        client(FakeTransport { MarketResponse(200, """{"a":"${"[".repeat(500)}","b":$shallow}""") }).post("/f", JSONObject())
        // A huge nesting does not overflow the stack.
        assertEquals("BAD_RESPONSE", code { client(FakeTransport { MarketResponse(200, "[".repeat(200_000)) }).post("/f", JSONObject()) })
        // org.json's lenient forms cannot hide a quote from the count: single quotes, comments, stray closers.
        for (hidden in listOf("""{"a":['"',$deep]}""", """{"a":/*"*/$deep}""", "{\"a\":#\"\n$deep}", """{"a":1}]""")) {
            assertEquals(hidden, "BAD_RESPONSE", code { client(FakeTransport { MarketResponse(200, hidden) }).post("/f", JSONObject()) })
        }
        // Inside a "..." string those characters are plain text.
        client(FakeTransport { MarketResponse(200, """{"a":"it's /a/ #1"}""") }).post("/f", JSONObject())
    }

    @Test
    fun aBare404IsNotTheServerSayingTheMacroIsGone() {
        val market = client(FakeTransport { MarketResponse(200, "{}") })
        assertEquals("NOT_FOUND", market.errorCode(MarketResponse(404, """{"error":"NOT_FOUND"}""")))
        assertEquals("HTTP_404", market.errorCode(MarketResponse(404, """{"code":"NOT_FOUND","message":"Function not found"}""")))
        assertEquals("HTTP_404", market.errorCode(MarketResponse(404, "")))
    }

    @Test
    fun aReleaseBuildConnectsOverHttpsOnly() {
        assertTrue(MarketConfig("https://x.example", "k").configured)
        assertFalse(MarketConfig("http://x.example", "k").configured)
        assertTrue(MarketConfig("http://10.0.2.2:54321", "k", allowCleartext = true).configured)
    }

    @Test
    fun anAnswerThatDripsInTooSlowlyIsGivenUpOnForTheWholeRead() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/slow") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            try {
                exchange.responseBody.use { out ->
                    repeat(100) {
                        out.write('x'.code)
                        out.flush()
                        Thread.sleep(50)
                    }
                }
            } catch (_: java.io.IOException) {
                // The client went away: expected.
            }
        }
        server.start()
        try {
            val transport = HttpMarketTransport(timeoutMillis = 5_000, totalMillis = 400)
            val started = System.nanoTime()
            try {
                transport.send(MarketRequest("GET", "http://127.0.0.1:${server.address.port}/slow", emptyMap()))
                fail("expected an IOException")
            } catch (_: java.io.IOException) {
                assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun theDeviceIdIsMadeOnceAndOnlyItsHashIsGiven() {
        val file = java.io.File(directory, "device.json")
        val store = DeviceStore(file) { ByteArray(16) { (it + 1).toByte() } }
        val first = store.hash()
        assertEquals(first, store.hash())
        // A new process reads the same id instead of making another.
        assertEquals(first, DeviceStore(file) { ByteArray(16) }.hash())
        val id = JSONObject(file.readText()).getString("device_id")
        assertEquals(32, id.length)
        assertTrue(Regex("[0-9a-f]{32}").matches(id))
        assertEquals(sha256Hex(id), first)
        assertEquals(64, first.length)
        assertNotEquals(id, first)
        // Not a 128-bit hex id: it is made again.
        file.writeText("""{"device_id":"short"}""")
        assertNotEquals(first, DeviceStore(file) { ByteArray(16) { 7 } }.hash())
    }
}
