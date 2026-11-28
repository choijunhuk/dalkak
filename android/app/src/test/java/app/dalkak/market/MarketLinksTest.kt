package app.dalkak.market

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketLinksTest {
    private val directory = Files.createTempDirectory("market-links").toFile()
    private val links = MarketLinks(File(directory, "links"))

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private val link = MarketLink(
        macroId = "11111111-1111-1111-1111-111111111111", slug = "deposit", title = "입금 알림", version = "1.2.0", installId = "i-1",
        yamlSha256 = "abc", installedAtMs = 5L, risk = "high", reportedUntilMs = 7L, serverStatus = "published", publishedVersion = "1.3.0",
        blockReason = null, removed = false, lastSyncedAtMs = 9L, staleHandled = false, notified = null,
    )

    @Test
    fun aLinkIsWrittenAsOneFileUnderTheLocalIdAndReadBackByANewProcess() {
        links.put("deposit-2", link)
        assertTrue(File(directory, "links/deposit-2.json").isFile)
        assertEquals(link, MarketLinks(File(directory, "links")).get("deposit-2"))
        assertEquals(setOf("deposit-2"), links.all().keys)
        assertTrue(links.isMarketMacro("deposit-2"))
        assertFalse(links.isMarketMacro("deposit"))
        assertTrue(links.get("deposit-2")!!.updateAvailable)
    }

    @Test
    fun theFileHoldsSourceInformationAndNeverTheMacroOrASecret() {
        links.put("deposit", link)
        val text = File(directory, "links/deposit.json").readText()
        assertFalse(text.contains("dalkak:"))
        assertFalse(text.contains("token"))
        for (key in listOf("macro_id", "slug", "version", "install_id", "yaml_sha256", "installed_at", "risk", "reported_until", "server_status", "removed")) {
            assertTrue(key, text.contains("\"$key\""))
        }
    }

    @Test
    fun aLinkWithoutAnInstallIdIsWaitingForTheServer() {
        links.put("deposit", link.copy(installId = null))
        assertTrue(MarketLinks(File(directory, "links")).get("deposit")!!.registrationPending)
    }

    @Test
    fun removingAMacroKeepsAMarkedLinkUntilTheSyncDeletesIt() {
        links.put("deposit", link)
        links.markRemoved("deposit")
        assertTrue(MarketLinks(File(directory, "links")).get("deposit")!!.removed)
        // A removed link no longer holds its macro to the market's rules, and does not block a new macro of that id.
        assertFalse(links.isMarketMacro("deposit"))
        assertFalse(links.isBlocked("deposit"))
        links.delete("deposit")
        assertNull(MarketLinks(File(directory, "links")).get("deposit"))
        assertFalse(File(directory, "links/deposit.json").exists())
    }

    @Test
    fun onlyBlockedLinksBlock() {
        links.put("a", link)
        links.put("b", link.copy(serverStatus = "blocked"))
        links.put("c", link.copy(serverStatus = "withdrawn"))
        assertFalse(links.isBlocked("a"))
        assertTrue(links.isBlocked("b"))
        assertFalse(links.isBlocked("c"))
        assertFalse(links.isBlocked("missing"))
    }

    @Test
    fun aBrokenFileIsSkippedAndAnIdThatIsNotAnIdIsRefused() {
        File(directory, "links").mkdirs()
        File(directory, "links/broken.json").writeText("{not json")
        File(directory, "links/..%2fescape.json").writeText("{}")
        val reread = MarketLinks(File(directory, "links"))
        assertTrue(reread.all().isEmpty())
        assertThrows(IllegalArgumentException::class.java) { reread.put("../escape", link) }
        assertNotNull(link)
    }

    @Test
    fun aWriteThatFailsLeavesTheMemoryAsItWas() {
        File(directory, "links").writeText("a file where the folder should be")
        val broken = MarketLinks(File(directory, "links"))
        assertThrows(java.io.IOException::class.java) { broken.put("deposit", link) }
        assertTrue(broken.all().isEmpty())
    }

    @Test
    fun versionsCompareAsNumbers() {
        assertTrue(compareVersions("1.10.0", "1.9.0") > 0)
        assertTrue(compareVersions("2.0.0", "10.0.0") < 0)
        assertEquals(0, compareVersions("1.0.0", "1.0.0"))
    }
}
