package app.dalkak.actions

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.RetryPolicy
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.model.WhenOffline
import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunContext
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.spi.ActionFailure
import app.dalkak.engine.spi.QueueParams
import app.dalkak.outbox.Connectivity
import app.dalkak.outbox.DeliveryState
import app.dalkak.outbox.DeliveryStore
import app.dalkak.outbox.NetworkFailure
import app.dalkak.outbox.OUTBOX_MAX_BODY_BYTES
import app.dalkak.outbox.Outbox
import app.dalkak.outbox.OutboxStore
import app.dalkak.runtime.WakePort
import app.dalkak.summarizeActionInput
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** `retry.when_offline: queue` as the HTTP handler and the queue run it together. */
class HttpOfflineQueueTest {
    @get:Rule val temporary = TemporaryFolder()

    private val executor = Executors.newCachedThreadPool()
    private var server: HttpServer? = null

    @After
    fun stop() {
        server?.stop(0)
        executor.shutdownNow()
    }

    private class Net(var offline: Boolean = false, var offlineAfterFailure: Boolean? = null) : Connectivity {
        var asked = 0
        override fun isOffline(): Boolean {
            asked++
            return if (asked > 1 && offlineAfterFailure != null) offlineAfterFailure!! else offline
        }
    }

    private inner class Rig(val net: Net = Net(), store: OutboxStore = OutboxStore(java.io.File(temporary.root, "outbox"))) {
        var now = 5_000L
        private var counter = 0
        // A cancelled scope: nothing is sent in the background, the test drives it.
        val outbox = Outbox(
            store, DeliveryStore(java.io.File(temporary.root, "runs")),
            HandlerTransport(HttpRequestHandler("url", "fail", "body")), Connectivity { false },
            CoroutineScope(SupervisorJob().also { it.cancel() }), { now }, { }, object : WakePort {
                override fun acquire() = Unit
                override fun release() = Unit
            }, { emptySet() }, io = Dispatchers.Default, newId = { "delivery-${++counter}" },
        )
        val handler = HttpRequestHandler(
            "url", "request failed", "no body", "connect failed", "timed out", outbox, net,
            "too large", "full", "not stored",
        )

        fun queued(url: String, last: Boolean = true, extra: Map<String, Any?> = emptyMap(), macro: String = "deposit") = mapOf<String, Any?>(
            "method" to "POST", "url" to url,
            "headers" to mapOf("Authorization" to "Bearer top-secret-token"),
            "body" to mapOf("amount" to 7),
            "timeout" to 2_000L,
            QueueParams.WHEN_OFFLINE to QueueParams.QUEUE, QueueParams.LAST_ATTEMPT to last,
            QueueParams.RUN_ID to "run-1", QueueParams.MACRO_ID to macro, QueueParams.STEP_PATH to "do[0]",
            QueueParams.DELIVERY_ID to "delivery-1",
        ) + extra
    }

    private fun closedPort(): Int = ServerSocket(0).use { it.localPort }

    private fun deadUrl() = "http://127.0.0.1:${closedPort()}/x"

