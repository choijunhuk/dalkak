package app.dalkak.market

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** What the install screen needs: the listing as it is now and the check of its public version. */
class PreparedInstall(val listing: MarketListing, val check: InstallCheck)

/** The app's market in one place: the files, the client, the daily sync and the install. [MacroRuntime] owns one. */
class MarketHub(
    filesDirectory: File,
    config: MarketConfig,
    transport: MarketTransport,
    private val isFullBuild: Boolean,
    private val host: MarketHost,
    notifier: MarketNotifier,
    private val schedule: (Long) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val files = MarketFiles(File(filesDirectory, "market"))
    val links = MarketLinks(files.linksDirectory)
    private val client = MarketClient(config, transport, files.session)
    private val server = RestMarketServer(client)
    private val forks = MarketForks(files.forksDirectory)

    /** The sync and an update write the links one at a time. */
    private val lock = Mutex()
    private val sync = MarketSync(server, links, files.device::hash, host, notifier, files.syncState, lock, clock)
    private val installer = MarketInstaller(server, links, files.device::hash, host, clock)
    private val updater = MarketUpdater(server, server, links, files.device::hash, host, isFullBuild, lock, clock)
    private val publisher = MarketPublisher(server)

    /** The email side of the account: link an address with a mailed code, or delete the account. */
    val account = MarketAccount(client)

    /** False when the build was given no market address or key: the market tab says it cannot connect. */
    val configured: Boolean get() = client.configured

    suspend fun list(search: String, offset: Int): List<MarketListing> =
        withContext(Dispatchers.IO) { server.list(search, isFullBuild, offset) }

    /** Reads the macro again and checks its public version on this device. Null when the macro is no longer public. */
    suspend fun prepare(id: String): PreparedInstall? = withContext(Dispatchers.IO) {
        val listing = server.macro(id) ?: return@withContext null
        val version = server.version(listing.id, listing.version) ?: return@withContext null
        PreparedInstall(listing, InstallVerifier.verify(version, isFullBuild))
    }

    suspend fun install(listing: MarketListing, plan: InstallPlan): InstallOutcome =
        withContext(Dispatchers.IO) { installer.install(listing, plan).also { scheduleNext() } }

    suspend fun prepareUpdate(localId: String): UpdatePrep = withContext(Dispatchers.IO) { updater.prepare(localId) }

    suspend fun applyUpdate(plan: UpdatePlan): UpdateOutcome = withContext(Dispatchers.IO) { updater.apply(plan).also { scheduleNext() } }

    /** Reads the macro's file and checks it for upload. Throws [MarketException]. */
    suspend fun preparePublish(localId: String): PublishPrep? = withContext(Dispatchers.IO) {
        val yaml = host.yamlOf(localId) ?: return@withContext null
        // A macro that came from the market is not uploaded as it is (its id is the original's): the screen offers a copy.
        if (links.isMarketMacro(localId)) return@withContext PublishPrep.Linked(copyAllowed = !links.mayNotRun(localId))
        publisher.prepare(yaml, forkInput(localId))
    }

    private fun forkInput(localId: String): ForkInput? = forkInputOf(forks.get(localId), links) {
        try {
            server.userId()
        } catch (_: MarketException) {
            null
        }
    }

    /** [copyId] was made from [originId] (a macro of the market): it is remembered for the upload. Nothing when the original is not allowed to run. */
    fun recordFork(copyId: String, originId: String) {
        val origin = links.get(originId)?.takeIf { !it.removed } ?: return
        if (links.mayNotRun(originId)) return
        try {
            forks.put(copyId, origin.macroId)
        } catch (_: IOException) {
            // The copy is uploaded without `forked_from` (it says so).
        }
    }

    /** The macro is deleted: what it was a copy of is forgotten. */
    fun forgetFork(localId: String) = forks.delete(localId)

    suspend fun publish(draft: PublishDraft, title: String, summary: String, changelog: String): PublishResult =
        withContext(Dispatchers.IO) { publisher.publish(draft, title, summary, changelog) }

    /** The account's own macros (public, waiting, hidden, blocked, withdrawn). Throws [MarketException]. */
    suspend fun myMacros(): List<MyMacro> = withContext(Dispatchers.IO) { server.myMacros() }

    suspend fun report(localId: String, reason: String) = withContext(Dispatchers.IO) {
        val link = links.get(localId)?.takeIf { !it.removed } ?: throw MarketException("NOT_FOUND")
        publisher.report(link, reason)
    }

    suspend fun requestEmailCode(address: String) = withContext(Dispatchers.IO) { account.requestCode(address) }

    suspend fun confirmEmailCode(address: String, code: String) = withContext(Dispatchers.IO) { account.confirm(address, code) }

    /** Deletes the account; the links stay and the next sync registers the installs with a new anonymous account. */
    suspend fun deleteAccount() = withContext(Dispatchers.IO) { account.delete() }

    /** Runs the sync; the next one is scheduled whatever came of it. */
    suspend fun syncNow(): SyncResult = withContext(Dispatchers.IO) {
        try {
            sync.sync()
        } finally {
            scheduleNext()
        }
    }

    /** At a start of the app: blocks that could not be applied yet (the macro could not be turned off) are applied now. */
    suspend fun reapplyDenied() = withContext(Dispatchers.IO) { sync.reapplyDenied() }

    /** Sets the alarm for the next sync; none when no macro came from the market. */
    fun scheduleNext() {
        if (!client.configured || links.all().isEmpty()) return
        schedule(MarketSync.nextDueMs(files.syncState.read(), clock()))
    }
}

/** What the market needs from the app's macros. [MacroRuntime] implements it. */
interface MarketHost : SyncHost, InstallHost, UpdateHost

/** What an update and an upload need from the macro files. */
interface UpdateHost {
    /** The text of the macro's file, or null when it is not there or cannot be read. */
    suspend fun yamlOf(localId: String): String?

    /** Replaces the file's text with [yaml] in one step, only while it still is [expected]. False when it was not done (the file stays as it was). */
    suspend fun replace(localId: String, expected: String, yaml: String): Boolean
}
