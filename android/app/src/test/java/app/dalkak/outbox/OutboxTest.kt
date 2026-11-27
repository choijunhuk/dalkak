package app.dalkak.outbox

import app.dalkak.runtime.WakePort
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The delivery queue on the JVM: a fake network, a fake clock, a fake transport, real files. */
class OutboxTest {
    @get:Rule val temporary = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()

    @After fun stop() = scopes.forEach { it.coroutineContext[kotlinx.coroutines.Job]?.cancel() }

    private class Network(@Volatile var offline: Boolean = true) : Connectivity {
        override fun isOffline() = offline
    }

    /** Records what was sent; [answer] decides each result. */
    private class Wire(var answer: (OutboxItem) -> Int = { 200 }) : Transport {
        val sent = java.util.Collections.synchronizedList(mutableListOf<OutboxItem>())
        var failWith: Exception? = null
        override suspend fun send(item: OutboxItem): Int {
            sent += item
            failWith?.let { throw it }
            return answer(item)
        }
    }

    private class FailingOnceDeliveries(directory: File) : DeliveryStore(directory) {
        var failures = 0
        override fun write(result: DeliveryResult) {
            if (failures > 0) { failures--; throw IOException("injected") }
            super.write(result)
        }
    }

    private inner class Rig(
        val network: Network = Network(),
        val wire: Wire = Wire(),
        val deleting: () -> Set<String>? = { emptySet() },
        val results: DeliveryStore = DeliveryStore(File(temporary.root, "runs")),
        /** False: the scope is cancelled, so the background sends ([Outbox.kick]) never run and a test drives every pass itself. */
        live: Boolean = false,
    ) {
        var now = 1_000_000L
        val alarms = mutableListOf<Long?>()
        val failed = mutableListOf<DeliveryResult>()
        val changes = AtomicInteger()
        val wakeHeld = AtomicInteger()
        var counter = 0
        val scope = CoroutineScope(SupervisorJob().also { if (!live) it.cancel() } + Dispatchers.Default).also { scopes += it }
        val outbox = Outbox(
            store = OutboxStore(File(temporary.root, "outbox")), results = results, transport = wire, connectivity = network,
            scope = scope, clock = { now }, alarm = { alarms += it },
            wake = object : WakePort {
                override fun acquire() { wakeHeld.incrementAndGet() }
                override fun release() { wakeHeld.decrementAndGet() }
            },
            deleting = { deleting() }, onFailed = { failed += it }, onChanged = { changes.incrementAndGet() },
            io = Dispatchers.Default, newId = { "d-${++counter}" },
        )

        fun request(
            macro: String = "deposit", run: String = "run-1", path: String = "do[0]", body: String? = "{\"amount\":7}",
            headers: Map<String, String> = mapOf("Authorization" to "Bearer top-secret-token"),
        ) = QueuedRequest(macro, run, path, "POST", "https://example.com/deposit?x=1", headers, body, 15_000L)

        fun drain() = runBlocking { withTimeout(10_000) { outbox.drainNow() } }
    }

    private fun files(dir: String) = File(temporary.root, dir).listFiles { f -> f.isFile && !f.name.startsWith(".") }.orEmpty()

    @Test
    fun aRequestIsKeptOnDiskAndSentOnceTheNetworkIsBack() {
        val rig = Rig()
        val id = rig.outbox.enqueue(rig.request())
        assertEquals("d-1", id)
        assertEquals(1, rig.outbox.pending)
        assertTrue(File(temporary.root, "outbox/d-1.json").isFile)
        rig.drain()
        assertTrue("nothing goes out while offline", rig.wire.sent.isEmpty())
        rig.network.offline = false
        rig.drain()
        assertEquals(1, rig.wire.sent.size)
        assertEquals(0, rig.outbox.pending)
        assertTrue(files("outbox").isEmpty())
        val result = rig.results.forRun("deposit", "run-1").single()
        assertEquals(DeliveryState.DELIVERED, result.state)
        assertEquals(200, result.status)
        assertEquals("example.com", result.host)
    }

    @Test
    fun anyHttpStatusCountsAsDelivered() {
        val rig = Rig(wire = Wire { 503 })
        rig.network.offline = false
        rig.outbox.enqueue(rig.request())
        rig.drain()
        assertEquals(1, rig.wire.sent.size)
        val result = rig.results.forRun("deposit", "run-1").single()
        assertEquals(DeliveryState.DELIVERED, result.state)
        assertEquals(503, result.status)
        assertTrue(rig.failed.isEmpty())
    }

