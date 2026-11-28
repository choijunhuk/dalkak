package app.dalkak.market

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketSyncTest {
    private val directory = Files.createTempDirectory("market-sync").toFile()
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
        id: String = "m1", installId: String? = "i-$id", risk: String = "low", version: String = "1.0.0",
        installedAt: Long = now - TimeUnit.DAYS.toMillis(1), lastSynced: Long = installedAt, enabled: Boolean = true,
    ) = also {
        host.enabled[id] = enabled
        links.put(
            id,
            MarketLink(
                macroId = "market-$id", slug = id, title = id, version = version, installId = installId, yamlSha256 = "h",
                installedAtMs = installedAt, risk = risk, reportedUntilMs = installedAt, serverStatus = "published",
                publishedVersion = version, lastSyncedAtMs = lastSynced,
            ),
        )
    }

    private fun answers(vararg answer: HeartbeatAnswer) {
        server.heartbeatAnswer = { answer.toList() }
    }

    private fun ok(id: String, status: String, published: String? = "1.0.0", reason: String? = null) =
        HeartbeatAnswer("i-$id", "ok", status, published, reason)

    // ---- the five statuses ---------------------------------------------------------------------

    @Test
    fun blockedTurnsTheMacroOffTellsTheUserOnceWithTheReasonAndKeepsItOff() = runBlocking {
        link()
        answers(ok("m1", "blocked", reason = "악성 주소"))
        assertEquals(SyncResult.OK, sync.sync())
        assertEquals(listOf("m1"), host.disabled)
        assertEquals(listOf("blocked:m1:악성 주소"), notifier.events)
        assertTrue(links.isBlocked("m1"))
        assertEquals("악성 주소", links.get("m1")!!.blockReason)

        // The next day it is not told again, and a macro that was turned on by some other way is turned off again.
        host.enabled["m1"] = true
        now += TimeUnit.DAYS.toMillis(1)
        sync.sync()
        assertEquals(listOf("m1", "m1"), host.disabled)
        assertEquals(1, notifier.events.size)
    }

    @Test
    fun withdrawnKeepsRunningAndShowsNoUpdate() = runBlocking {
        link()
        answers(ok("m1", "withdrawn", published = "2.0.0"))
        sync.sync()
        assertTrue(host.disabled.isEmpty())
        assertTrue(notifier.events.isEmpty())
        val stored = links.get("m1")!!
        assertTrue(stored.withdrawn)
        // A newer number is not an update when the author took the macro down.
        assertFalse(stored.updateAvailable)
        assertFalse(links.isBlocked("m1"))
    }

    @Test
    fun notFoundTurnsTheMacroOffAndTellsTheUserOnce() = runBlocking {
        link()
        server.heartbeatAnswer = { listOf(HeartbeatAnswer("i-m1", "not_found", null, null, null)) }
        sync.sync()
        assertEquals(listOf("m1"), host.disabled)
        assertEquals(listOf("not_found:m1"), notifier.events)
        assertEquals("not_found", links.get("m1")!!.serverStatus)
        sync.sync()
        assertEquals(1, notifier.events.size)
    }

    @Test
    fun hiddenLeavesTheMacroAsItIs() = runBlocking {
        link()
        answers(ok("m1", "hidden"))
        sync.sync()
        assertTrue(host.disabled.isEmpty())
        assertTrue(notifier.events.isEmpty())
        assertEquals("hidden", links.get("m1")!!.serverStatus)
        assertFalse(links.get("m1")!!.updateAvailable)
    }

    @Test
    fun publishedWithANewerVersionOnlyShowsAnUpdate() = runBlocking {
        link(version = "1.9.0")
        answers(ok("m1", "published", published = "1.10.0"))
        sync.sync()
        assertTrue(host.disabled.isEmpty())
        val stored = links.get("m1")!!
        assertTrue(stored.updateAvailable)
        // Version numbers compare as numbers: 1.10.0 is newer than 1.9.0 and 1.9.0 is not newer than itself.
        assertEquals("1.9.0", stored.version)
        answers(ok("m1", "published", published = "1.9.0"))
        sync.sync()
        assertFalse(links.get("m1")!!.updateAvailable)
    }

    // ---- what is sent ---------------------------------------------------------------------------

    @Test
    fun everyInstallGoesInOneCallWithItsStateAndRunsSinceTheLastReport() = runBlocking {
        link("a")
        link("b", enabled = false)
        host.runs = { id, from, to -> if (id == "a") ((to - from) / 1000).toInt() else 0 }
        server.heartbeatAnswer = { items -> items.map { ok(it.installId.removePrefix("i-"), "published") } }
        sync.sync()
        assertEquals(1, server.heartbeats.size)
        val items = server.heartbeats.single().associateBy { it.installId }
        assertEquals(true, items.getValue("i-a").enabled)
        assertEquals(false, items.getValue("i-b").enabled)
        assertEquals(86_400, items.getValue("i-a").runs)
        // The report moved its mark: the next one counts from here.
        assertEquals(now, links.get("a")!!.reportedUntilMs)
        now += 2000
        sync.sync()
        assertEquals(2, server.heartbeats.last().first { it.installId == "i-a" }.runs)
    }

    @Test
    fun aRateLimitedInstallKeepsItsRunsForTheNextCall() = runBlocking {
        link()
        server.heartbeatAnswer = { listOf(HeartbeatAnswer("i-m1", "rate_limited", null, null, null)) }
        val before = links.get("m1")!!
        sync.sync()
        assertEquals(before.reportedUntilMs, links.get("m1")!!.reportedUntilMs)
        assertEquals(before.lastSyncedAtMs, links.get("m1")!!.lastSyncedAtMs)
    }

    // ---- removal ---------------------------------------------------------------------------------

    @Test
    fun aRemovedMacroIsReportedThenItsLinkGoes() = runBlocking {
        link()
        links.markRemoved("m1")
        assertTrue(links.get("m1")!!.removed)
        assertFalse(links.isMarketMacro("m1"))
        host.disk = emptySet()
        sync.sync()
        val sent = server.heartbeats.single().single()
        assertTrue(sent.removed)
        assertFalse(sent.enabled)
        assertNull(links.get("m1"))
        assertFalse(File(directory, "links/m1.json").exists())
    }

    @Test
    fun aRemovedLinkStaysWhenTheServerCannotBeReached() = runBlocking {
        link()
        links.markRemoved("m1")
        server.heartbeatAnswer = { throw MarketException(MarketException.NETWORK) }
        assertEquals(SyncResult.FAILED, sync.sync())
        assertTrue(links.get("m1")!!.removed)
        // A new process still has it.
        assertTrue(MarketLinks(File(directory, "links")).get("m1")!!.removed)
    }

    @Test
    fun aMacroThatIsGoneFromTheDiskIsFoundAndReportedAsRemoved() = runBlocking {
        link("gone")
        link("kept")
        host.disk = setOf("kept")
        sync.sync()
        val sent = server.heartbeats.single().associateBy { it.installId }
        assertTrue(sent.getValue("i-gone").removed)
        assertFalse(sent.getValue("i-kept").removed)
    }

    @Test
    fun aMacroWhoseFolderCannotBeListedIsNotTakenForGone() = runBlocking {
        link()
        host.disk = null
        // `FakeHost` falls back to its own list when `disk` is null; an unknown listing is the real null.
        val unknown = object : SyncHostByDelegate(host) { override fun macroIdsOnDisk(): Set<String>? = null }
        val guarded = MarketSync(server, links, { "device" }, unknown, notifier, stateStore) { now }
        guarded.sync()
        assertFalse(server.heartbeats.single().single().removed)
    }

    @Test
    fun aLinkTheServerNeverKnewGoesAtOnceWhenItsMacroIsDeleted() {
        link(installId = null)
        links.markRemoved("m1")
        assertNull(links.get("m1"))
    }

    // ---- install registration that was waiting ------------------------------------------------

    @Test
    fun anInstallThatWasWaitingIsRegisteredByTheNextSync() = runBlocking {
        link(installId = null)
        server.installAnswer = { "i-late" }
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "ok", "published", "1.0.0", null) } }
        assertEquals(SyncResult.OK, sync.sync())
        assertEquals("i-late", links.get("m1")!!.installId)
        assertEquals("u1", links.get("m1")!!.userId)
        // Registering comes after the heartbeat (the block news goes first); the new install is reported by the next sync.
        assertTrue(server.heartbeats.isEmpty())
        sync.sync()
        assertEquals("i-late", server.heartbeats.single().single().installId)
    }

    // ---- the seven day rule -------------------------------------------------------------------------

    private fun offline() {
        server.heartbeatAnswer = { throw MarketException(MarketException.NETWORK) }
    }

    @Test
    fun exactlySevenDaysWithoutAnAnswerIsNotYetTooLongButOneMillisecondMoreIs() = runBlocking {
        val installed = now - TimeUnit.DAYS.toMillis(30)
        link(risk = "high", installedAt = installed, lastSynced = now - MarketSync.STALE_MILLIS)
        offline()
        assertEquals(SyncResult.FAILED, sync.sync())
        assertTrue("exactly 7 days: still on", host.disabled.isEmpty())
        assertTrue(notifier.events.isEmpty())

        now += 1
        sync.sync()
        assertEquals(listOf("m1"), host.disabled)
        assertEquals(listOf("stale:m1"), notifier.events)
    }

    @Test
    fun theRuleTurnsOffHighRiskOnlyAndTellsOnce() = runBlocking {
        val old = now - TimeUnit.DAYS.toMillis(8)
        link("high", risk = "high", installedAt = old)
        link("medium", risk = "medium", installedAt = old)
        link("low", risk = "low", installedAt = old)
        offline()
        sync.sync()
        assertEquals(listOf("high"), host.disabled)
        assertEquals(listOf("stale:high"), notifier.events)
        // Turned on again by the user, the next failed sync does not turn it off or tell again.
        host.enabled["high"] = true
        now += TimeUnit.HOURS.toMillis(6)
        sync.sync()
        assertEquals(listOf("high"), host.disabled)
        assertEquals(1, notifier.events.size)
    }

    @Test
    fun anAnswerClearsTheRuleSoALaterOutageCanActAgain() = runBlocking {
        link(risk = "high", installedAt = now - TimeUnit.DAYS.toMillis(8))
        offline()
        sync.sync()
        assertEquals(1, host.disabled.size)
        host.enabled["m1"] = true
        server.heartbeatAnswer = { listOf(ok("m1", "published")) }
        sync.sync()
        assertFalse(links.get("m1")!!.staleHandled)
        assertEquals(now, links.get("m1")!!.lastSyncedAtMs)
        // Another outage of more than 7 days.
        now += MarketSync.STALE_MILLIS + 1
        offline()
        sync.sync()
        assertEquals(2, host.disabled.size)
        assertEquals(2, notifier.events.size)
    }

    @Test
    fun aMacroInstalledRecentlyIsNotCutOffForAnOutageThatBeganBeforeIt() = runBlocking {
        link(risk = "high", installedAt = now - TimeUnit.DAYS.toMillis(2))
        offline()
        sync.sync()
        assertTrue(host.disabled.isEmpty())
    }

    @Test
    fun aMacroThatIsAlreadyOffIsNotMarkedSoALaterTurnOnIsCaughtByTheNextFailedSync() = runBlocking {
        link(risk = "high", installedAt = now - TimeUnit.DAYS.toMillis(8), enabled = false)
        offline()
        sync.sync()
        assertTrue(host.disabled.isEmpty())
        assertTrue(notifier.events.isEmpty())
        assertFalse(links.get("m1")!!.staleHandled)
        // The user turns it on after that: the next failed sync turns it off and tells.
        host.enabled["m1"] = true
        now += TimeUnit.HOURS.toMillis(6)
        sync.sync()
        assertEquals(listOf("m1"), host.disabled)
        assertEquals(listOf("stale:m1"), notifier.events)
        assertTrue(links.get("m1")!!.staleHandled)
    }

    @Test
    fun aMacroThatCannotBeTurnedOffByTheRuleIsNotMarkedAndNotTold() = runBlocking {
        link(risk = "high", installedAt = now - TimeUnit.DAYS.toMillis(8))
        host.disableWorks = false
        offline()
        sync.sync()
        assertFalse(links.get("m1")!!.staleHandled)
        assertTrue(notifier.events.isEmpty())
    }

    // ---- the schedule ---------------------------------------------------------------------------------

    @Test
    fun theNextSyncIsADayAfterOneThatWorkedAndSixHoursAfterOneThatDidNot() {
        val hour = TimeUnit.HOURS.toMillis(1)
        assertEquals(1_000L, MarketSync.nextDueMs(SyncStateStore.State(0, 0), 1_000L))
        assertEquals(100 + 24 * hour, MarketSync.nextDueMs(SyncStateStore.State(100, 100), 5_000L))
        assertEquals(100 + 6 * hour, MarketSync.nextDueMs(SyncStateStore.State(100, 40), 5_000L))
    }

    @Test
    fun aSyncWritesItsStateAndWithoutAnyLinkItDoesNothing() = runBlocking {
        assertEquals(SyncResult.NOTHING_TO_DO, sync.sync())
        assertEquals(SyncStateStore.State(0, 0), stateStore.read())
        link()
        answers(ok("m1", "published"))
        sync.sync()
        assertEquals(SyncStateStore.State(now, now), stateStore.read())
        offline()
        now += 1000
        sync.sync()
        assertEquals(SyncStateStore.State(now, now - 1000), stateStore.read())
    }
}

/** A host that answers like [inner] except where a test overrides one answer. */
open class SyncHostByDelegate(private val inner: FakeHost) : SyncHost {
    override fun macroIdsOnDisk() = inner.macroIdsOnDisk()
    override fun isEnabled(macroId: String) = inner.isEnabled(macroId)
    override fun nameOf(macroId: String) = inner.nameOf(macroId)
    override suspend fun disable(macroId: String) = inner.disable(macroId)
    override fun dropQueued(macroId: String) = inner.dropQueued(macroId)
    override fun runsBetween(macroId: String, fromMs: Long, toMs: Long) = inner.runsBetween(macroId, fromMs, toMs)
}
