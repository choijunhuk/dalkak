package app.dalkak.actions

import app.dalkak.engine.spi.ActionFailure
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The stricter HTTP rules of a macro that came from the market, and only of that macro. */
class MarketHttpPolicyTest {
    private lateinit var server: HttpServer
    private val hits = AtomicInteger()
    private val lookups = mutableListOf<String>()
    private var answers: (String) -> List<InetAddress> = { emptyList() }

    private val policy = MarketHttpPolicy(isMarketMacro = { it == "from-market" }, resolver = { host ->
        lookups += host
        answers(host)
    })
    private val handler = HttpRequestHandler(
        "주소 오류", "요청 실패", "본문 불가", connectionFailedMessage = "연결 실패", timeoutMessage = "시간 초과",
        market = policy, privateAddressMessage = "사설 주소",
    )

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok") { exchange ->
            hits.incrementAndGet()
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        server.start()
    }

    @After
    fun stopServer() {
        server.stop(0)
    }

    private fun ip(vararg octets: Int) = InetAddress.getByAddress(ByteArray(octets.size) { octets[it].toByte() })

    private fun call(macro: String?, url: String): Result<Map<String, Any?>> = runBlocking {
        runCatching {
            val request = mapOf("method" to "GET", "url" to url, "timeout" to 1000)
            if (macro == null) handler.execute("http.request", request)
            else withContext(RunningMacro(macro)) { handler.execute("http.request", request) }
        }
    }

    private fun message(result: Result<*>) = (result.exceptionOrNull() as? ActionFailure)?.message

    @Test
    fun theUsersOwnMacroStillSendsAUrlTheMarketCannotRead() {
        // `straße.de` is not a host the market's rule reads, but it is the user's own macro: the request is made (and fails to connect here).
        val own = call("my-own", "https://straße.de/")
        assertNotEquals("주소 오류", message(own))
        // A macro with no known id (a request of an older queue, a test) is not held to the market rules either.
        assertNotEquals("주소 오류", message(call(null, "https://straße.de/")))
        // The trailing space is trimmed by the URL class, as before.
        assertTrue(call("my-own", "http://127.0.0.1:${server.address.port}/ok ").isSuccess)
        assertTrue(lookups.isEmpty())
    }

    @Test
    fun aMarketMacroIsRefusedAUrlTheMarketCannotRead() {
        assertEquals("주소 오류", message(call("from-market", "https://straße.de/")))
        assertEquals("주소 오류", message(call("from-market", "http://127.0.0.1:${server.address.port}/ok ")))
        assertEquals("주소 오류", message(call("from-market", "http://2130706433/")))
        assertEquals(0, hits.get())
        assertTrue(lookups.isEmpty())
    }

    @Test
    fun aPublicNameThatResolvesToTheInstallersNetworkIsRefused() {
        val cases = mapOf(
            "loopback" to ip(127, 0, 0, 1),
            "site-local" to ip(10, 0, 0, 1),
            "cgnat" to ip(100, 64, 0, 1),
            "cgnat-top" to ip(100, 127, 255, 254),
            "link-local" to ip(169, 254, 1, 1),
            "any" to ip(0, 0, 0, 0),
            "multicast" to ip(224, 0, 0, 1),
            "ula" to ip(0xfd, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            "ipv6-loopback" to InetAddress.getByName("::1"),
        )
        for ((name, address) in cases) {
            answers = { listOf(ip(93, 184, 216, 34), address) }
            // A single bad address among good ones is enough.
            assertEquals(name, "사설 주소", message(call("from-market", "http://$name.example.test:${server.address.port}/ok")))
        }
        assertEquals(0, hits.get())
    }

    @Test
    fun aPublicNameThatResolvesToPublicAddressesIsNotStoppedByTheCheck() {
        for (address in listOf(ip(93, 184, 216, 34), ip(100, 63, 255, 255), ip(100, 128, 0, 1), ip(172, 32, 0, 1))) {
            assertFalse(address.toString(), MarketHttpPolicy.isBlocked(address))
        }
        answers = { listOf(ip(93, 184, 216, 34)) }
        val result = call("from-market", "http://public.example.test:1/ok")
        // The check passed; the connection then failed because nothing listens there. It is not the refusal.
        assertNotEquals("사설 주소", message(result))
        assertNotEquals("주소 오류", message(result))
        assertEquals(listOf("public.example.test"), lookups)
    }

    @Test
    fun aMarketMacroIsRefusedAPrivateOrLoopbackHostWithoutALookup() {
        for (url in listOf(
            "http://127.0.0.1:${server.address.port}/ok", "http://localhost:1/ok", "http://192.168.0.1/ok",
            "http://10.1.2.3/ok", "http://printer.local/ok", "http://[fd00::1]:1/ok", "http://[::1]:1/ok",
        )) {
            assertEquals(url, "사설 주소", message(call("from-market", url)))
        }
        assertEquals(0, hits.get())
        assertTrue(lookups.isEmpty())
        // The user's own macro is not held to it.
        assertTrue(call("my-own", "http://127.0.0.1:${server.address.port}/ok").isSuccess)
        assertEquals(1, hits.get())
    }

    @Test
    fun aDeniedMacroSendsNothingNotEvenToAPublicHost() {
        val denying = HttpRequestHandler(
            "주소 오류", "요청 실패", "본문 불가", market = MarketHttpPolicy({ true }, { _ -> emptyList() }, isDenied = { it == "blocked" }),
            marketDeniedMessage = "차단됨",
        )
        val answer = { macro: String ->
            runBlocking {
                runCatching {
                    withContext(RunningMacro(macro)) {
                        denying.execute("http.request", mapOf("method" to "GET", "url" to "http://127.0.0.1:${server.address.port}/ok"))
                    }
                }
            }
        }
        assertEquals("차단됨", message(answer("blocked")))
        assertEquals(0, hits.get())
    }

    @Test
    fun aNameThatDoesNotResolveFailsAsAConnectionAndTheAddressLiteralIsNotLookedUpTwice() {
        answers = { throw UnknownHostException(it) }
        assertEquals("연결 실패", message(call("from-market", "http://nowhere.example.test/ok")))
        answers = { listOf(ip(100, 64, 0, 9)) }
        assertEquals("사설 주소", message(call("from-market", "http://100.64.0.9:${server.address.port}/ok")))
        assertEquals(listOf("nowhere.example.test", "100.64.0.9"), lookups)
    }

    @Test
    fun ipv6LiteralsAreLookedUpWithoutBrackets() {
        answers = { listOf(InetAddress.getByName("2001:db8::1")) }
        call("from-market", "http://[2001:db8::1]:1/ok")
        assertEquals(listOf("2001:db8::1"), lookups)
        // Shown as private (ULA): allowed, no lookup.
        lookups.clear()
        call("from-market", "http://[fd00::1]:1/ok")
        assertTrue(lookups.isEmpty())
    }
}
