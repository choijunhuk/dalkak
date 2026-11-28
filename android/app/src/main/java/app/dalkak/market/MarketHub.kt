package app.dalkak.market

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the install screen needs: the listing as it is now and the check of its public version. */
class PreparedInstall(val listing: MarketListing, val check: InstallCheck)

/** The app's market in one place: the files, the client, the daily sync and the install. [MacroRuntime] owns one. */
class MarketHub(
    filesDirectory: File,
    config: MarketConfig,
    transport: MarketTransport,
    private val isFullBuild: Boolean,
    host: MarketHost,
    notifier: MarketNotifier,
    private val schedule: (Long) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val files = MarketFiles(File(filesDirectory, "market"))
    val links = MarketLinks(files.linksDirectory)
    private val client = MarketClient(config, transport, files.session)
    private val server = RestMarketServer(client)
    private val sync = MarketSync(server, links, files.device::hash, host, notifier, files.syncState, clock)
    private val installer = MarketInstaller(server, links, files.device::hash, host, clock)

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
interface MarketHost : SyncHost, InstallHost
