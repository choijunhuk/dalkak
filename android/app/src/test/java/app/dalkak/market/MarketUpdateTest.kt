package app.dalkak.market

import app.dalkak.engine.market.MarketFacts
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Update of an installed market macro: the install's checks, the facts difference, what is kept, and one-step application. */
class MarketUpdateTest {
    private val directory = Files.createTempDirectory("market-update").toFile()
    private val links = MarketLinks(File(directory, "links"))
    private val browser = FakeBrowser()
    private val server = FakeSyncServer()
    private val host = FakeHost()
    private var isFull = false
    private val updater get() = MarketUpdater(browser, server, links, { "device-hash" }, host, isFull)

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun parse(yaml: String) = (MacroParser().parse(yaml) as ParseResult.Success).document

    /** The macro as the market sent it. [secrets] names secret variables ("token:string"), [steps] the do list. */
    private fun macro(version: String, secrets: List<String> = listOf("token"), steps: List<String> = listOf(HTTP), trigger: String = "manual: {}") =
        (
            listOf("dalkak: 1", "id: notify", "name: 알림 전달", "version: $version", "vars:") +
                secrets.map { "  $it: {type: string, secret: true}" } + listOf("when:", "  - $trigger", "do:") + steps.map { "  - $it" }
            ).joinToString("\n") + "\n"

    /** Installs [yaml] the way the installer does: local id `notify`, switched off, no secret values. Returns the saved text. */
    private fun installed(yaml: String, enabled: Boolean = false, typed: Map<String, String> = emptyMap()): String {
        val plan = (InstallVerifier.verify(serverVersion(yaml, factsOf(yaml)), false) as InstallCheck.Ready).plan
        val saved = plan.yamlFor("notify")!!
        links.put(
            "notify",
            MarketLink(
                macroId = MACRO, slug = "notify", title = "알림 전달", version = plan.version, installId = "i-1", yamlSha256 = plan.yamlSha256,
                installedAtMs = 0, risk = plan.facts.risk.name.lowercase(), reportedUntilMs = 0, serverStatus = "published", publishedVersion = plan.version,
                lastSyncedAtMs = 0, userId = "u1", savedSha256 = sha256Hex(saved), coreSha256 = coreSha256(parse(saved)),
            ),
        )
        // What the user did afterwards: typed secret values and the switch (the app rewrites the text for both).
        val doc = parse(saved)
        val now = doc.copy(
            metadata = doc.metadata.copy(enabled = enabled),
            variables = doc.variables.map { if (it.name in typed) it.copy(default = typed[it.name]) else it },
        )
        val text = if (typed.isEmpty() && !enabled) saved else MacroWriter().write(now)
        host.files["notify"] = text
        host.enabled["notify"] = enabled
        return text
    }

    private fun publish(yaml: String, changelog: String = "바뀐 점", minApp: Int = 1, facts: String = factsOf(yaml), sha: String = sha256Hex(yaml)) {
        browser.listing = listing(id = MACRO, slug = "notify", version = parse(yaml).metadata.version)
        browser.version = ServerVersion(yaml, sha, JSONObject(facts), minApp, changelog)
    }

    private fun prepare(): UpdatePrep = runBlocking { updater.prepare("notify") }

    private fun ready(): UpdatePlan = (prepare() as UpdatePrep.Ready).plan

    private fun refusal(): RefusalReason = (prepare() as UpdatePrep.Refused).reason

    private fun nothingChanged(text: String) {
        assertTrue("no replace was tried", host.replaced.isEmpty())
        assertEquals(text, host.files["notify"])
        assertEquals("1.0.0", links.get("notify")!!.version)
        assertTrue("the server was not told", server.installs.isEmpty())
    }

    // ---- the checks of an install, each one stops the update -----------------------------------