    @Test
    fun theQueueSurvivesAProcessRestart() {
        val first = Rig()
        first.outbox.enqueue(first.request())
        // A new process: new objects over the same files.
        val second = Rig(network = Network(offline = false))
        second.outbox.start()
        second.drain()
        assertEquals(1, second.wire.sent.size)
        assertEquals("deposit", second.wire.sent.single().macroId)
        assertEquals(DeliveryState.DELIVERED, second.results.forRun("deposit", "run-1").single().state)
    }

    @Test
    fun aRequestIsSentAgainWithTheSameKeyWhenTheAppEndedBeforeTheResultWasWritten() {
        val results = FailingOnceDeliveries(File(temporary.root, "runs")).also { it.failures = 1 }
        val rig = Rig(network = Network(offline = false), results = results)
        rig.outbox.enqueue(rig.request())
        rig.drain()
        // Sent, but the result could not be written: the file is still there.
        assertEquals(1, rig.wire.sent.size)
        assertEquals(1, files("outbox").size)
        rig.drain()
        assertEquals(2, rig.wire.sent.size)
        val keys = rig.wire.sent.map { it.headers["Idempotency-Key"] }
        assertEquals(listOf("d-1", "d-1"), keys)
        assertTrue(files("outbox").isEmpty())
    }

    @Test
    fun anOutcomeThatIsWrittenButWhoseFileWasNotRemovedIsNotSentAgain() {
        val rig = Rig(network = Network(offline = false))
        rig.outbox.enqueue(rig.request())
        val item = OutboxStore(File(temporary.root, "outbox")).list().single()
        // What an app that ended between the two steps left behind.
        rig.results.write(DeliveryResult(item.id, item.macroId, item.runId, item.stepPath, "POST", "example.com", DeliveryState.DELIVERED, 200, null, 1, item.createdAtMillis, 5L))
        rig.drain()
        assertTrue(rig.wire.sent.isEmpty())
        assertTrue(files("outbox").isEmpty())
    }

    @Test
    fun theIdempotencyKeyIsAddedButAKeyTheUserSetIsKept() {
        val rig = Rig()
        rig.outbox.enqueue(rig.request())
        rig.outbox.enqueue(rig.request(headers = mapOf("idempotency-key" to "mine")))
        val items = OutboxStore(File(temporary.root, "outbox")).list()
        assertEquals("d-1", items[0].headers["Idempotency-Key"])
        assertEquals(mapOf("idempotency-key" to "mine"), items[1].headers)
    }

    @Test
    fun theRetryDelaysAre30sThen2mThen10mThen30mThenEveryHour() {
        val rig = Rig(network = Network(offline = false), wire = Wire().also { it.failWith = NetworkFailure("down") })
        rig.outbox.enqueue(rig.request())
        val store = OutboxStore(File(temporary.root, "outbox"))
        val expected = listOf(30_000L, 120_000L, 600_000L, 1_800_000L, 3_600_000L, 3_600_000L)
        expected.forEachIndexed { index, delay ->
            val before = rig.now
            rig.drain()
            val item = store.list().single()
            assertEquals("attempt ${index + 1}", index + 1, item.attempts)
            assertEquals(before + delay, item.nextAttemptAtMillis)
            // Not due yet: another pass sends nothing.
            val sentSoFar = rig.wire.sent.size
            rig.drain()
            assertEquals(sentSoFar, rig.wire.sent.size)
            rig.now = item.nextAttemptAtMillis
        }
        assertEquals(expected.size, rig.wire.sent.size)
        assertEquals(30_000L, retryDelayMillis(1))
        assertEquals(3_600_000L, retryDelayMillis(50))
    }

    @Test
    fun aRequestIsGivenUpAfterSevenDaysAndTheOutcomeIsWrittenBeforeTheFileGoes() {
        val rig = Rig(network = Network(offline = false), wire = Wire().also { it.failWith = NetworkFailure("down") })
        rig.outbox.enqueue(rig.request())
        rig.now += OUTBOX_RETENTION_MILLIS - 1
        rig.drain()
        assertEquals("one more try just before the limit", 1, rig.wire.sent.size)
        rig.now += OUTBOX_RETENTION_MILLIS
        rig.drain()
        assertEquals("no send after the limit", 1, rig.wire.sent.size)
        val result = rig.results.forRun("deposit", "run-1").single()
        assertEquals(DeliveryState.FAILED, result.state)
        assertEquals(FailReason.EXPIRED, result.reason)
        assertEquals(listOf(result), rig.failed)
        assertTrue(files("outbox").isEmpty())
    }

