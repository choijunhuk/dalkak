package app.dalkak.market

import app.dalkak.engine.market.MarketRegistry
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketInstallTest {
    private val directory = Files.createTempDirectory("market-install").toFile()

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun reason(check: InstallCheck) = (check as InstallCheck.Refused).reason

    private fun ready(check: InstallCheck) = (check as InstallCheck.Ready).plan

    @Test
    fun aMacroWhoseHashAndFactsMatchIsReadyEvenWhenTheServersKeysAreInAnotherOrder() {
        val plan = ready(InstallVerifier.verify(serverVersion(MINIMAL, MINIMAL_FACTS_SERVER_ORDER), isFullBuild = false))
        assertEquals("minimal", plan.wantedId)
        assertEquals("1.0.0", plan.version)
        // What the screen shows is what this device derived.
        assertEquals(listOf("log", "manual"), plan.facts.typeIds)
        assertEquals(sha256Hex(MINIMAL), plan.yamlSha256)
    }

    @Test
    fun aHashThatDiffersRefusesBeforeAnythingElse() {
        val wrong = serverVersion(MINIMAL, MINIMAL_FACTS_SERVER_ORDER, sha = sha256Hex(MINIMAL + " "))
        assertEquals(RefusalReason.HASH_MISMATCH, reason(InstallVerifier.verify(wrong, false)))
        // Upper case hex is the same hash.
        val upper = serverVersion(MINIMAL, MINIMAL_FACTS_SERVER_ORDER, sha = sha256Hex(MINIMAL).uppercase())
        assertNotNull(ready(InstallVerifier.verify(upper, false)))
    }

    @Test
    fun factsThatDifferInMeaningRefuseAndOnlyKeyOrderDoesNotMatter() {
        for (changed in listOf(
            MINIMAL_FACTS_SERVER_ORDER.replace("\"risk\": \"low\"", "\"risk\": \"high\""),
            MINIMAL_FACTS_SERVER_ORDER.replace("\"domains\": []", "\"domains\": [\"example.com\"]"),
            MINIMAL_FACTS_SERVER_ORDER.replace("\"permissions\": []", "\"permissions\": [\"android.permission.INTERNET\"]"),
            MINIMAL_FACTS_SERVER_ORDER.replace("\"usesCall\": false, ", ""),
            MINIMAL_FACTS_SERVER_ORDER.replace("\"typeIds\": [\"log\", \"manual\"]", "\"typeIds\": [\"manual\", \"log\"]"),
        )) {
            assertEquals(changed, RefusalReason.FACTS_MISMATCH, reason(InstallVerifier.verify(serverVersion(MINIMAL, changed), false)))
        }
        // An extra key the server added is not something this device derived either.
        val extra = MINIMAL_FACTS_SERVER_ORDER.replace("{", "{\"note\": 1, ")
        assertEquals(RefusalReason.FACTS_MISMATCH, reason(InstallVerifier.verify(serverVersion(MINIMAL, extra), false)))
    }

    @Test
    fun aTextThatDoesNotParseOrIsNotValidIsRefused() {
        val broken = "dalkak: 1\nid: [unclosed"
        assertEquals(RefusalReason.NOT_PARSEABLE, reason(InstallVerifier.verify(serverVersion(broken, MINIMAL_FACTS_SERVER_ORDER), false)))
        // `log` needs a message.
        val invalid = MINIMAL.replace("{message: hello}", "{}")
        assertEquals(RefusalReason.INVALID, reason(InstallVerifier.verify(serverVersion(invalid, MINIMAL_FACTS_SERVER_ORDER), false)))
    }

    @Test
    fun aMacroTheMarketCheckRejectsIsRefusedWhateverTheServerSays() {
        val calls = MINIMAL.replace("- log: {message: hello}", "- call: {macro: other}")
        assertEquals(RefusalReason.CHECK_FAILED, reason(InstallVerifier.verify(serverVersion(calls, factsOf(calls)), false)))
        val secret = "dalkak: 1\nid: s\nname: s\nversion: 1.0.0\nvars:\n  token: {type: string, secret: true, default: abc}\nwhen:\n  - manual: {}\ndo:\n  - log: {message: x}\n"
        assertEquals(RefusalReason.CHECK_FAILED, reason(InstallVerifier.verify(serverVersion(secret, factsOf(secret)), false)))
    }

    @Test
    fun anAppWithAnOlderRegistryAsksForAnUpdateEvenForATextItCannotRead() {
        val needsNewer = MarketRegistry.VERSION + 1
        assertEquals(RefusalReason.APP_TOO_OLD, reason(InstallVerifier.verify(serverVersion(MINIMAL, MINIMAL_FACTS_SERVER_ORDER, minApp = needsNewer), false)))
        // Compared with the registry version the server stores as `min_app_version`; the same version is fine.
        assertNotNull(ready(InstallVerifier.verify(serverVersion(MINIMAL, MINIMAL_FACTS_SERVER_ORDER, minApp = MarketRegistry.VERSION), false)))
        val unreadable = serverVersion("not: [yaml", MINIMAL_FACTS_SERVER_ORDER, minApp = needsNewer)
        assertEquals(RefusalReason.APP_TOO_OLD, reason(InstallVerifier.verify(unreadable, false)))
    }

    @Test
    fun aFullOnlyMacroIsNotInstalledByThePlayBuild() {
        val sms = "dalkak: 1\nid: s\nname: s\nversion: 1.0.0\nwhen:\n  - manual: {}\ndo:\n  - sms.send: {to: \"+821012345678\", text: hi}\n"
        val version = serverVersion(sms, factsOf(sms))
        assertEquals(RefusalReason.NEEDS_FULL_BUILD, reason(InstallVerifier.verify(version, isFullBuild = false)))
        assertNotNull(ready(InstallVerifier.verify(version, isFullBuild = true)))
    }

    @Test
    fun theSavedTextHasTheNewIdIsOffAndDerivesTheSameFacts() {
        val plan = ready(InstallVerifier.verify(serverVersion(MINIMAL.replace("version: 1.0.0", "version: 1.0.0"), MINIMAL_FACTS_SERVER_ORDER), false))
        val saved = plan.yamlFor("minimal-2")!!
        val document = (MacroParser().parse(saved) as ParseResult.Success).document
        assertEquals("minimal-2", document.metadata.id)
        assertFalse(document.metadata.enabled)
        assertEquals(plan.facts, app.dalkak.engine.market.MarketFacts.derive(document))
        // The received text is not what is saved, so its hash is kept in the link.
        assertEquals(sha256Hex(MINIMAL), plan.yamlSha256)
    }

    @Test
    fun aLocalIdThatIsTakenGetsANumber() {
        assertEquals("a", chooseLocalId("a", emptySet()))
        assertEquals("a-2", chooseLocalId("a", setOf("a")))
        assertEquals("a-3", chooseLocalId("a", setOf("a", "a-2")))
        val long = "x".repeat(64)
        val chosen = chooseLocalId(long, setOf(long))
        assertEquals(64, chosen.length)
        assertTrue(chosen.endsWith("-2"))
        assertTrue(Regex("[a-z0-9]+(?:-[a-z0-9]+)*").matches(chosen))
    }

    private fun installer(server: FakeSyncServer, host: FakeHost, links: MarketLinks) =
        MarketInstaller(server, links, { "device-hash" }, host) { 5_000L }

    private fun plan() = ready(InstallVerifier.verify(serverVersion(MINIMAL, MINIMAL_FACTS_SERVER_ORDER), false))

    @Test
    fun anInstallWithATakenIdIsSavedUnderANewIdAndLinkedToIt() = runBlocking {
        val links = MarketLinks(java.io.File(directory, "links"))
        val host = FakeHost().apply { taken = setOf("minimal") }
        val server = FakeSyncServer()
        val outcome = installer(server, host, links).install(listing(), plan()) as InstallOutcome.Done
        assertEquals("minimal-2", outcome.localId)
        assertEquals(setOf("minimal-2"), host.saved.keys)
        val link = links.get("minimal-2")!!
        assertEquals("install-1", link.installId)
        assertEquals("1.0.0", link.version)
        assertEquals("low", link.risk)
        assertEquals(sha256Hex(MINIMAL), link.yamlSha256)
        assertEquals(5_000L, link.installedAtMs)
        // The account that registered it, and the hash of the text that was saved (not the received one).
        assertEquals("u1", link.userId)
        assertEquals(sha256Hex(host.saved.getValue("minimal-2")), link.savedSha256)
        assertEquals(listOf(Triple("11111111-1111-1111-1111-111111111111", "1.0.0", "device-hash")), server.installs)
        // A link of another macro holds its id too.
        val again = installer(server, FakeHost(), links).install(listing(), plan()) as InstallOutcome.Done
        assertEquals("minimal", again.localId)
        val third = installer(server, FakeHost().apply { taken = setOf("minimal") }, links).install(listing(), plan()) as InstallOutcome.Done
        assertEquals("minimal-3", third.localId)
    }

    @Test
    fun aServerThatCannotBeToldLeavesTheMacroOffAndWaitingForTheNextSync() = runBlocking {
        val links = MarketLinks(java.io.File(directory, "links"))
        val server = FakeSyncServer().apply { installAnswer = { throw MarketException(MarketException.NETWORK) } }
        val outcome = installer(server, FakeHost(), links).install(listing(), plan()) as InstallOutcome.Done
        assertFalse(outcome.registered)
        assertNull(links.get("minimal")!!.installId)
        assertTrue(links.get("minimal")!!.registrationPending)
    }

    @Test
    fun aMacroWhoseLinkCannotBeWrittenIsNotLeftBehind() = runBlocking {
        // A file where the links folder should be: the link cannot be written.
        java.io.File(directory, "links").writeText("not a folder")
        val links = MarketLinks(java.io.File(directory, "links"))
        val host = FakeHost()
        val outcome = installer(FakeSyncServer(), host, links).install(listing(), plan())
        assertEquals(InstallMarketFailure, (outcome as InstallOutcome.Failed).code)
        assertEquals(listOf("minimal"), host.deleted)
    }

    @Test
    fun anInstallThatCannotBeSavedOrWhoseIdsAreUnknownChangesNothing() = runBlocking {
        val links = MarketLinks(java.io.File(directory, "links"))
        val unsaved = FakeHost().apply { saveWorks = false }
        assertEquals(InstallMarketFailure, (installer(FakeSyncServer(), unsaved, links).install(listing(), plan()) as InstallOutcome.Failed).code)
        val unknown = FakeHost().apply { taken = null }
        assertEquals(InstallMarketFailure, (installer(FakeSyncServer(), unknown, links).install(listing(), plan()) as InstallOutcome.Failed).code)
        assertTrue(links.all().isEmpty())
    }

    private val InstallMarketFailure = MarketInstaller.FAILED_SAVE
}
