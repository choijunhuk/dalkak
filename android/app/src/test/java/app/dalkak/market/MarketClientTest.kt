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
    private val config = MarketConfig(FakeTransport.BASE + "/", "anon-key")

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