    private fun startServer(received: AtomicReference<Map<String, String>>? = null, bodyOut: AtomicReference<String>? = null): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = executor
        s.createContext("/x") { exchange ->
            received?.set(exchange.requestHeaders.mapValues { it.value.first() })
            bodyOut?.set(exchange.requestBody.bufferedReader().use { it.readText() })
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}/x"
    }

    @Test
    fun anOfflineDeviceQueuesTheRequestAndTheStepSucceeds() = runBlocking {
        val rig = Rig(Net(offline = true))
        val result = rig.handler.execute("http.request", rig.queued(deadUrl()))
        assertEquals(mapOf("queued" to true, "delivery" to "delivery-1"), result)
        assertEquals(1, rig.outbox.pending)
        val stored = OutboxStore(java.io.File(temporary.root, "outbox"))
        val item = stored.load(stored.list().single().id)!!
        assertEquals("deposit", item.macroId)
        assertEquals("run-1", item.runId)
        assertEquals("do[0]", item.stepPath)
        assertEquals("{\"amount\":7}", item.body)
        assertEquals("application/json; charset=utf-8", item.headers["Content-Type"])
        assertEquals("delivery-1", item.headers["Idempotency-Key"])
        assertEquals(2_000L, item.timeoutMillis)
    }

    @Test
    fun anOnlineDeviceSendsAtOnceAndNothingIsQueued() = runBlocking {
        val rig = Rig()
        val result = rig.handler.execute("http.request", rig.queued(startServer()))
        assertEquals(500, result["status"])
        assertEquals(0, rig.outbox.pending)
    }

    @Test
    fun withoutTheQueueParameterAnOfflineDeviceJustFails() {
        val rig = Rig(Net(offline = true))
        val params = rig.queued(deadUrl()) - QueueParams.WHEN_OFFLINE
        val failure = runCatching { runBlocking { rig.handler.execute("http.request", params) } }.exceptionOrNull()
        assertTrue(failure is NetworkFailure)
        assertEquals(0, rig.outbox.pending)
    }

    @Test
    fun aConnectionFailureQueuesOnlyOnTheLastAttemptAndOnlyWhenTheDeviceIsOfflineThen() = runBlocking {
        // Not the last attempt: the retries come first, nothing is queued.
        val early = Rig(Net(offline = false, offlineAfterFailure = true))
        val failure = runCatching { early.handler.execute("http.request", early.queued(deadUrl(), last = false)) }.exceptionOrNull()
        assertTrue(failure is ActionFailure)
        assertEquals(0, early.outbox.pending)
        // The last attempt, and the device is offline right after: queued.
        val late = Rig(Net(offline = false, offlineAfterFailure = true))
        val result = late.handler.execute("http.request", late.queued(deadUrl(), last = true))
        assertEquals(true, result["queued"])
        assertEquals(1, late.outbox.pending)
    }

    @Test
    fun aServerThatIsDownWhileTheDeviceIsOnlineIsAFailureNotAQueueEntry() {
        val rig = Rig(Net(offline = false, offlineAfterFailure = false))
        val failure = runCatching { runBlocking { rig.handler.execute("http.request", rig.queued(deadUrl(), last = true)) } }.exceptionOrNull()
        assertTrue(failure is ActionFailure)
        assertEquals(0, rig.outbox.pending)
    }

    @Test
    fun aNewRequestGoesBehindOnesAlreadyWaitingEvenWhenOnline() = runBlocking {
        val rig = Rig(Net(offline = true))
        rig.handler.execute("http.request", rig.queued(deadUrl()))
        rig.net.offline = false
        val rig2 = rig.handler.execute("http.request", rig.queued(deadUrl(), extra = mapOf(QueueParams.RUN_ID to "run-2", QueueParams.DELIVERY_ID to "delivery-2")))
        assertEquals(true, rig2["queued"])
        // Another macro is not held back by it.
        val other = runCatching { rig.handler.execute("http.request", rig.queued(startServer(), macro = "other")) }.getOrNull()
        assertEquals(500, other?.get("status"))
    }

    @Test
    fun aBodyOverTheLimitFailsTheStepWithTheMessage() {
        val rig = Rig(Net(offline = true))
        val params = rig.queued(deadUrl()) + ("body" to "x".repeat(OUTBOX_MAX_BODY_BYTES + 1))
        val failure = runCatching { runBlocking { rig.handler.execute("http.request", params) } }.exceptionOrNull()
        assertEquals("too large", failure?.message)
        assertEquals(0, rig.outbox.pending)
    }

    @Test
    fun aQueuedRequestIsSentLaterWithItsBodyAndTheSameKey() = runBlocking {
        val headers = AtomicReference<Map<String, String>>()
        val body = AtomicReference<String>()
        val url = startServer(headers, body)
        val rig = Rig(Net(offline = true))
        rig.handler.execute("http.request", rig.queued(url))
        // The queue's own connectivity (not the handler's) decides when it goes: it says online.
        rig.outbox.drainNow()
        assertEquals("{\"amount\":7}", body.get())
        assertEquals("delivery-1", headers.get().entries.first { it.key.equals("Idempotency-Key", true) }.value)
        assertEquals("Bearer top-secret-token", headers.get().entries.first { it.key.equals("Authorization", true) }.value)
        val result = DeliveryStore(java.io.File(temporary.root, "runs")).forRun("deposit", "run-1").single()
        assertEquals(DeliveryState.DELIVERED, result.state)
        assertEquals(500, result.status)
    }

    private fun macro(options: StepOptions, url: String) = MacroDoc(
        MacroMetadata("deposit", "x", "1.0.0"), triggers = listOf(Trigger("manual")),
        steps = listOf(Step.Action("http.request", mapOf(
            "method" to "POST", "url" to url, "headers" to mapOf("Authorization" to "Bearer top-secret-token"), "body" to mapOf("amount" to 7),
        ), options)),
    )

    @Test
    fun theWholeStepRetriesFirstThenQueuesAndTheRecordHoldsNoRequestContent() = runBlocking {
        // Asked at the start of attempt 1 (online), at the start of attempt 2 (online), and after attempt 2 failed, the last one (offline).
        var asked = 0
        val rig = Rig(Net())
        val handler = HttpRequestHandler("url", "request failed", "no body", "connect failed", "timed out", rig.outbox, Connectivity {
            asked++
            asked >= 3
        })
        val executor = Executor(app.dalkak.engine.spi.ActionHandler { id, params -> handler.execute(id, params) }, summarizeActionInput = ::summarizeActionInput)
        val record = executor.run(
            macro(StepOptions(retry = RetryPolicy(1, "0ms", WhenOffline.QUEUE), saveAs = null), deadUrl()),
            RunContext(TriggerEvent("manual"), runId = "run-9"),
        )
        assertEquals(RunStatus.SUCCESS, record.status)
        val step = record.steps.single()
        assertEquals(2, step.attempts)
        // The id was decided by the executor before the first attempt: 32 hex digits, and it names the queued file.
        val delivery = step.output["delivery"] as String
        assertTrue(delivery, Regex("[0-9a-f]{32}").matches(delivery))
        assertEquals(mapOf<String, Any?>("queued" to true, "delivery" to delivery), step.output)
        assertEquals(delivery, OutboxStore(java.io.File(temporary.root, "outbox")).list().single().id)
        assertEquals(1, rig.outbox.pending)
        val text = record.toString()
        assertFalse(text, "top-secret-token" in text)
        assertFalse(text, "Authorization" in text)
        assertFalse(text, "amount" in text)
        assertEquals("queue", (step.input["retry"] as Map<*, *>)["when_offline"])
        assertEquals(3, asked)
    }

    private fun runner(rig: Rig) =
        Executor(app.dalkak.engine.spi.ActionHandler { id, params -> rig.handler.execute(id, params) }, summarizeActionInput = ::summarizeActionInput)

    /**
     * Reads the whole request, then drops the connection without an answer; answers 200 from the third call on. (The JDK
     * client sends a POST again once by itself when the connection drops, so the first attempt of a step is two calls.)
     */
    private fun startFlaky(keys: MutableList<String?>, bodies: MutableList<String>): String {
        val calls = AtomicInteger()
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = executor
        s.createContext("/x") { exchange ->
            keys += exchange.requestHeaders.getFirst("Idempotency-Key")
            bodies += exchange.requestBody.bufferedReader().use { it.readText() }
            if (calls.incrementAndGet() > 2) exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}/x"
    }

    @Test
    fun aRequestWhoseBodyWentOutBeforeTheConnectionDroppedIsSentAgainWithTheSameKey() = runBlocking {
        val keys = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val bodies = java.util.Collections.synchronizedList(mutableListOf<String>())
        val url = startFlaky(keys, bodies)
        // Attempt 1 is online and drops after the body went out; attempt 2 starts offline and queues the step.
        val rig = Rig(Net(offline = false, offlineAfterFailure = true))
        val record = runner(rig).run(
            macro(StepOptions(retry = RetryPolicy(1, "0ms", WhenOffline.QUEUE)), url), RunContext(TriggerEvent("manual"), runId = "run-9"),
        )
        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(true, record.steps.single().output["queued"])
        rig.outbox.drainNow()
        assertTrue("the online attempt and the queued send both reached the server: $keys", keys.size >= 2)
        assertEquals(
            "the queued send has the key of the online attempt", setOf(record.steps.single().output["delivery"]), keys.toSet(),
        )
        assertEquals("the body went out every time", 1, bodies.toSet().size)
        assertEquals("the queued request was delivered", DeliveryState.DELIVERED,
            DeliveryStore(java.io.File(temporary.root, "runs")).forRun("deposit", "run-9").single().state)
    }

    @Test
    fun aKeyTheUserWroteIsUsedAsItIsOnTheOnlineAttemptAndTheQueuedSend() = runBlocking {
        val keys = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val url = startFlaky(keys, java.util.Collections.synchronizedList(mutableListOf()))
        val rig = Rig(Net(offline = false, offlineAfterFailure = true))
        val own = MacroDoc(
            MacroMetadata("deposit", "x", "1.0.0"), triggers = listOf(Trigger("manual")),
            steps = listOf(Step.Action("http.request", mapOf(
                "method" to "POST", "url" to url, "headers" to mapOf("idempotency-key" to "mine-1"), "body" to "x",
            ), StepOptions(retry = RetryPolicy(1, "0ms", WhenOffline.QUEUE)))),
        )
        runner(rig).run(own, RunContext(TriggerEvent("manual"), runId = "run-9"))
        rig.outbox.drainNow()
        assertTrue(keys.toString(), keys.size >= 2)
        assertEquals(setOf<String?>("mine-1"), keys.toSet())
    }

    @Test
    fun aQueueStepRecordsOnlyTheStatusAndTheDeliveryEvenWhenTheServerEchoesTheAuthorization() = runBlocking {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = executor
        s.createContext("/x") { exchange ->
            val echoed = exchange.requestHeaders.getFirst("Authorization").orEmpty()
            exchange.responseHeaders.add("X-Echo", echoed)
            val body = "you sent $echoed".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        s.start()
        server = s
        val rig = Rig(Net(offline = false))
        val record = runner(rig).run(
            macro(StepOptions(retry = RetryPolicy(0, "0ms", WhenOffline.QUEUE)), "http://127.0.0.1:${s.address.port}/x"),
            RunContext(TriggerEvent("manual"), runId = "run-9"),
        )
        val step = record.steps.single()
        assertEquals(setOf("status", "delivery"), step.output.keys)
        assertEquals(200, step.output["status"])
        assertFalse(record.toString(), "top-secret-token" in record.toString())
        assertFalse("Bearer" in record.toString())
    }

    private fun waitingItem(url: String, timeout: Long) = app.dalkak.outbox.OutboxItem(
        "d-1", "deposit", "run-1", "do[0]", 0, "GET", url, emptyMap(), null, timeout, 0, 0,
    )

    @Test
    fun aQueuedSendEndsWhenTheStatusArrivesNotWhenTheBodyEnds() = runBlocking {
        val release = CountDownLatch(1)
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = executor
        s.createContext("/x") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write("part".toByteArray())
            exchange.responseBody.flush()
            release.await(20, TimeUnit.SECONDS)
            exchange.close()
        }
        s.start()
        server = s
        try {
            val status = withTimeout(3_000) { HandlerTransport(Rig().handler).send(waitingItem("http://127.0.0.1:${s.address.port}/x", 15_000)) }
            assertEquals(200, status)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun aQueuedSendThatIsStillWaitingForTheStatusAtItsTimeLimitIsANetworkFailure() = runBlocking {
        // A server that answers one byte at a time: no single read waits as long as the limit, the whole attempt does.
        val listener = ServerSocket(0)
        val serving = Thread {
            try {
                listener.accept().use { socket ->
                    val input = socket.getInputStream()
                    var tail = 0
                    while (tail < 4) { // the request, up to its blank line
                        val byte = input.read()
                        if (byte < 0) return@use
                        tail = if (byte == '\r'.code || byte == '\n'.code) tail + 1 else 0
                    }
                    val out = socket.getOutputStream()
                    repeat(60) {
                        out.write('x'.code)
                        out.flush()
                        Thread.sleep(100)
                    }
                }
            } catch (_: Exception) {
            }
        }.also { it.isDaemon = true; it.start() }
        try {
            val started = System.nanoTime()
            val failure = runCatching {
                withTimeout(4_000) { HandlerTransport(Rig().handler).send(waitingItem("http://127.0.0.1:${listener.localPort}/x", 500)) }
            }.exceptionOrNull()
            assertTrue(failure.toString(), failure is NetworkFailure)
            assertTrue("ended near the limit", (System.nanoTime() - started) / 1_000_000 < 3_000)
        } finally {
            listener.close()
            serving.interrupt()
        }
    }

    @Test
    fun aQueueWriteThatEndsAfterTheStepsTimeLimitLeavesOneItemAndTheRetryFindsIt() = runBlocking {
        val slow = object : OutboxStore(java.io.File(temporary.root, "outbox")) {
            override fun create(item: app.dalkak.outbox.OutboxItem): Boolean {
                Thread.sleep(400)
                return super.create(item)
            }
        }
        val rig = Rig(Net(offline = true), slow)
        val record = runner(rig).run(
            macro(StepOptions(timeout = "200ms", retry = RetryPolicy(1, "0ms", WhenOffline.QUEUE)), deadUrl()),
            RunContext(TriggerEvent("manual"), runId = "run-9"),
        )
        val step = record.steps.single()
        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals("the first attempt timed out, the second one found its own item", 2, step.attempts)
        assertEquals(1, OutboxStore(java.io.File(temporary.root, "outbox")).list().size)
        assertEquals(1, rig.outbox.pending)
        assertEquals(OutboxStore(java.io.File(temporary.root, "outbox")).list().single().id, step.output["delivery"])
    }

    @Test
    fun aStepWithoutQueueKeepsFailingWhenTheDeviceIsOffline() = runBlocking {
        val rig = Rig(Net(offline = true))
        val executor = Executor(app.dalkak.engine.spi.ActionHandler { id, params -> rig.handler.execute(id, params) })
        val record = executor.run(macro(StepOptions(retry = RetryPolicy(0)), deadUrl()), RunContext(TriggerEvent("manual")))
        assertEquals(RunStatus.FAILED, record.status)
        assertEquals(0, rig.outbox.pending)
        assertNull(record.steps.single().output["queued"])
    }
}
