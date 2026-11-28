package app.dalkak.market

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The sync after the account changed (market design section 6): withdrawn macros keep running, an old version waits for an update. */
class MarketAccountSyncTest {
    private val directory = Files.createTempDirectory("market-account-sync").toFile()
    private val links = MarketLinks(File(directory, "links"))
    private val server = FakeSyncServer()
    private val host = FakeHost()
    private val notifier = RecordingNotifier()
    private var now = 10_000_000_000L
    private val sync = MarketSync(server, links, { "device" }, host, notifier, SyncStateStore(File(directory, "sync.json"))) { now }

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun link(id: String = "m1", status: String = "published", risk: String = "low", installId: String? = "i-$id", userId: String? = "u1", lastSynced: Long = now) {
        host.enabled[id] = true
        links.put(
            id,
            MarketLink(
                macroId = "market-$id", slug = id, title = id, version = "1.0.0", installId = installId, yamlSha256 = "h", installedAtMs = now,
                risk = risk, reportedUntilMs = now, serverStatus = status, publishedVersion = "1.0.0", lastSyncedAtMs = lastSynced, userId = userId,
            ),
        )
    }

    @Test
    fun aWithdrawnMacroIsRegisteredAgainWithItsOldInstallIdAndKeepsRunning() = runBlocking {
        // The author took the macro down; this device's account is another one now (the user deleted theirs).
        link(status = "withdrawn", risk = "high", lastSynced = now - TimeUnit.DAYS.toMillis(8))
        server.user = "u2"
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "not_found", null, null, null) } }
        // The server moves the install (its account is gone) and says the macro is still withdrawn.
        server.reinstallAnswer = { InstallAnswer(it!!, adopted = true, macroStatus = "withdrawn", publishedVersion = "1.0.0") }
        assertEquals(SyncResult.OK, sync.sync())

        val stored = links.get("m1")!!
        assertEquals(listOf<String?>("i-m1"), server.previous)
        assertFalse(stored.reregister)
        assertEquals("i-m1", stored.installId)
        assertEquals("u2", stored.userId)
        assertEquals("withdrawn", stored.serverStatus)
        assertTrue(host.disabled.isEmpty())
        assertTrue(notifier.events.isEmpty())
        assertFalse(links.mayNotRun("m1"))
        // The server spoke, so the time moves because of its answer, not without one.
        assertEquals(now, stored.lastSyncedAtMs)
        assertTrue(host.enabled.getValue("m1"))
    }

    @Test
    fun anInstallOfABlockedMacroThatMovedIsBlockedOnTheDevice() = runBlocking {
        link(status = "published")
        server.user = "u2"
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "not_found", null, null, null) } }
        server.reinstallAnswer = { InstallAnswer(it!!, adopted = true, macroStatus = "blocked", blockReason = "steals data") }
        sync.sync()
        val stored = links.get("m1")!!
        assertTrue(stored.blocked)
        assertEquals("steals data", stored.blockReason)
        assertEquals(listOf("m1"), host.disabled)
        assertEquals(listOf("blocked:m1:steals data"), notifier.events)
        assertEquals("i-m1", stored.installId)
    }

    @Test
    fun aWithdrawnMacroOfTheSameAccountIsReportedAsBefore() = runBlocking {
        link(status = "withdrawn")
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "ok", "withdrawn", "1.0.0", null) } }
        sync.sync()
        assertEquals(1, server.heartbeats.size)
        assertEquals("withdrawn", links.get("m1")!!.serverStatus)
        // A macro whose account changed is registered again, a withdrawn one too (the server moves the install, or refuses it).
        link(id = "m2", status = "published")
        server.user = "u2"
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "not_found", null, null, null) } }
        now += TimeUnit.DAYS.toMillis(1)
        sync.sync()
        assertEquals(setOf("market-m1", "market-m2"), server.installs.map { it.first }.toSet())
        assertFalse(links.get("m1")!!.reregister)
    }

    @Test
    fun linksWaitingForAnUpdateDoNotStarveANewInstallOfItsRegistration() = runBlocking {
        // Review round 2: five links refused for an old version came first every day and used up the sync's registrations.
        // The state the code makes: waiting to be registered again (`reregister`) and refused for an old version.
        for (n in 1..5) {
            link("old$n")
            links.update("old$n") { it.copy(updateRequired = true, reregister = true) }
        }
        link("fresh", installId = null)
        server.reinstallAnswer = { previous -> if (previous == null) null else throw MarketException("VERSION_NOT_CURRENT") }
        server.installAnswer = { "i-fresh" }
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "ok", "published", "1.0.0", null) } }
        sync.sync()
        assertEquals("i-fresh", links.get("fresh")!!.installId)
        assertFalse(links.mayNotRun("fresh"))
    }

    @Test
    fun aRegistrationRefusedForAnOldVersionWaitsForAnUpdateInsteadOfTurningTheMacroOff() = runBlocking {
        link(userId = "u1")
        server.user = "u2"
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "not_found", null, null, null) } }
        server.installAnswer = { throw MarketException("VERSION_NOT_CURRENT") }
        sync.sync()

        val waiting = links.get("m1")!!
        assertTrue(waiting.updateRequired)
        assertTrue(waiting.reregister)
        assertEquals("published", waiting.serverStatus)
        assertTrue("not turned off", host.disabled.isEmpty())
        assertTrue(host.enabled.getValue("m1"))
        assertTrue(notifier.events.isEmpty())
        // It does not run until the update registers the new version.
        assertTrue(links.mayNotRun("m1"))
        assertFalse(links.isDenied("m1"))
        assertTrue(waiting.canUpdate)

        // The next day's sync asks again (once a day), and the server answering, "not current" or not, is the server speaking.
        now += TimeUnit.DAYS.toMillis(8)
        sync.sync()
        assertEquals(2, server.installs.size)
        val again = links.get("m1")!!
        assertTrue(again.updateRequired)
        assertEquals(now, again.lastSyncedAtMs)
        assertFalse(again.staleHandled)
    }

    @Test
    fun aMacroWaitingForAnUpdateIsNotTurnedOffBySevenDaysOfSilenceWhileTheServerAnswers() = runBlocking {
        link(userId = "u1", risk = "high", lastSynced = now - TimeUnit.DAYS.toMillis(6))
        links.update("m1") { it.copy(updateRequired = true, reregister = true) }
        server.user = "u2"
        server.installAnswer = { throw MarketException("VERSION_NOT_CURRENT") }
        sync.sync()
        assertEquals(now, links.get("m1")!!.lastSyncedAtMs)
        // Without the daily answer the macro would be 12 days without one now.
        now += TimeUnit.DAYS.toMillis(6)
        sync.sync()
        assertTrue("not turned off", host.disabled.isEmpty())
        assertTrue(host.enabled.getValue("m1"))
    }

    @Test
    fun aFirstRegistrationRefusedForAnOldVersionWaitsToo() = runBlocking {
        link(installId = null)
        server.installAnswer = { throw MarketException("VERSION_NOT_CURRENT") }
        sync.sync()
        assertTrue(links.get("m1")!!.updateRequired)
        assertTrue(host.disabled.isEmpty())
        assertTrue(links.mayNotRun("m1"))
    }

    @Test
    fun theOtherRefusalsStillTurnTheMacroOff() = runBlocking {
        link(installId = null)
        server.installAnswer = { throw MarketException("NOT_INSTALLABLE") }
        sync.sync()
        assertEquals(listOf("m1"), host.disabled)
        assertFalse(links.get("m1")!!.updateRequired)
        assertEquals("not_found", links.get("m1")!!.serverStatus)
    }
}