    @Test
    fun aRequestThatCannotBeSentAtAllEndsAsFailedAndIsNotTriedAgain() {
        val rig = Rig(network = Network(offline = false), wire = Wire().also { it.failWith = app.dalkak.engine.spi.ActionFailure("bad url") })
        rig.outbox.enqueue(rig.request())
        rig.drain()
        rig.drain()
        assertEquals(1, rig.wire.sent.size)
        assertEquals(FailReason.REJECTED, rig.results.forRun("deposit", "run-1").single().reason)
        assertEquals(1, rig.failed.size)
    }

    @Test
    fun theOrderOfAMacroIsKeptAndAnotherMacroIsNotHeldUp() {
        val wire = Wire()
        val rig = Rig(network = Network(offline = false), wire = wire)
        rig.outbox.enqueue(rig.request(macro = "deposit", run = "r1", path = "do[0]"))
        rig.now += 1
        rig.outbox.enqueue(rig.request(macro = "deposit", run = "r2", path = "do[0]"))
        rig.now += 1
        rig.outbox.enqueue(rig.request(macro = "other", run = "r3", path = "do[0]"))
        // The first request of "deposit" fails: the second must wait behind it, "other" goes.
        wire.answer = { item -> if (item.runId == "r1") throw NetworkFailure("down") else 200 }
        rig.drain()
        assertEquals(listOf("r1", "r3"), wire.sent.map { it.runId })
        // Once the first one gets through, the second follows.
        wire.answer = { 200 }
        rig.now += 30_000L
        rig.drain()
        assertEquals(listOf("r1", "r3", "r1", "r2"), wire.sent.map { it.runId })
    }

    @Test
    fun requestsOfOneMacroGoOutInTheOrderTheyWereMade() {
        val rig = Rig(network = Network(offline = false))
        listOf("r1", "r2", "r3").forEach {
            rig.outbox.enqueue(rig.request(run = it))
            rig.now += 1
        }
        rig.drain()
        assertEquals(listOf("r1", "r2", "r3"), rig.wire.sent.map { it.runId })
    }

    @Test
    fun aNewRequestIsKnownToHavePendingOnesBehindWhichItMustWait() {
        val rig = Rig()
        assertFalse(rig.outbox.hasPending("deposit"))
        rig.outbox.enqueue(rig.request())
        assertTrue(rig.outbox.hasPending("deposit"))
        assertFalse(rig.outbox.hasPending("other"))
    }

    @Test
    fun aBodyOverTheLimitIsRefusedAndNothingIsWritten() {
        val rig = Rig()
        val big = "x".repeat(OUTBOX_MAX_BODY_BYTES + 1)
        val refusal = runCatching { rig.outbox.enqueue(rig.request(body = big)) }.exceptionOrNull() as QueueRefused
        assertEquals(QueueRefused.Reason.TOO_LARGE, refusal.reason)
        assertTrue(files("outbox").isEmpty())
        // Exactly the limit is fine.
        rig.outbox.enqueue(rig.request(body = "x".repeat(OUTBOX_MAX_BODY_BYTES)))
        assertEquals(1, rig.outbox.pending)
    }

    @Test
    fun theQueueHasAnUpperBound() {
        val rig = Rig()
        repeat(OUTBOX_MAX_ITEMS) { rig.outbox.enqueue(rig.request(run = "r$it", body = null)) }
        val refusal = runCatching { rig.outbox.enqueue(rig.request(body = null)) }.exceptionOrNull() as QueueRefused
        assertEquals(QueueRefused.Reason.FULL, refusal.reason)
    }

    @Test
    fun deletingAMacroRemovesItsRequestsAndStopsTheOneOnItsWay() {
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val rig = Rig(network = Network(offline = false), wire = Wire { runBlocking { started.complete(Unit); hold.await() }; 200 })
        rig.outbox.enqueue(rig.request(macro = "deposit", run = "r1"))
        rig.outbox.enqueue(rig.request(macro = "deposit", run = "r2"))
        rig.outbox.enqueue(rig.request(macro = "other", run = "r3"))
        val pass = Thread { rig.drain() }.also(Thread::start)
        runBlocking { withTimeout(5_000) { started.await() } }
        rig.outbox.deleteMacro("deposit")
        hold.complete(Unit)
        pass.join(10_000)
        assertEquals(listOf("other"), OutboxStore(File(temporary.root, "outbox")).list().map { it.macroId }.distinct())
        assertTrue("no outcome lands for a deleted macro", rig.results.forRun("deposit", "r1").isEmpty())
        assertTrue(rig.results.forRun("deposit", "r2").isEmpty())
        assertFalse(File(temporary.root, "runs/deposit").exists())
    }

