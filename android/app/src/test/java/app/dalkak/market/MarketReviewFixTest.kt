package app.dalkak.market

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The first review round: a block is an end state, a lost account does not switch everything off, a refused install fails closed. */
class MarketReviewFixTest {
    private val directory = Files.createTempDirectory("market-review").toFile()
    private val links = MarketLinks(File(directory, "links"))
    private val server = FakeSyncServer()
    private val host = FakeHost()
    private val notifier = RecordingNotifier()
    private val stateStore = SyncStateStore(File(directory, "sync.json"))
    private var now = 10_000_000_000L
    private val sync = MarketSync(server, links, { "device" }, host, notifier, stateStore) { now }

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun link(
        id: String = "m1", installId: String? = "i-$id", userId: String? = "u1", status: String = "published",
        enabled: Boolean = true, removed: Boolean = false,
    ) {
        host.enabled[id] = enabled
        links.put(
            id,
            MarketLink(
                macroId = "market-$id", slug = id, title = id, version = "1.0.0", installId = installId, yamlSha256 = "h",
                installedAtMs = now - 1000, risk = "low", reportedUntilMs = now - 1000, serverStatus = status,
                publishedVersion = "1.0.0", lastSyncedAtMs = now - 1000, userId = userId, removed = removed,
            ),
        )
    }

    private fun answerWith(vararg answer: HeartbeatAnswer) {
        server.heartbeatAnswer = { answer.toList() }
    }

    private fun ok(id: String, status: String?, reason: String? = null) = HeartbeatAnswer("i-$id", "ok", status, "1.0.0", reason)

    private fun notFound(id: String) = HeartbeatAnswer("i-$id", "not_found", null, null, null)

    // ---- A1: blocked is an end state ---------------------------------------------------------------

    @Test
    fun aBlockedMacroStaysBlockedWhateverElseTheServerSaysExceptAnExplicitLift() = runBlocking {
        link(status = "blocked")
        for (answer in listOf(notFound("m1"), ok("m1", null), ok("m1", "pending_review"))) {
            answerWith(answer)
            sync.sync()
            assertEquals(answer.toString(), "blocked", links.get("m1")!!.serverStatus)
            assertTrue(links.isBlocked("m1"))
        }
        for (lift in listOf("published", "withdrawn", "hidden")) {
            link(status = "blocked")
            answerWith(ok("m1", lift))
            sync.sync()
            assertEquals(lift, links.get("m1")!!.serverStatus)
            assertFalse(lift, links.isBlocked("m1"))
        }
    }

    @Test
    fun aBlockedMacroThatLosesItsAccountIsNotTurnedIntoNotFound() = runBlocking {
        link(status = "blocked")
        server.user = "u2"
        answerWith(notFound("m1"))
        sync.sync()
        assertEquals("blocked", links.get("m1")!!.serverStatus)
        assertFalse(links.get("m1")!!.reregister)
        // Blocked is not registered again either.
        assertTrue(server.installs.isEmpty())
    }

    @Test
    fun aBlockedOrUnknownInstallEmptiesTheDeliveryQueueAndAnswersTheRuntimeCheck() = runBlocking {
        link("a")
        link("b")
        answerWith(ok("a", "blocked", "x"), notFound("b"))
        sync.sync()
        assertEquals(listOf("a", "b"), host.dropped.sorted())
        assertTrue(links.isDenied("a"))
        assertTrue(links.isDenied("b"))
        assertFalse(links.isDenied("nobody"))
        // A removed link is no longer the market's.
        links.put("a", links.get("a")!!.copy(removed = true))
        assertFalse(links.isDenied("a"))
    }

    // ---- A3: a macro that could not be turned off is turned off later -------------------------------

    @Test
    fun whenTheSwitchOffFailsTheLinkSaysSoAndTheNextStartAppliesIt() = runBlocking {
        link()
        host.disableWorks = false
        answerWith(ok("m1", "blocked"))
        sync.sync()
        assertTrue(links.get("m1")!!.disablePending)
        // The macro is on, but denied: the run checks refuse it meanwhile.
        assertTrue(links.isDenied("m1"))
        host.disableWorks = true
        sync.reapplyDenied()
        assertFalse(host.isEnabled("m1"))
        assertFalse(links.get("m1")!!.disablePending)
        assertEquals(1, notifier.events.size)
    }

    // ---- C5: the reason is cut -------------------------------------------------------------------

    @Test
    fun theBlockReasonIsCutAtTwoHundredCharacters() = runBlocking {
        link()
        answerWith(ok("m1", "blocked", "가".repeat(500)))
        sync.sync()
        assertEquals(200, links.get("m1")!!.blockReason!!.length)
    }

