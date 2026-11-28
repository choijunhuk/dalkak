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
    fun aWithdrawnMacroIsNotRegisteredAgainWhenTheAccountChangedAndKeepsRunning() = runBlocking {
        // The author took the macro down; this device's account is another one now (the user deleted theirs).
        link(status = "withdrawn", risk = "high", lastSynced = now - TimeUnit.DAYS.toMillis(8))
        server.user = "u2"
        assertEquals(SyncResult.OK, sync.sync())

        val stored = links.get("m1")!!
        assertFalse(stored.reregister)
        assertEquals("i-m1", stored.installId)
        assertTrue("it is not reported: the server would say not found", server.heartbeats.isEmpty())
        assertTrue("it is not registered: the server would refuse it", server.installs.isEmpty())
        assertTrue(host.disabled.isEmpty())
        assertTrue(notifier.events.isEmpty())
        assertFalse(links.mayNotRun("m1"))
        // Nothing to ask the server, so the seven day rule has nothing to say about it either.
        assertEquals(now, stored.lastSyncedAtMs)
        assertTrue(host.enabled.getValue("m1"))
    }

    @Test
    fun aWithdrawnMacroOfTheSameAccountIsReportedAsBefore() = runBlocking {
        link(status = "withdrawn")
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "ok", "withdrawn", "1.0.0", null) } }
        sync.sync()
        assertEquals(1, server.heartbeats.size)
        assertEquals("withdrawn", links.get("m1")!!.serverStatus)
        // And a macro that is not withdrawn is still registered again by the new account.
        link(id = "m2", status = "published")
        server.user = "u2"
        server.heartbeatAnswer = { items -> items.map { HeartbeatAnswer(it.installId, "not_found", null, null, null) } }
        now += TimeUnit.DAYS.toMillis(1)
        sync.sync()
        assertEquals(listOf("market-m2"), server.installs.map { it.first })
        assertFalse(links.get("m1")!!.reregister)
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

        // The next sync does not ask the server again for the same refusal.
        now += TimeUnit.DAYS.toMillis(1)
        sync.sync()
        assertEquals(1, server.installs.size)
        assertTrue(links.get("m1")!!.updateRequired)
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
