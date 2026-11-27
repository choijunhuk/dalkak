package app.dalkak.outbox

import app.dalkak.runtime.WakePort
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import java.io.InputStream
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

        /** A send waits here until the test opens it. */
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun send(item: OutboxItem): Int {
            sent += item
            gate?.await()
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
        val store: OutboxStore = OutboxStore(File(temporary.root, "outbox")),
        val admits: () -> Boolean = { true },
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
            store = store, results = results, transport = wire, connectivity = network,
            scope = scope, clock = { now }, alarm = { alarms += it },
            wake = object : WakePort {
                override fun acquire() { wakeHeld.incrementAndGet() }
                override fun release() { wakeHeld.decrementAndGet() }
            },
            deleting = { deleting() }, onFailed = { failed += it }, onChanged = { changes.incrementAndGet() },
            io = Dispatchers.Default, newId = { "d-${++counter}" }, admits = { _, _ -> admits() },
        )

        fun request(
            macro: String = "deposit", run: String = "run-1", path: String = "do[0]", body: String? = "{\"amount\":7}",
            headers: Map<String, String> = mapOf("Authorization" to "Bearer top-secret-token"), id: String? = null,
        ) = QueuedRequest(macro, run, path, "POST", "https://example.com/deposit?x=1", headers, body, 15_000L, id)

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
        val gone = mutableSetOf<String>()
        var known = true
        val rig = Rig(network = Network(offline = false), deleting = { if (known) gone else null })
        rig.outbox.enqueue(rig.request(macro = "deposit"))
        rig.outbox.enqueue(rig.request(macro = "other", run = "r2"))
        gone += "deposit"
        rig.drain()
        assertEquals(listOf("other"), rig.wire.sent.map { it.macroId })
        rig.outbox.enqueue(rig.request(macro = "third", run = "r3"))
        known = false
        gone.clear()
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

    // ---- review round 1 ------------------------------------------------------------------------

    @Test
    fun aRequestWithAnIdThatIsQueuedOrEndedAlreadyIsNotQueuedAgain() {
        val rig = Rig(network = Network(offline = false))
        assertEquals("step-id", rig.outbox.enqueue(rig.request(id = "step-id")))
        assertEquals("the same call of the step again", "step-id", rig.outbox.enqueue(rig.request(id = "step-id")))
        assertEquals(1, files("outbox").size)
        assertEquals(1, rig.outbox.pending)
        rig.drain()
        assertEquals(1, rig.wire.sent.size)
        // It was delivered and its file is gone: asking again still queues nothing.
        assertEquals("step-id", rig.outbox.enqueue(rig.request(id = "step-id")))
        assertTrue(files("outbox").isEmpty())
        assertEquals(0, rig.outbox.pending)
        rig.drain()
        assertEquals("and sends nothing", 1, rig.wire.sent.size)
    }

    @Test
    fun aWriteThatFinishesAfterTheStepsTimeLimitLeavesOneItemWhenTheStepIsCalledAgain() {
        val slow = object : OutboxStore(File(temporary.root, "outbox")) {
            override fun create(item: OutboxItem): Boolean {
                Thread.sleep(300)
                return super.create(item)
            }
        }
        val rig = Rig(store = slow)
        // The first call is still writing when the executor gives up on it and calls the step again with the same id.
        val first = Thread { rig.outbox.enqueue(rig.request(id = "step-id")) }.also { it.start() }
        Thread.sleep(50)
        assertEquals("step-id", rig.outbox.enqueue(rig.request(id = "step-id")))
        first.join()
        assertEquals(1, files("outbox").size)
        assertEquals(1, rig.outbox.pending)
    }

    @Test
    fun anItemDeletedAfterItWasChosenAndBeforeItWasHandedToTheSendIsNotSent() {
        val gone = mutableSetOf<String>()
        lateinit var rig: Rig
        val store = object : OutboxStore(File(temporary.root, "outbox")) {
            var deleteWhenLoaded = false
            override fun load(id: String): OutboxItem? = super.load(id).also {
                // The gap: the item is chosen and read, and the macro's deletion comes in before the send is registered.
                if (deleteWhenLoaded) {
                    gone += "deposit"
                    rig.outbox.deleteMacro("deposit")
                }
            }
        }
        rig = Rig(network = Network(offline = false), store = store, deleting = { gone })
        rig.outbox.enqueue(rig.request())
        store.deleteWhenLoaded = true
        rig.drain()
        assertTrue("a deleted request is not sent", rig.wire.sent.isEmpty())
        assertTrue(files("outbox").isEmpty())
        assertTrue("and no outcome is written", rig.results.forRun("deposit", "run-1").isEmpty())
    }

    @Test
    fun aMacroBeingDeletedOrARunItsDeletionCutOffQueuesNothing() {
        val gone = mutableSetOf<String>()
        var alive = true
        val rig = Rig(network = Network(offline = false), deleting = { gone }, admits = { alive })
        gone += "deposit"
        val refused = runCatching { rig.outbox.enqueue(rig.request()) }.exceptionOrNull()
        assertEquals(QueueRefused.Reason.GONE, (refused as QueueRefused).reason)
        // The deletion ended (the id is free again) but the run is one of the old generation.
        gone.clear()
        alive = false
        val old = runCatching { rig.outbox.enqueue(rig.request()) }.exceptionOrNull()
        assertEquals(QueueRefused.Reason.GONE, (old as QueueRefused).reason)
        assertTrue(files("outbox").isEmpty())
        rig.drain()
        assertTrue("no record folder comes back", !File(temporary.root, "runs/deposit").exists())
        alive = true
        rig.outbox.enqueue(rig.request())
        assertEquals(1, rig.outbox.pending)
    }

    @Test
    fun anOutcomeIsNotWrittenIntoARecordFolderThatIsNotThere() {
        val results = DeliveryStore(File(temporary.root, "runs")) { false }
        val result = DeliveryResult("d-1", "deposit", "run-1", "do[0]", "POST", "example.com", DeliveryState.DELIVERED, 200, null, 1, 0, 0)
        val failure = runCatching { results.write(result) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertFalse(File(temporary.root, "runs/deposit").exists())
        // A folder that is there is written to, whatever the answer.
        File(temporary.root, "runs/deposit").mkdirs()
        results.write(result)
        assertEquals(1, results.forRun("deposit", "run-1").size)
        // A live macro without a record yet may get its folder.
        DeliveryStore(File(temporary.root, "runs2")) { true }.write(result)
        assertTrue(File(temporary.root, "runs2/deposit").isDirectory)
    }

    @Test
    fun aListReadsTheHeadOfEachFileAndNeverTheBody() {
        var bytes = 0L
        val counting = OutboxStore(File(temporary.root, "outbox")) { file ->
            object : java.io.FilterInputStream(file.inputStream()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int) = super.read(buffer, offset, length).also { if (it > 0) bytes += it }
                override fun read() = super.read().also { if (it >= 0) bytes++ }
            }
        }
        val rig = Rig(store = counting)
        val big = "x".repeat(OUTBOX_MAX_BODY_BYTES)
        repeat(40) { rig.outbox.enqueue(rig.request(run = "run-$it", body = big)) }
        val total = files("outbox").sumOf { it.length() }
        assertTrue("the files hold the bodies: $total", total > 40L * OUTBOX_MAX_BODY_BYTES)
        bytes = 0
        val listed = counting.list()
        assertEquals(40, listed.size)
        assertTrue(listed.all { it.body == null && it.hasBody })
        assertTrue("read $bytes of $total bytes", bytes < 40L * 16_384)
        // The body is read for the one that is sent.
        assertEquals(big, counting.load(listed.first().id)!!.body)
        assertEquals(40, rig.outbox.pending)
    }

    @Test
    fun aRequestWithoutABodyAndOneWithAnEmptyBodyAreKeptApart() {
        val rig = Rig()
        rig.outbox.enqueue(rig.request(run = "a", body = null))
        rig.outbox.enqueue(rig.request(run = "b", body = ""))
        rig.outbox.enqueue(rig.request(run = "c", body = "line one\nline two"))
        val store = OutboxStore(File(temporary.root, "outbox"))
        val byRun = store.list().associateBy { it.runId }
        assertFalse(byRun.getValue("a").hasBody)
        assertTrue(byRun.getValue("b").hasBody)
        assertNull(store.load(byRun.getValue("a").id)!!.body)
        assertEquals("", store.load(byRun.getValue("b").id)!!.body)
        assertEquals("line one\nline two", store.load(byRun.getValue("c").id)!!.body)
    }

    @Test
    fun requestsKeepTheirOrderWhenTheyAreMadeInOneMillisecondOrTheClockGoesBack() {
        val rig = Rig(network = Network(offline = false))
        // Ids that sort the other way round, the same millisecond, then a clock that went back.
        rig.outbox.enqueue(rig.request(run = "r1", id = "z-first"))
        rig.outbox.enqueue(rig.request(run = "r2", id = "m-second"))
        rig.now -= 60_000
        rig.outbox.enqueue(rig.request(run = "r3", id = "a-third"))
        // A new process continues the count.
        val next = Rig(network = Network(offline = false))
        next.outbox.start()
        next.outbox.enqueue(next.request(run = "r4", id = "0-fourth"))
        next.drain()
        assertEquals(listOf("z-first", "m-second", "a-third", "0-fourth"), next.wire.sent.map { it.id })
    }

    @Test
    fun theFolderIsNotMadeOrSweptWhenTheStoreIsMadeOnlyWhenItIsUsed() {
        val directory = File(temporary.root, "late/outbox")
        val store = OutboxStore(directory)
        assertFalse("making the store is no disk work", directory.exists())
        assertTrue(store.list().isEmpty())
        assertTrue(directory.isDirectory)
    }

    @Test
    fun anAlarmRecoveryIsSetBeforeTheSendAndTheBroadcastIsHeldUntilItEnds() {
        val gate = CompletableDeferred<Unit>()
        val rig = Rig(live = true, network = Network(offline = false), wire = Wire().also { it.gate = gate })
        rig.outbox.enqueue(rig.request())
        runBlocking { withTimeout(5_000) { while (rig.wire.sent.isEmpty()) kotlinx.coroutines.delay(10) } }
        val finished = java.util.concurrent.CountDownLatch(1)
        rig.alarms.clear()
        rig.outbox.kickFromAlarm { finished.countDown() }
        assertEquals("a recovery alarm is set before anything is sent", listOf<Long?>(rig.now + 600_000L), rig.alarms.toList())
        assertEquals("the broadcast is held while the send is out", 1L, finished.count)
        gate.complete(Unit)
        assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("the real schedule replaced it (the queue is empty)", null, rig.alarms.last())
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