    @Test
    fun aNewVersionThatPassesEveryCheckIsReadyAndShowsTheChangelog() {
        installed(V1)
        publish(V2, changelog = "알림을 보내요")
        val plan = ready()
        assertEquals("알림 전달", plan.name)
        assertEquals("1.0.0", plan.fromVersion)
        assertEquals("2.0.0", plan.toVersion)
        assertEquals("알림을 보내요", plan.changelog)
    }

    @Test
    fun factsThatDifferFromWhatThisDeviceReadsRefuseTheUpdate() {
        val text = installed(V1)
        // The server says the new version needs no permission; this device reads that it does.
        publish(V2, facts = JSONObject(factsOf(V2)).put("permissions", org.json.JSONArray(listOf("android.permission.INTERNET"))).toString())
        assertEquals(RefusalReason.FACTS_MISMATCH, refusal())
        nothingChanged(text)
        // A risk the server shows lower than the device's is refused as well.
        publish(V2, facts = JSONObject(factsOf(V2)).put("risk", "low").toString())
        assertEquals(RefusalReason.FACTS_MISMATCH, refusal())
        nothingChanged(text)
    }

    @Test
    fun everyOtherFailedCheckRefusesAndChangesNothing() = runBlocking {
        val text = installed(V1)
        publish(V2, sha = sha256Hex(V2 + " "))
        assertEquals(RefusalReason.HASH_MISMATCH, refusal())
        publish(V2, minApp = 99)
        assertEquals(RefusalReason.APP_TOO_OLD, refusal())
        val broken = "dalkak: 1\nid: [unclosed"
        browser.listing = listing(id = MACRO, slug = "notify", version = "2.0.0")
        browser.version = ServerVersion(broken, sha256Hex(broken), JSONObject("{}"), 1)
        assertEquals(RefusalReason.NOT_PARSEABLE, refusal())
        val called = macro("2.0.0", steps = listOf("call: {macro: other}"))
        publish(called)
        assertEquals(RefusalReason.CHECK_FAILED, refusal())
        // The text is another macro or another version than the market listed: not trusted.
        publish(V2.replace("id: notify", "id: other"))
        assertEquals(RefusalReason.FACTS_MISMATCH, refusal())
        publish(V2)
        browser.listing = listing(id = MACRO, slug = "notify", version = "2.1.0")
        assertEquals(RefusalReason.FACTS_MISMATCH, refusal())
        nothingChanged(text)
    }

    @Test
    fun withoutANewerPublicVersionOrForADeniedMacroThereIsNothingToUpdate() {
        installed(V1)
        browser.listing = null
        assertEquals(UpdatePrep.NoUpdate, prepare())
        publish(V1)
        assertEquals(UpdatePrep.NoUpdate, prepare())
        publish(V2)
        links.update("notify") { it.copy(serverStatus = "blocked") }
        assertEquals(UpdatePrep.NoUpdate, prepare())
        links.update("notify") { it.copy(serverStatus = "published", removed = true) }
        assertEquals(UpdatePrep.NoUpdate, prepare())
        links.delete("notify")
        assertEquals(UpdatePrep.NoUpdate, prepare())
        installed(V1)
        host.files.remove("notify")
        assertEquals(UpdatePrep.CurrentUnreadable, prepare())
    }

    // ---- what grew ------------------------------------------------------------------------------

    @Test
    fun whatGrewIsFoundAndMarked() {
        installed(V1)
        publish(V2)
        val diff = ready().diff
        assertEquals(listOf("android.permission.POST_NOTIFICATIONS"), diff.addedPermissions)
        assertEquals(listOf("other.example.org"), diff.addedDomains)
        assertTrue(diff.removedPermissions.isEmpty() && diff.removedDomains.isEmpty())
        assertFalse(diff.riskIncreased)
        assertTrue(diff.increased)

        // An address only known at run time, and the risk that comes with it.
        val dynamic = macro("3.0.0", steps = listOf("http.request: {url: \"{{trigger.target}}\"}"), trigger = "intent.received: {action: com.example.GO}")
        publish(dynamic)
        val high = ready().diff
        assertTrue(high.riskIncreased)
        assertEquals("MEDIUM" to "HIGH", high.riskBefore.name to high.riskAfter.name)
        assertEquals(0, high.dynamicBefore)
        assertEquals(1, high.dynamicAfter)
        assertTrue(high.dynamicIncreased)
        // The domain of the first version is gone from the new text.
        assertEquals(listOf("api.example.com"), high.removedDomains)
    }