    // ---- B: a lost account ---------------------------------------------------------------------------

    @Test
    fun aNotFoundAfterTheAccountChangedRegistersAgainInsteadOfSwitchingOff() = runBlocking {
        link()
        server.user = "u2"
        server.installAnswer = { "i-new" }
        answerWith(notFound("m1"))
        assertEquals(SyncResult.OK, sync.sync())
        val stored = links.get("m1")!!
        assertEquals("i-new", stored.installId)
        assertEquals("u2", stored.userId)
        assertFalse(stored.reregister)
        assertEquals("published", stored.serverStatus)
        assertTrue(host.disabled.isEmpty())
        assertTrue(notifier.events.isEmpty())
        assertEquals(listOf(Triple("market-m1", "1.0.0", "device")), server.installs)
        // The new id is the one reported next.
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "ok", "published", "1.0.0", null) } }
        sync.sync()
        assertEquals("i-new", server.heartbeats.last().single().installId)
    }

    @Test
    fun aNotFoundWithTheSameAccountStillSwitchesOffAndTells() = runBlocking {
        link()
        answerWith(notFound("m1"))
        sync.sync()
        assertEquals(listOf("m1"), host.disabled)
        assertEquals(listOf("not_found:m1"), notifier.events)
        assertTrue(server.installs.isEmpty())
    }

    @Test
    fun aRefusedRegistrationAgainSwitchesOffAndTells() = runBlocking {
        link()
        server.user = "u2"
        server.installAnswer = { throw MarketException("NOT_INSTALLABLE") }
        answerWith(notFound("m1"))
        sync.sync()
        assertEquals(listOf("m1"), host.disabled)
        assertEquals(listOf("not_found:m1"), notifier.events)
        assertEquals("not_found", links.get("m1")!!.serverStatus)
        assertFalse(links.get("m1")!!.reregister)
        // Not tried again by the next sync.
        sync.sync()
        assertEquals(1, server.installs.size)
    }

    @Test
    fun anUnreachableServerLeavesTheRegistrationForLaterAndSwitchesNothingOff() = runBlocking {
        link()
        server.user = "u2"
        server.installAnswer = { throw MarketException(MarketException.NETWORK) }
        answerWith(notFound("m1"))
        assertEquals(SyncResult.FAILED, sync.sync())
        assertTrue(links.get("m1")!!.reregister)
        assertEquals("i-m1", links.get("m1")!!.installId)
        assertTrue(host.disabled.isEmpty())
        assertTrue(notifier.events.isEmpty())
        // The macro is not reported with an id the server does not know.
        server.installAnswer = { "i-again" }
        server.heartbeats.clear()
        sync.sync()
        assertEquals("i-again", links.get("m1")!!.installId)
        assertTrue(server.heartbeats.isEmpty())
    }

    @Test
    fun registrationsGoAFewAtATimeSoTheServersLimitIsKept() = runBlocking {
        for (n in 1..7) link("m$n")
        server.user = "u2"
        var counter = 0
        server.installAnswer = { "i-new-${++counter}" }
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "not_found", null, null, null) } }
        assertEquals(SyncResult.FAILED, sync.sync())
        assertEquals(5, server.installs.size)
        assertEquals(2, links.all().values.count { it.reregister })
        assertTrue(host.disabled.isEmpty())
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "ok", "published", "1.0.0", null) } }
        assertEquals(SyncResult.OK, sync.sync())
        assertEquals(7, server.installs.size)
        assertTrue(links.all().values.none { it.reregister })
    }

    @Test
    fun aMacroWaitingToBeRegisteredDoesNotRunUntilItIsRegistered() = runBlocking {
        // Round 2: a link waiting to be registered is left out of the heartbeat, so it could not hear about a block.
        for (n in 1..6) link("m$n")
        link("first", installId = null)
        server.user = "u2"
        var counter = 0
        server.installAnswer = { "i-new-${++counter}" }
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "not_found", null, null, null) } }
        sync.sync()
        val waiting = links.all().filterValues { it.reregister || it.installId == null }.keys
        assertEquals(2, waiting.size)
        for (id in waiting) {
            assertTrue(id, links.mayNotRun(id))
            // Not a block: the switch is not taken away.
            assertFalse(id, links.isDenied(id))
        }
        assertTrue(host.disabled.isEmpty())
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "ok", "published", "1.0.0", null) } }
        sync.sync()
        for (id in waiting) assertFalse(id, links.mayNotRun(id))
    }

    @Test
    fun aRegistrationAnswerThatIsNotAboutTheMacroIsTriedAgainNotSwitchedOff() = runBlocking {
        for (code in listOf("FORBIDDEN", "UNKNOWN", "CONFLICT")) {
            link()
            server.user = "u2"
            server.installs.clear()
            server.installAnswer = { throw MarketException(code) }
            answerWith(notFound("m1"))
            sync.sync()
            assertTrue(code, host.disabled.isEmpty())
            assertTrue(code, links.get("m1")!!.reregister)
            assertTrue(code, links.mayNotRun("m1"))
            server.installAnswer = { "i-later" }
            sync.sync()
            assertEquals(code, "i-later", links.get("m1")!!.installId)
            assertFalse(code, links.mayNotRun("m1"))
            server.user = "u1"
        }
    }

    @Test
    fun theTimeBudgetStopsRegistrations() = runBlocking {
        link("a", installId = null)
        link("b", installId = null)
        server.installAnswer = {
            now += MarketSync.BUDGET_MILLIS + 1
            "i-x"
        }
        assertEquals(SyncResult.FAILED, sync.sync())
        assertEquals(1, server.installs.size)
        assertEquals(1, links.all().values.count { it.installId == null })
    }

    @Test
    fun aRefusedPendingRegistrationFailsClosedAndIsToldOnce() = runBlocking {
        link(installId = null)
        server.installAnswer = { throw MarketException("NOT_INSTALLABLE") }
        sync.sync()
        assertEquals(listOf("m1"), host.disabled)
        assertEquals(listOf("not_found:m1"), notifier.events)
        assertTrue(links.isDenied("m1"))
        sync.sync()
        assertEquals(1, server.installs.size)
        assertEquals(1, notifier.events.size)
    }

    // ---- D: clean-up ----------------------------------------------------------------------------------

    @Test
    fun theHeartbeatGoesBeforeTheSevenDayRuleAndThatBeforeRegistering() = runBlocking {
        val order = mutableListOf<String>()
        link("a", installId = null)
        link("b")
        server.heartbeatAnswer = { order += "heartbeat"; emptyList() }
        server.installAnswer = { order += "install"; "i-a" }
        sync.sync()
        assertEquals(listOf("heartbeat", "install"), order)
    }

    @Test
    fun aRemovedLinkWithTheSameInstallIdAsANewInstallIsDroppedAndNotReported() = runBlocking {
        link("old", installId = "i-same", removed = true)
        link("new", installId = null)
        server.installAnswer = { "i-same" }
        server.heartbeatAnswer = { emptyList() }
        sync.sync()
        assertNull(links.get("old"))
        assertEquals("i-same", links.get("new")!!.installId)
        // Two links that share an id anyway (an old file): one item, the live one speaks.
        link("old2", installId = "i-same", removed = true)
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "ok", "published", "1.0.0", null) } }
        sync.sync()
        val sent = server.heartbeats.last().single()
        assertFalse(sent.removed)
        assertNull(links.get("old2"))
    }

    @Test
    fun aFailedLinkWriteOfOneMacroDoesNotStopTheOthers() = runBlocking {
        link("a")
        link("b")
        // A directory where the link file must go makes that one write fail.
        val file = File(directory, "links/a.json")
        assertTrue(file.delete())
        assertTrue(file.mkdirs())
        File(file, "x").writeText("x")
        answerWith(ok("a", "blocked"), ok("b", "blocked"))
        assertEquals(SyncResult.FAILED, sync.sync())
        assertEquals("blocked", links.get("b")!!.serverStatus)
    }

    @Test
    fun aLinkFileThatCannotBeReadMakesItsMacroABlockedMarketMacro() {
        File(directory, "links").mkdirs()
        File(directory, "links/broken.json").writeText("{ not json")
        val reread = MarketLinks(File(directory, "links"))
        assertTrue(reread.isMarketMacro("broken"))
        assertTrue(reread.isBlocked("broken"))
        assertTrue(reread.isDenied("broken"))
        assertEquals(setOf("broken"), reread.unreadableIds)
        // Deleting the macro removes the file and the mark.
        reread.markRemoved("broken")
        assertFalse(reread.isBlocked("broken"))
        assertTrue(reread.unreadableIds.isEmpty())
        assertFalse(File(directory, "links/broken.json").exists())
    }

    @Test
    fun theLinkKeepsWhatItNeedsAcrossARestart() {
        link()
        links.update("m1") { it.copy(reregister = true, disablePending = true, savedSha256 = "abc") }
        val again = MarketLinks(File(directory, "links")).get("m1")!!
        assertEquals("u1", again.userId)
        assertTrue(again.reregister)
        assertTrue(again.disablePending)
        assertEquals("abc", again.savedSha256)
    }
}
