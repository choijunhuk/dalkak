package app.dalkak.actions

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HttpRequestHandlerTest {
    private lateinit var server: HttpServer
    private val executor = Executors.newCachedThreadPool()
    private val handler = HttpRequestHandler("HTTP 주소 오류", "HTTP 연결 오류", "본문 지원 안 함")

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
    }

    @After
    fun stopServer() {
        server.stop(0)
        executor.shutdownNow()
    }

    @Test
    fun postsJsonAndReturnsBoundedResponseWithoutRequestCredentials() = runBlocking {
        val received = AtomicReference<String>()
        server.createContext("/ok") { exchange ->
            received.set(exchange.requestBody.bufferedReader().use { it.readText() })
            exchange.responseHeaders.add("X-Reply", "ready")
            val body = "response".toByteArray()
            exchange.sendResponseHeaders(201, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val result = handler.execute("http.request", mapOf(
            "method" to "POST",
            "url" to url("/ok"),
            "headers" to mapOf("Authorization" to "Bearer secret-token"),
            "body" to mapOf("amount" to 7),
        ))

        assertEquals(201, result["status"])
        assertEquals("response", result["body"])
        assertTrue(result["headers"].toString().contains("ready"))
        assertEquals("{\"amount\":7}", received.get())
        assertFalse(result.toString().contains("secret-token"))
        assertFalse(result.toString().contains("Authorization"))
        assertFalse(result.toString().contains("amount"))
    }

    @Test
    fun responseEchoesAreReturnedExactlyAsSent() = runBlocking {
        server.createContext("/echo") { exchange ->
            val authorization = exchange.requestHeaders.getFirst("Authorization")
            val requestBody = exchange.requestBody.bufferedReader().use { it.readText() }
            exchange.responseHeaders.add("Authorization", authorization)
            exchange.responseHeaders.add("X-Echo", authorization)
            val bytes = "Authorization: $authorization $requestBody".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val response = handler.execute("http.request", mapOf(
            "method" to "POST",
            "url" to url("/echo"),
            "headers" to mapOf("Authorization" to "Bearer secret-token"),
            "body" to mapOf("token" to "body-secret"),
        ))

        assertEquals("Authorization: Bearer secret-token {\"token\":\"body-secret\"}", response["body"])
        val replyHeaders = response["headers"] as Map<*, *>
        assertEquals("Bearer secret-token", (replyHeaders.entries.first { it.key.toString().equals("Authorization", true) }.value as List<*>).first())
        assertEquals("Bearer secret-token", (replyHeaders.entries.first { it.key.toString().equals("X-Echo", true) }.value as List<*>).first())
    }

    @Test
    fun ordinaryResponseValuesAreNotRedactedByRequestLiterals() = runBlocking {
        server.createContext("/literal") { exchange ->
            exchange.requestBody.close()
            exchange.responseHeaders.add("Content-Type", "application/json")
            val bytes = "{\"ok\":true,\"id\":123}".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        val response = handler.execute("http.request", mapOf(
            "method" to "POST", "url" to url("/literal"),
            "headers" to mapOf("X-Debug" to "1", "Content-Type" to "application/json"),
            "body" to mapOf("enabled" to true),
        ))

        assertEquals("{\"ok\":true,\"id\":123}", response["body"])
        assertTrue((response["headers"] as Map<*, *>).keys.any { it.toString().equals("Content-Type", true) })
    }

    @Test
    fun responseBodyIsCappedAt64KiB() = runBlocking {
        server.createContext("/large") { exchange ->
            val bytes = ByteArray(70 * 1024) { 'x'.code.toByte() }
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        val response = handler.execute("http.request", mapOf("url" to url("/large")))

        assertEquals(64 * 1024, (response["body"] as String).toByteArray().size)
        assertEquals(true, response["truncated"])
    }

    @Test
    fun decodedUnicodeResponseStopsOnCharacterBoundary() = runBlocking {
        server.createContext("/unicode") { exchange ->
            val bytes = "가".repeat(24_000).toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        val response = handler.execute("http.request", mapOf("url" to url("/unicode")))

        assertEquals("가".repeat((64 * 1024) / 3), response["body"])
        assertEquals(true, response["truncated"])
    }

    @Test
    fun charsetParameterNameIsCaseInsensitive() = runBlocking {
        server.createContext("/mixed-case") { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/plain; Charset=ISO-8859-1")
            val bytes = byteArrayOf(0xe9.toByte())
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        val response = handler.execute("http.request", mapOf("url" to url("/mixed-case")))

        assertEquals("é", response["body"])
    }

    @Test
    fun capAppliesAfterResponseCharsetDecoding() = runBlocking {
        server.createContext("/latin1") { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/plain; charset=ISO-8859-1")
            val bytes = ByteArray(40_000) { 0xe9.toByte() }
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        val response = handler.execute("http.request", mapOf("url" to url("/latin1")))

        assertEquals("é".repeat((64 * 1024) / 2), response["body"])
        assertEquals(true, response["truncated"])
    }

    @Test
    fun listBodyUsesJsonAndHttpErrorStatusIsAResult() = runBlocking {
        val received = AtomicReference<String>()
        server.createContext("/list") { exchange ->
            received.set(exchange.requestBody.bufferedReader().use { it.readText() })
            val bytes = "failed".toByteArray()
            exchange.sendResponseHeaders(422, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        val response = handler.execute("http.request", mapOf(
            "method" to "POST", "url" to url("/list"), "body" to listOf(1, "two"),
        ))

        assertEquals("[1,\"two\"]", received.get())
        assertEquals(422, response["status"])
        assertEquals("failed", response["body"])
    }

    @Test
    fun engineTimeoutProducesFailedStep() = runBlocking {
        val started = CountDownLatch(1)
        server.createContext("/slow") { exchange ->
            started.countDown()
            Thread.sleep(3_000)
            exchange.sendResponseHeaders(200, 0)
            exchange.close()
        }
        server.start()
        val document = MacroDoc(
            MacroMetadata("http-test", "HTTP test", "1.0.0"),
            triggers = listOf(Trigger("manual")),
            steps = listOf(Step.Action("http.request", mapOf("url" to url("/slow")), StepOptions(timeout = "1s"))),
        )

        val record = Executor(actionHandler = handler).run(document, RunContext(TriggerEvent("manual")))

        assertTrue(started.await(3, TimeUnit.SECONDS))
        assertEquals(RunStatus.FAILED, record.status)
        assertEquals(1, record.steps.single().attempts)
        assertTrue(record.steps.single().attemptErrors.single().contains("timed out"))
    }

    @Test
    fun cancellingCallStopsWaitingForServer() = runBlocking {
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        server.start()
        ServerSocket(0).use { listener ->
            listener.soTimeout = 3_000
            val serving = executor.submit {
                listener.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val input = socket.getInputStream().bufferedReader()
                    while (input.readLine().isNotEmpty()) Unit
                    socket.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\nConnection: close\r\n\r\nx".toByteArray(),
                    )
                    socket.getOutputStream().flush()
                    started.countDown()
                    if (input.read() == -1) closed.countDown()
                }
            }
            val request = async(Dispatchers.Default) {
                handler.execute("http.request", mapOf("url" to "http://127.0.0.1:${listener.localPort}/wait"))
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            request.cancel()

            withTimeout(3_000) { request.join() }
            assertTrue(request.isCancelled)
            assertTrue("server must observe the transport close", closed.await(3, TimeUnit.SECONDS))
            serving.get(3, TimeUnit.SECONDS)
        }
        Unit
    }

    @Test
    fun alreadyCancelledCallNeverConnects() = runBlocking {
        val received = CountDownLatch(1)
        val serializing = CountDownLatch(1)
        val resumeSerialization = CountDownLatch(1)
        server.createContext("/never") { exchange ->
            received.countDown()
            exchange.close()
        }
        server.start()
        val slowBody = object {
            override fun toString(): String {
                serializing.countDown()
                resumeSerialization.await()
                return "test body"
            }
        }
        val request = async(Dispatchers.Default) {
            handler.execute("http.request", mapOf("method" to "POST", "url" to url("/never"), "body" to slowBody))
        }

        assertTrue(serializing.await(3, TimeUnit.SECONDS))
        request.cancel()
        resumeSerialization.countDown()
        withTimeout(3_000) { request.join() }
        assertFalse("cancelled call reached server", received.await(500, TimeUnit.MILLISECONDS))
    }

    /**
     * The property: a timed-out attempt's transport is closed before the next attempt starts. One server thread
     * takes the connections in order, so nothing depends on how threads are scheduled: when the second attempt's
     * connection is accepted, the client's close of the first must already be in the first socket (on loopback the
     * first's FIN or RST is queued before the second's SYN). Only a client that started the retry while the first
     * transport was open would make that read wait. The server sends a byte every 100 ms, so the socket's own read
     * timeout (the step timeout too) never ends an attempt: only the step's timeout does, and the close must follow it.
     */
    @Test
    fun timedOutRetryWaitsForPreviousTransportToClose() = runBlocking {
        server.start()
        ServerSocket(0).use { listener ->
            listener.soTimeout = 10_000
            val serving = executor.submit<List<Boolean>> {
                listener.accept().use { first ->
                    readRequest(first)
                    executor.submit { trickle(first) }
                    listener.accept().use { second ->
                        val firstClosedBeforeSecond = endOfStream(first, waitMillis = 200)
                        readRequest(second)
                        executor.submit { trickle(second) }
                        listOf(firstClosedBeforeSecond, endOfStream(second, waitMillis = 5_000))
                    }
                }
            }
            val document = MacroDoc(
                MacroMetadata("http-retry", "HTTP retry", "1.0.0"),
                triggers = listOf(Trigger("manual")),
                steps = listOf(Step.Action("http.request", mapOf("url" to "http://127.0.0.1:${listener.localPort}/retry"),
                    StepOptions(timeout = "500ms", retry = app.dalkak.engine.model.RetryPolicy(1, "0ms")))),
            )

            val record = Executor(actionHandler = handler).run(document, RunContext(TriggerEvent("manual")))

            assertEquals(RunStatus.FAILED, record.status)
            assertEquals(2, record.steps.single().attempts)
            assertEquals("first closed before the retry connected, and the retry closed too", listOf(true, true), serving.get(10, TimeUnit.SECONDS))
        }
        Unit
    }

    /** Reads up to the end of the request head, or to the end of the stream if the client gave up first. */
    private fun readRequest(socket: java.net.Socket) {
        socket.soTimeout = 5_000
        val input = socket.getInputStream()
        var last = 0
        while (true) {
            val byte = input.read()
            if (byte < 0) return
            last = (last shl 8) or byte
            if (last == 0x0d0a0d0a) return
        }
    }

    /** A response that promises much more than it sends and sends it slowly, until the client closes (or 10 s). */
    private fun trickle(socket: java.net.Socket) {
        try {
            val output = socket.getOutputStream()
            output.write("HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\nConnection: close\r\n\r\n".toByteArray())
            repeat(100) {
                output.write('x'.code)
                output.flush()
                Thread.sleep(100)
            }
        } catch (_: java.io.IOException) {
            // The client closed: the close is what endOfStream looks for.
        } catch (_: InterruptedException) {
            // The test is over.
        }
    }

    /** True when the client closed its side (end of stream or reset) within [waitMillis]. */
    private fun endOfStream(socket: java.net.Socket, waitMillis: Int): Boolean = try {
        socket.soTimeout = waitMillis
        val input = socket.getInputStream()
        while (input.read() >= 0) Unit
        true
    } catch (_: java.net.SocketTimeoutException) {
        false
    } catch (_: java.io.IOException) {
        true
    }

    @Test
    fun failureAndRejectedSchemeDoNotRevealRequestCredentials() = runBlocking {
        server.start()
        val credentials = mapOf("Authorization" to "Bearer secret-token")
        val messages = listOf(
            runCatching { handler.execute("http.request", mapOf("url" to "file:///tmp/secret", "headers" to credentials)) }
                .exceptionOrNull()?.message,
            runCatching { handler.execute("http.request", mapOf("url" to "http://127.0.0.1:1", "headers" to credentials)) }
                .exceptionOrNull()?.message,
            runCatching { handler.execute("http.request", mapOf("url" to "http://user:password@127.0.0.1:1")) }
                .exceptionOrNull()?.message,
            runCatching { handler.execute("http.request", mapOf("method" to "GET", "url" to url("/unused"), "body" to "secret")) }
                .exceptionOrNull()?.message,
        )
        assertEquals(listOf("HTTP 주소 오류", "HTTP 연결 오류", "HTTP 주소 오류", "본문 지원 안 함"), messages)
        assertTrue(messages.none { it?.contains("secret-token") == true })
    }

    private fun url(path: String) = "http://127.0.0.1:${server.address.port}$path"
}