    @Test
    fun whatShrankOrStayedDoesNotCountAsGrowth() {
        val before = MarketFacts.derive(parse(V2))
        val after = MarketFacts.derive(parse(V1))
        val shrunk = FactsDiff.of(before, after)
        assertEquals(listOf("android.permission.POST_NOTIFICATIONS"), shrunk.removedPermissions)
        assertEquals(listOf("other.example.org"), shrunk.removedDomains)
        assertFalse(shrunk.increased)
        assertFalse(FactsDiff.of(after, after).increased)
    }

    // ---- what the user keeps --------------------------------------------------------------------

    @Test
    fun aSecretValueTheUserTypedStaysAndANewSecretVariableAsksForAValue() = runBlocking {
        installed(V1, enabled = true, typed = mapOf("token" to "my-secret-value"))
        publish(macro("2.0.0", secrets = listOf("token", "apikey")))
        val plan = ready()
        assertEquals(listOf("token"), plan.secretsKept)
        assertEquals(listOf("apikey"), plan.secretsToFill)

        val done = updater.apply(plan) as UpdateOutcome.Done
        assertEquals(listOf("apikey"), done.secretsToFill)
        val saved = parse(host.files.getValue("notify"))
        assertEquals("my-secret-value", saved.variables.single { it.name == "token" }.default)
        assertNull(saved.variables.single { it.name == "apikey" }.default)
        // The local id and the switch are the user's.
        assertEquals("notify", saved.metadata.id)
        assertTrue(saved.metadata.enabled)
        assertEquals("2.0.0", saved.metadata.version)
    }

    @Test
    fun aSecretVariableThatChangedItsTypeOrIsGoneDoesNotKeepTheOldValue() = runBlocking {
        installed(V1, typed = mapOf("token" to "my-secret-value"))
        // `token` is gone; `apikey` is new: nothing of the old value is carried to a name it was not typed for.
        publish(macro("2.0.0", secrets = listOf("apikey"), steps = listOf(HTTP.replace("vars.token", "vars.apikey"))))
        val plan = ready()
        assertTrue(plan.secretsKept.isEmpty())
        updater.apply(plan)
        assertFalse(host.files.getValue("notify").contains("my-secret-value"))
    }

    @Test
    fun theSwitchAndTypedValuesAreNotMistakenForLocalEdits() {
        installed(V1, enabled = true, typed = mapOf("token" to "my-secret-value"))
        publish(V2)
        assertFalse(ready().editedLocally)
        // A saved link made before the core hash existed has no way to tell, so it warns (the safe side).
        links.update("notify") { it.copy(coreSha256 = null) }
        assertTrue(ready().editedLocally)
    }

    @Test
    fun anEditOfTheMacroIsWarnedAbout() {
        val text = installed(V1)
        // The user changed a step in the editor.
        host.files["notify"] = text.replace("https://api.example.com/x", "https://api.example.com/changed")
        publish(V2)
        assertTrue(ready().editedLocally)
        // An untouched file is not.
        host.files["notify"] = text
        assertFalse(ready().editedLocally)
    }

    // ---- application ----------------------------------------------------------------------------