    @Test
    fun aMacroWhoseDeletionHasBegunIsNotSentAndAnUnknownLedgerSendsNothing() {
        val gone = mutableSetOf("deposit")
        var known = true
        val rig = Rig(network = Network(offline = false), deleting = { if (known) gone else null })
        rig.outbox.enqueue(rig.request(macro = "deposit"))
        rig.outbox.enqueue(rig.request(macro = "other", run = "r2"))
        rig.drain()
        assertEquals(listOf("other"), rig.wire.sent.map { it.macroId })
        known = false
        gone.clear()
        rig.outbox.enqueue(rig.request(macro = "third", run = "r3"))
        rig.drain()
        assertEquals("nothing while the ledger is unknown", 1, rig.wire.sent.size)
        known = true
        rig.drain()
        assertEquals(listOf("other", "deposit", "third"), rig.wire.sent.map { it.macroId })
    }

    @Test
    fun orphansOfMacrosThatAreGoneAreRemoved() {
        val rig = Rig()
        rig.outbox.enqueue(rig.request(macro = "deposit"))
        rig.outbox.enqueue(rig.request(macro = "gone", run = "r2"))
        rig.outbox.deleteOrphans(setOf("deposit"))
        assertEquals(listOf("deposit"), OutboxStore(File(temporary.root, "outbox")).list().map { it.macroId })
        assertEquals(1, rig.outbox.pending)
    }

    @Test
    fun theAlarmIsSetForTheNextTryAndCancelledWhenTheQueueIsEmpty() {
        val rig = Rig(network = Network(offline = false), wire = Wire().also { it.failWith = NetworkFailure("down") })
        rig.outbox.enqueue(rig.request())
        rig.drain()
        assertEquals(rig.now + 30_000L, rig.alarms.last())
        rig.wire.failWith = null
        rig.now += 30_000L
        rig.drain()
        assertNull(rig.alarms.last())
        // Offline: polled now and then, not at every backoff step.
        rig.network.offline = true
        rig.outbox.enqueue(rig.request(run = "r2"))
        rig.drain()
        assertEquals(rig.now + 10 * 60_000L, rig.alarms.last())
    }

    @Test
    fun whatAScreenCanSeeHoldsNoHeaderBodyOrUrlPath() {
        val rig = Rig()
        rig.outbox.enqueue(rig.request())
        val waiting = rig.outbox.viewsFor("deposit", "run-1").single()
        assertTrue(waiting is DeliveryView.Waiting)
        assertEquals("example.com", waiting.host)
        rig.network.offline = false
        rig.drain()
        val ended = rig.outbox.viewsFor("deposit", "run-1").single()
        assertTrue(ended is DeliveryView.Ended)
        val onDisk = files("runs/deposit").joinToString { it.readText() }
        listOf(waiting.toString(), ended.toString(), onDisk).forEach { text ->
            assertFalse(text, "top-secret-token" in text)
            assertFalse(text, "Authorization" in text)
            assertFalse(text, "amount" in text)
            assertFalse(text, "x=1" in text)
        }
        assertNotNull(rig.results.forRun("deposit", "run-1").single())
    }

    @Test
    fun theItemFileHoldsTheResolvedRequestButItsToStringShowsNone() {
        val rig = Rig()
        rig.outbox.enqueue(rig.request())
        val item = OutboxStore(File(temporary.root, "outbox")).list().single()
        assertEquals("Bearer top-secret-token", item.headers["Authorization"])
        assertFalse("top-secret-token" in item.toString())
        assertFalse("amount" in item.toString())
    }

    @Test
    fun aKickHoldsTheWakeLockOnlyWhileItWorks() {
        val live = Rig(live = true, network = Network(offline = false))
        live.outbox.enqueue(live.request())
        runBlocking { withTimeout(5_000) { while (live.wire.sent.isEmpty() || live.wakeHeld.get() != 0) kotlinx.coroutines.delay(10) } }
        assertEquals("the queued request went out by itself", 1, live.wire.sent.size)
        assertEquals(0, live.wakeHeld.get())
        // A scope that cannot run the job still lets the lock go.
        val dead = Rig()
        dead.outbox.enqueue(dead.request())
        runBlocking { withTimeout(5_000) { while (dead.wakeHeld.get() != 0) kotlinx.coroutines.delay(10) } }
        assertEquals(0, dead.wakeHeld.get())
    }
}
