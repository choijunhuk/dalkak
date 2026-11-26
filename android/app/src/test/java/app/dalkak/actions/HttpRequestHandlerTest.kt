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
    fun responseEchoesCannotRevealRequestCredentialsOrBody() = runBlocking {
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

        assertFalse(response.toString().contains("secret-token"))
        assertFalse(response.toString().contains("body-secret"))
        assertFalse(response.toString().contains("Authorization"))
        assertTrue(response["body"].toString().contains("***"))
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
        server.createContext("/wait") { exchange ->
            started.countDown()
            Thread.sleep(5_000)
            exchange.sendResponseHeaders(200, 0)
            exchange.close()
        }
        server.start()
        val request = async(Dispatchers.Default) {
            handler.execute("http.request", mapOf("url" to url("/wait")))
        }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        request.cancel()

        withTimeout(3_000) { request.join() }
        assertTrue(request.isCancelled)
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