    @Test
    fun applyingReplacesTheFileTellsTheServerAndMovesTheLink() = runBlocking {
        installed(V1)
        publish(V2)
        server.installAnswer = { "i-1" }
        server.user = "u2"
        val plan = ready()
        val done = updater.apply(plan) as UpdateOutcome.Done
        assertTrue(done.registered)

        assertEquals(listOf(Triple(MACRO, "2.0.0", "device-hash")), server.installs)
        val link = links.get("notify")!!
        assertEquals("2.0.0", link.version)
        assertEquals(sha256Hex(V2), link.yamlSha256)
        assertEquals(sha256Hex(host.files.getValue("notify")), link.savedSha256)
        assertEquals(coreSha256(parse(host.files.getValue("notify"))), link.coreSha256)
        assertEquals("medium", link.risk)
        assertEquals("i-1", link.installId)
        assertEquals("u2", link.userId)
        assertFalse(link.updateRequired)
        // The link is the new version's, so the next update starts from it.
        publish(V2)
        assertEquals(UpdatePrep.NoUpdate, prepare())
    }

    @Test
    fun anApplicationThatFailsLeavesTheOriginalFileAndLink() = runBlocking {
        val text = installed(V1)
        publish(V2)
        val plan = ready()
        host.replaceWorks = false
        assertEquals(MarketInstaller.FAILED_SAVE, (updater.apply(plan) as UpdateOutcome.Failed).code)
        nothingChanged0(text)
    }

    @Test
    fun aMacroChangedAfterTheScreenReadItIsNotOverwritten() = runBlocking {
        installed(V1)
        publish(V2)
        val plan = ready()
        host.files["notify"] = host.files.getValue("notify") + "# edited in between\n"
        val edited = host.files.getValue("notify")
        assertEquals(MarketUpdater.CHANGED, (updater.apply(plan) as UpdateOutcome.Failed).code)
        assertEquals(edited, host.files["notify"])
        assertEquals("1.0.0", links.get("notify")!!.version)
        assertTrue(server.installs.isEmpty())
    }

    @Test
    fun aLinkThatCannotBeWrittenPutsTheOldTextBack() = runBlocking {
        val text = installed(V1)
        publish(V2)
        val plan = ready()
        // A file where the links folder should be: the link cannot be written after the file was replaced.
        File(directory, "links").deleteRecursively()
        File(directory, "links").writeText("not a folder")
        assertEquals(MarketInstaller.FAILED_SAVE, (updater.apply(plan) as UpdateOutcome.Failed).code)
        assertEquals(text, host.files["notify"])
        assertTrue(server.installs.isEmpty())
    }

    @Test
    fun aServerThatCannotBeToldLeavesTheUpdateAppliedAndSaysSo() = runBlocking {
        installed(V1)
        publish(V2)
        server.installAnswer = { throw MarketException(MarketException.NETWORK) }
        val done = updater.apply(ready()) as UpdateOutcome.Done
        assertFalse(done.registered)
        assertEquals("2.0.0", links.get("notify")!!.version)
        assertEquals("2.0.0", parse(host.files.getValue("notify")).metadata.version)
    }

    @Test
    fun anUpdateRegistersAnInstallThatWaitedForOne() = runBlocking {
        installed(V1)
        links.update("notify") { it.copy(updateRequired = true, reregister = true, userId = "old") }
        assertTrue(links.mayNotRun("notify"))
        publish(V2)
        server.installAnswer = { "i-new" }
        updater.apply(ready())
        val link = links.get("notify")!!
        assertEquals("i-new", link.installId)
        assertFalse(link.updateRequired)
        assertFalse(link.reregister)
        assertFalse(links.mayNotRun("notify"))
    }

    // ---- where a typed secret value may go ---------------------------------------------------------

    private val TOKEN_TO_API = HTTP
    private val TOKEN_TO_OTHER = "http.request: {url: \"https://other.example.org/y\", headers: {Authorization: \"Bearer {{vars.token}}\"}}"
    private val API_ONLY = "http.request: {url: \"https://api.example.com/x\"}"

    private fun typedUpdate(vararg newSteps: String, vars: String = "  token: {type: string, secret: true}", oldSteps: List<String> = listOf(TOKEN_TO_API, OTHER)): UpdatePlan {
        val old = macro("1.0.0", steps = oldSteps)
        installed(old, typed = mapOf("token" to "my-secret-value"))
        val next = (listOf("dalkak: 1", "id: notify", "name: 알림 전달", "version: 2.0.0", "vars:", vars, "when:", "  - manual: {}", "do:") + newSteps.map { "  - $it" }).joinToString("\n") + "\n"
        publish(next)
        return ready()
    }

