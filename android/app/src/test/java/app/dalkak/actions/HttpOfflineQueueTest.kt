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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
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

    private inner class Rig(val net: Net = Net()) {
        var now = 5_000L
        private var counter = 0
        // A cancelled scope: nothing is sent in the background, the test drives it.
        val outbox = Outbox(
            OutboxStore(java.io.File(temporary.root, "outbox")), DeliveryStore(java.io.File(temporary.root, "runs")),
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
        val item = OutboxStore(java.io.File(temporary.root, "outbox")).list().single()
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
        val rig2 = rig.handler.execute("http.request", rig.queued(deadUrl(), extra = mapOf(QueueParams.RUN_ID to "run-2")))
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
        assertEquals(mapOf<String, Any?>("queued" to true, "delivery" to "delivery-1"), step.output)
        assertEquals(1, rig.outbox.pending)
        val text = record.toString()
        assertFalse(text, "top-secret-token" in text)
        assertFalse(text, "Authorization" in text)
        assertFalse(text, "amount" in text)
        assertEquals("queue", (step.input["retry"] as Map<*, *>)["when_offline"])
        assertEquals(3, asked)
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