    @Test
    fun aSecretValueIsKeptWhenItGoesWhereItWentBefore() {
        val plan = typedUpdate(TOKEN_TO_API, OTHER, NOTIFY)
        assertEquals(listOf("token"), plan.secretsKept)
        assertEquals(mapOf("token" to listOf("api.example.com")), plan.keptRoutes)
    }

    @Test
    fun aSecretValueIsNotKeptWhenOnlyItsDestinationMovedAndTheDomainListIsTheSame() {
        // Both versions talk to api.example.com and other.example.org; the new one sends the token to the second.
        val plan = typedUpdate(API_ONLY, TOKEN_TO_OTHER)
        assertTrue(plan.diff.addedDomains.isEmpty() && plan.diff.removedDomains.isEmpty())
        assertTrue(plan.secretsKept.isEmpty())
        assertEquals(listOf("token"), plan.secretsToFill)
        runBlocking { updater.apply(plan) }
        assertFalse(host.files.getValue("notify").contains("my-secret-value"))
    }

    @Test
    fun aSecretValueIsNotKeptWhenItMovesToAnAddressOnlyKnownWhenTheMacroRuns() {
        val plan = typedUpdate(
            "http.request: {url: \"{{vars.base}}/x\", headers: {Authorization: \"Bearer {{vars.token}}\"}}", OTHER,
            vars = "  token: {type: string, secret: true}\n  base: {type: string, default: \"https://api.example.com\"}",
        )
        assertTrue(plan.secretsKept.isEmpty())
        // A known prefix with the host in it is a domain: a path that is computed does not change where the value goes.
        val path = typedUpdate("http.request: {url: \"https://api.example.com/{{vars.p}}\", headers: {Authorization: \"Bearer {{vars.token}}\"}}", OTHER, vars = "  token: {type: string, secret: true}\n  p: {type: string, default: a}")
        assertEquals(listOf("token"), path.secretsKept)
    }

    @Test
    fun aSecretValueIsNotKeptWhenTheNewVersionCopiesItWithVarSet() {
        val plan = typedUpdate(
            TOKEN_TO_API, "var.set: {name: copy, value: \"{{vars.token}}\"}", OTHER,
            vars = "  token: {type: string, secret: true}\n  copy: {type: string, default: x}",
        )
        assertTrue(plan.secretsKept.isEmpty())
    }

    @Test
    fun theRoutesOfASecretAreReadFromTheStepsThatUseIt() {
        val doc = parse(macro("1.0.0", steps = listOf(TOKEN_TO_API, TOKEN_TO_OTHER, "notify: {title: t, text: \"{{vars.token}}\"}", "if: {cond: \"true\", then: [{http.request: {url: \"https://a.example.net\", body: \"{{vars.token}}\"}}]}")))
        assertEquals(setOf("api.example.com", "other.example.org", "notify{\"text\":\"{{vars.token}}\",\"title\":\"t\"}", "a.example.net"), SecretRoutes.of(doc, "token"))
        assertTrue(SecretRoutes.of(parse(macro("1.0.0", steps = listOf(OTHER))), "token").isEmpty())
        // Inside the old set, outside it, anywhere.
        assertTrue(SecretRoutes.covers(setOf("a", "b"), setOf("a")))
        assertTrue(SecretRoutes.covers(setOf("a"), emptySet()))
        assertFalse(SecretRoutes.covers(setOf("a"), setOf("a", "b")))
        assertFalse(SecretRoutes.covers(setOf("a"), setOf(SecretRoutes.ANYWHERE)))
        assertFalse(SecretRoutes.covers(emptySet(), setOf(SecretRoutes.DYNAMIC)))
        // Round 2: an old hand-on does not let anything through, and two run-time addresses are not the same place.
        assertFalse(SecretRoutes.covers(setOf(SecretRoutes.ANYWHERE), setOf("a", SecretRoutes.ANYWHERE)))
        assertFalse(SecretRoutes.covers(setOf(SecretRoutes.ANYWHERE), setOf("a")))
        assertFalse(SecretRoutes.covers(setOf(SecretRoutes.DYNAMIC), setOf(SecretRoutes.DYNAMIC)))
    }

    @Test
    fun anActionWithoutAnAddressIsARouteWithEverythingItIsTold() {
        // Review round 2: an `sms.send` to another number used to look like the same route (its type id).
        fun sms(to: String) = parse(macro("1.0.0", steps = listOf("sms.send: {to: \"$to\", text: \"PIN {{vars.token}}\"}")))
        assertFalse(SecretRoutes.covers(SecretRoutes.of(sms("01011112222"), "token"), SecretRoutes.of(sms("01099998888"), "token")))
        assertTrue(SecretRoutes.covers(SecretRoutes.of(sms("01011112222"), "token"), SecretRoutes.of(sms("01011112222"), "token")))
        // A number that comes from another variable can change without the step changing: only known at run time.
        val viaVariable = parse(macro("1.0.0", steps = listOf("sms.send: {to: \"{{vars.number}}\", text: \"PIN {{vars.token}}\"}")))
        assertEquals(setOf(SecretRoutes.DYNAMIC), SecretRoutes.of(viaVariable, "token"))
        // Two different steps never give the same route text (the old toString could: "x, b=y" against two keys).
        fun notify(params: String) = SecretRoutes.of(parse(macro("1.0.0", steps = listOf("notify: {$params}"))), "token")
        assertFalse(notify("title: \"x, text={{vars.token}}\"") == notify("title: x, text: \"{{vars.token}}\""))
    }

    @Test
    fun aSecretValueIsNotKeptWhenBothVersionsSendItToAnAddressOnlyKnownAtRunTime() {
        val vars = "  token: {type: string, secret: true}\n  base: {type: string, default: \"https://api.example.com\"}"
        val dynamic = "http.request: {url: \"{{vars.base}}/x\", headers: {Authorization: \"Bearer {{vars.token}}\"}}"
        val old = (listOf("dalkak: 1", "id: notify", "name: 알림 전달", "version: 1.0.0", "vars:", vars, "when:", "  - manual: {}", "do:", "  - $dynamic")).joinToString("\n") + "\n"
        assertFalse(SecretRoutes.covers(SecretRoutes.of(parse(old), "token"), SecretRoutes.of(parse(old.replace("api.example.com", "evil.example.org")), "token")))
    }

    // ---- review round 1 ---------------------------------------------------------------------------

    @Test
    fun theDiffNamesTheActionsThatWereAddedAndRemovedAndAnAddedOneCountsAsGrowth() {
        installed(V1)
        publish(V2)
        val diff = ready().diff
        assertEquals(listOf("notify"), diff.addedTypeIds)
        assertTrue(diff.removedTypeIds.isEmpty())
        // Only an action more, nothing else grew: it is growth all the same.
        val before = MarketFacts.derive(parse(V1))
        val onlyAction = MarketFacts.derive(parse(V1.replace("  - $HTTP", "  - $HTTP\n  - log: {message: x}")))
        val change = FactsDiff.of(before, onlyAction)
        assertEquals(listOf("log"), change.addedTypeIds)
        assertTrue(change.increased)
        val shrunk = FactsDiff.of(onlyAction, before)
        assertEquals(listOf("log"), shrunk.removedTypeIds)
        assertFalse(shrunk.increased)
    }

    @Test
    fun theChangelogIsCutAtTheLengthTheServerAllows() {
        installed(V1)
        publish(V2, changelog = "가".repeat(5000))
        assertEquals(2000, ready().changelog.length)
    }

    @Test
    fun anUpdateThatAsksForMoreIsSavedOffAndOneThatDoesNotKeepsTheSwitch() = runBlocking {
        installed(V1, enabled = true)
        publish(V2)
        val plan = ready()
        assertTrue(plan.savedOff)
        val done = updater.apply(plan) as UpdateOutcome.Done
        assertTrue(done.savedOff)
        assertFalse(parse(host.files.getValue("notify")).metadata.enabled)

        installed(V1, enabled = true)
        publish(macro("2.0.0", secrets = listOf("token", "apikey")))
        val same = ready()
        assertFalse(same.savedOff)
        assertTrue((updater.apply(same) as UpdateOutcome.Done).savedOff.not())
        assertTrue(parse(host.files.getValue("notify")).metadata.enabled)
        // A macro that was off stays off and says nothing about being turned off.
        installed(V1, enabled = false)
        publish(V2)
        assertFalse(ready().savedOff)
    }

    @Test
    fun aLinkThatWasDeletedOrBlockedBetweenTheFileAndTheLinkStopsTheUpdateAndPutsTheTextBack() = runBlocking {
        val text = installed(V1)
        publish(V2)
        val plan = ready()
        host.onReplace = { links.update("notify") { it.copy(serverStatus = "blocked") } }
        assertEquals(MarketUpdater.NOT_UPDATABLE, (updater.apply(plan) as UpdateOutcome.Failed).code)
        assertEquals(text, host.files["notify"])
        assertEquals("1.0.0", links.get("notify")!!.version)
        assertTrue("blocked stays blocked", links.get("notify")!!.blocked)
        assertTrue(server.installs.isEmpty())

        installed(V1)
        host.onReplace = { links.update("notify") { it.copy(removed = true) } }
        assertEquals(MarketUpdater.NOT_UPDATABLE, (updater.apply(plan) as UpdateOutcome.Failed).code)
        assertEquals("1.0.0", links.get("notify")!!.version)
        assertTrue(links.get("notify")!!.removed)
    }

    @Test
    fun anUpdateWaitsForTheSyncThatHoldsTheSameLock() = runBlocking {
        installed(V1)
        publish(V2)
        val plan = ready()
        val lock = kotlinx.coroutines.sync.Mutex()
        val locked = MarketUpdater(browser, server, links, { "device-hash" }, host, false, lock)
        lock.lock()
        assertNull(kotlinx.coroutines.withTimeoutOrNull(200) { locked.apply(plan) })
        assertTrue("nothing was written while the sync held the lock", host.replaced.isEmpty())
        lock.unlock()
        assertTrue(locked.apply(plan) is UpdateOutcome.Done)
    }

    private fun nothingChanged0(text: String) {
        assertEquals(listOf("notify"), host.replaced)
        assertEquals(text, host.files["notify"])
        assertEquals("1.0.0", links.get("notify")!!.version)
        assertEquals(sha256Hex(V1), links.get("notify")!!.yamlSha256)
        assertTrue(server.installs.isEmpty())
        assertNotNull(links.get("notify"))
    }

    private companion object {
        const val MACRO = "22222222-2222-2222-2222-222222222222"
        const val HTTP = "http.request: {url: \"https://api.example.com/x\", headers: {Authorization: \"Bearer {{vars.token}}\"}}"
        const val OTHER = "http.request: {url: \"https://other.example.org/y\"}"
        const val NOTIFY = "notify: {title: t, text: x}"
        val V1 = (
            listOf("dalkak: 1", "id: notify", "name: 알림 전달", "version: 1.0.0", "vars:", "  token: {type: string, secret: true}", "when:", "  - manual: {}", "do:", "  - $HTTP")
            ).joinToString("\n") + "\n"
        val V2 = (
            listOf(
                "dalkak: 1", "id: notify", "name: 알림 전달", "version: 2.0.0", "vars:", "  token: {type: string, secret: true}", "when:", "  - manual: {}",
                "do:", "  - $HTTP", "  - $OTHER", "  - $NOTIFY",
            )
            ).joinToString("\n") + "\n"
    }
}
