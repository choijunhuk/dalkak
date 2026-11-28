package app.dalkak.market

import app.dalkak.store.atomicWrite
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException
import org.json.JSONObject

/** When the sync last tried and last got an answer, for the schedule. `files/market/sync.json`. */
class SyncStateStore(private val file: File) {
    data class State(val lastAttemptMs: Long, val lastSuccessMs: Long)

    fun read(): State = try {
        val json = JSONObject(file.readText(Charsets.UTF_8))
        State(json.optLong("last_attempt_at", 0L), json.optLong("last_success_at", 0L))
    } catch (_: IOException) {
        State(0L, 0L)
    } catch (_: JSONException) {
        State(0L, 0L)
    }

    fun write(state: State) {
        try {
            atomicWrite(file, JSONObject().put("last_attempt_at", state.lastAttemptMs).put("last_success_at", state.lastSuccessMs).toString())
        } catch (_: IOException) {
            // Only the schedule suffers: the alarm is set from memory this time and the next start tries sooner.
        }
    }
}

enum class SyncResult { NOTHING_TO_DO, OK, FAILED }

/** What the sync asks of the server, one install per entry. [runs] are the runs since the last report. */
data class HeartbeatItem(val installId: String, val enabled: Boolean, val runs: Int, val removed: Boolean)

/** `result` is `ok`, `not_found` or `rate_limited`; the rest only for `ok`. */
data class HeartbeatAnswer(val installId: String, val result: String, val macroStatus: String?, val publishedVersion: String?, val blockReason: String?)

/**
 * What `install` answers. [adopted] is true when the server moved the install named in `previous_install_id` to this
 * account (same id); the macro's state at that time ([macroStatus], blocked included) comes with it.
 */
data class InstallAnswer(
    val installId: String,
    val adopted: Boolean = false,
    val macroStatus: String? = null,
    val publishedVersion: String? = null,
    val blockReason: String? = null,
)

/** What the sync needs from the server. [MarketServer] is the REST one. */
interface SyncServer {
    /** Throws [MarketException]. */
    fun heartbeat(items: List<HeartbeatItem>): List<HeartbeatAnswer>

    /** Registers the install. Returns the install id. Throws [MarketException]. */
    fun install(macroId: String, version: String, deviceHash: String): String

    /** Registers the install again after the account changed: [previousInstallId] is asked to move to this account. Throws [MarketException]. */
    fun reinstall(macroId: String, version: String, deviceHash: String, previousInstallId: String?): InstallAnswer =
        InstallAnswer(install(macroId, version, deviceHash))

    /** The id of the account the calls are made as now. Throws [MarketException]. */
    fun userId(): String
}

/** What the sync needs from the app: the macro files and switches. */
interface SyncHost {
    /** Ids of the macro files on the device, or null when that cannot be told. */
    fun macroIdsOnDisk(): Set<String>?
    fun isEnabled(macroId: String): Boolean
    fun nameOf(macroId: String): String

    /** Turns the macro off. False when it could not be done. */
    suspend fun disable(macroId: String): Boolean

    /** Removes the requests the macro has waiting for delivery (it is blocked or unknown to the server). */
    fun dropQueued(macroId: String)
    fun runsBetween(macroId: String, fromMs: Long, toMs: Long): Int
}

interface MarketNotifier {
    fun blocked(macroId: String, name: String, reason: String?)
    fun notFound(macroId: String, name: String)
    fun staleDisabled(macroId: String, name: String)
}

/**
 * The daily sync (market design section 6): reports, takes the server's status for each install and acts on it.
 * Blocked is an end state on the device: only an explicit `published`, `withdrawn` or `hidden` of a heartbeat lifts it.
 */
class MarketSync(
    private val server: SyncServer,
    private val links: MarketLinks,
    private val deviceHash: () -> String,
    private val host: SyncHost,
    private val notifier: MarketNotifier,
    private val state: SyncStateStore,
    /** Held for a whole run; [MarketUpdater.apply] takes the same one. */
    private val lock: Mutex = Mutex(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** A link file or the like could not be written in this run: the sync counts as failed and is tried again sooner. */
    private var localFailure = false

    suspend fun sync(): SyncResult = lock.withLock {
        if (links.all().isEmpty() && links.unreadableIds.isEmpty()) return@withLock SyncResult.NOTHING_TO_DO
        val now = clock()
        val deadline = now + BUDGET_MILLIS
        val before = state.read()
        state.write(before.copy(lastAttemptMs = now))
        localFailure = false

        forgetDeleted()
        reapplyLocked()
        // What the server says about blocking comes first: the broadcast that holds the sync is short.
        var failed = reportAll(now)
        // After the attempt, answered or not: a device that cannot reach the server is the case this rule is for.
        applyStaleRule(now)
        failed = registerAll(deadline, now) || failed

        failed = failed || localFailure
        if (!failed) state.write(SyncStateStore.State(now, now))
        if (failed) SyncResult.FAILED else SyncResult.OK
    }

    /** At a start of the app: a block or unknown install whose macro could not be turned off yet is turned off now. */
    suspend fun reapplyDenied() = lock.withLock { reapplyLocked() }

    private suspend fun reapplyLocked() {
        links.all().filter { (_, link) -> !link.removed && link.denied && link.disablePending }.forEach { (id, link) ->
            guarded { enforce(id, if (link.blocked) ServerStatus.BLOCKED else ServerStatus.NOT_FOUND) }
        }
    }

    /** One item's failure to write a file does not stop the others. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (_: IOException) {
            localFailure = true
        }
    }

    /** A macro that is gone from the device (deleted some other way than the screen) is reported as removed. */
    private fun forgetDeleted() {
        val present = host.macroIdsOnDisk() ?: return
        links.all().filter { (id, link) -> !link.removed && id !in present }.keys.forEach { guarded { links.markRemoved(it) } }
    }

    /**
     * Installs the server does not know yet: saved while the server could not be reached, or the account changed and
     * the server lost them. A few per run (the server allows 10 a minute and 50 a day per user) and only in the time
     * left. Returns true when the server could not be reached or some are left for the next run.
     */
    private suspend fun registerAll(deadline: Long, now: Long): Boolean {
        // A link that waits for an update is tried once a day too (one run a day): an answer, "not current" included,
        // is the server speaking, which the 7 day rule counts.
        // Links that wait for an update go last: they are usually refused again (VERSION_NOT_CURRENT) and must not use up
        // the few registrations a sync makes before new installs and re-registrations get theirs.
        val todo = links.all().filter { (_, link) -> !link.removed && !link.denied && (link.installId == null || link.reregister || link.updateRequired) }
            .toList().sortedBy { (_, link) -> link.updateRequired && link.installId != null && !link.reregister }
        var done = 0
        var left = false
        for ((id, link) in todo) {
            if (done >= MAX_REGISTRATIONS || clock() > deadline) return true
            done++
            try {
                // The old install id goes along: when the account of the install is gone, the server moves it to this account.
                val answer = server.reinstall(link.macroId, link.version, deviceHash(), link.installId)
                links.registered(id, answer.installId, userIdOrNull())
                links.update(id) { it.copy(lastSyncedAtMs = now, staleHandled = false) }
                if (answer.adopted) {
                    answer.macroStatus?.let { guarded { takeStatus(id, links.get(id) ?: return@guarded, it, answer.publishedVersion, answer.blockReason, now) } }
                }
            } catch (failure: MarketException) {
                if (failure.code in UNREACHABLE) return true
                if (failure.code == VERSION_NOT_CURRENT) {
                    // An old version: the macro waits (it does not run, MarketLinks.mayNotRun) until an update registers the new one.
                    guarded { links.update(id) { it.copy(updateRequired = true, lastSyncedAtMs = now, staleHandled = false) } }
                    continue
                }
                // Only an answer about this macro switches it off; anything else (a proxy's 4xx, a code this app does not
                // know) is tried again next time. Meanwhile the macro does not run (MarketLinks.mayNotRun).
                if (failure.code !in REFUSED) {
                    left = true
                    continue
                }
                // The server answered and refused (the macro is not installable, the version is old): fail closed.
                // A blocked macro is told the same way (the server does not say "blocked" here), and stays blocked on the device.
                guarded {
                    links.update(id) { it.copy(serverStatus = ServerStatus.NOT_FOUND, reregister = false, staleHandled = false, lastSyncedAtMs = now) }
                    enforce(id, ServerStatus.NOT_FOUND)
                }
            } catch (_: IOException) {
                localFailure = true
            }
        }
        return left
    }

    private fun userIdOrNull(): String? = try {
        server.userId()
    } catch (_: MarketException) {
        null
    }

    /** One heartbeat for every registered install. Returns true when the server could not be reached. */
    private suspend fun reportAll(now: Long): Boolean {
        // A link that waits to be registered again has an install id the server does not know: it is not reported (unless its macro is deleted).
        val currentUser by lazy { userIdOrNull() }
        val entries = links.all().filter { (_, link) -> link.installId != null && (!link.reregister || link.removed) }
        if (entries.isEmpty()) return false
        // One entry per install id (a deleted macro and its new install can share one): the live link speaks for it.
        val byInstall = entries.entries.groupBy({ it.value.installId!! }, { it.key to it.value })
        val runs = entries.mapValues { (id, link) -> host.runsBetween(id, link.reportedUntilMs, now) }
        val items = byInstall.map { (installId, group) ->
            val live = group.firstOrNull { !it.second.removed }
            val id = (live ?: group.first()).first
            HeartbeatItem(installId, live != null && host.isEnabled(id), runs.getValue(id), live == null)
        }
        var unreachable = false
        for (chunk in items.chunked(MAX_ITEMS)) {
            val answers = try {
                server.heartbeat(chunk)
            } catch (failure: MarketException) {
                unreachable = true
                continue
            }
            answers.forEach { answer ->
                byInstall[answer.installId]?.forEach { (localId, link) -> guarded { apply(localId, link, answer, now) { currentUser } } }
            }
        }
        return unreachable
    }

    private suspend fun apply(localId: String, link: MarketLink, answer: HeartbeatAnswer, now: Long, currentUser: () -> String?) {
        when (answer.result) {
            "ok" -> {
                if (link.removed) {
                    links.delete(localId)
                    return
                }
                takeStatus(localId, link, answer.macroStatus, answer.publishedVersion, answer.blockReason, now, reported = true)
            }
            "not_found" -> {
                if (link.removed) {
                    links.delete(localId)
                    return
                }
                if (link.blocked) {
                    // Blocked is an end state: "unknown" does not lift it.
                    links.update(localId) { it.copy(lastSyncedAtMs = now) }
                    enforce(localId, ServerStatus.BLOCKED)
                    return
                }
                if (link.userId != null && currentUser()?.let { it != link.userId } == true) {
                    // The account is another one than the one that registered this install: the server lost it, not refused it. Register it again.
                    // A macro the author withdrew or the market hid is registered again too: the server moves the install along (`previous_install_id`).
                    links.update(localId) { it.copy(reregister = true, lastSyncedAtMs = now) }
                    return
                }
                // The server does not know this install (fail closed): off, and told once.
                links.update(localId) { it.copy(serverStatus = ServerStatus.NOT_FOUND, lastSyncedAtMs = now, staleHandled = false) }
                enforce(localId, ServerStatus.NOT_FOUND)
            }
            // "rate_limited": nothing changes; the runs stay unreported and go with the next call.
        }
    }

    /** What the server said about the macro (a heartbeat, or an install that moved): kept on the link; a block is applied. */
    private suspend fun takeStatus(
        localId: String, link: MarketLink, status: String?, published: String?, reason: String?, now: Long, reported: Boolean = false,
    ) {
        // A block stays until the server says out loud that it is lifted.
        val keepBlocked = link.blocked && status != ServerStatus.BLOCKED && status !in LIFTS
        links.update(localId) {
            val moved = if (reported) it.copy(reportedUntilMs = now) else it
            if (keepBlocked) {
                moved.copy(lastSyncedAtMs = now, staleHandled = false)
            } else {
                moved.copy(
                    serverStatus = status, publishedVersion = published, blockReason = reason?.take(MAX_REASON),
                    lastSyncedAtMs = now, staleHandled = false,
                    notified = if (status == ServerStatus.BLOCKED) it.notified else null,
                    disablePending = if (status == ServerStatus.BLOCKED) it.disablePending else false,
                )
            }
        }
        if (links.get(localId)?.blocked == true) enforce(localId, ServerStatus.BLOCKED)
    }

    /**
     * The macro of a blocked or unknown install: off (marked for a retry when that failed, which the run-time checks
     * cover meanwhile), its waiting requests gone, the user told once.
     */
    private suspend fun enforce(localId: String, status: String) {
        val off = !host.isEnabled(localId) || host.disable(localId)
        host.dropQueued(localId)
        val link = links.get(localId) ?: return
        if (link.disablePending == off) links.update(localId) { it.copy(disablePending = !off) }
        if (link.notified != status) {
            if (status == ServerStatus.BLOCKED) notifier.blocked(localId, host.nameOf(localId), link.blockReason)
            else notifier.notFound(localId, host.nameOf(localId))
            links.update(localId) { it.copy(notified = status) }
        }
    }

    /**
     * More than [STALE_MILLIS] without an answer (strictly more: exactly seven days is not yet) turns off a macro
     * whose device-derived risk is `high` (market design section 2), and tells the user once. A macro that was off
     * already is not marked: when the user turns it on later, the next failed sync turns it off again.
     */
    private suspend fun applyStaleRule(now: Long) {
        links.all().filter { (_, link) -> !link.removed && !link.staleHandled && link.risk == "high" && now - link.lastSyncedAtMs > STALE_MILLIS }
            .forEach { (id, _) ->
                guarded {
                    if (!host.isEnabled(id) || !host.disable(id)) return@guarded
                    links.update(id) { it.copy(staleHandled = true) }
                    notifier.staleDisabled(id, host.nameOf(id))
                }
            }
    }

    companion object {
        val STALE_MILLIS: Long = TimeUnit.DAYS.toMillis(7)
        const val MAX_ITEMS = 100

        /** Registrations in one run (new ones and again ones together). */
        const val MAX_REGISTRATIONS = 5

        /** The time a run may take: the broadcast that holds it lasts a short while. */
        val BUDGET_MILLIS: Long = TimeUnit.SECONDS.toMillis(45)
        const val MAX_REASON = 200

        /** What a heartbeat must say for a block to be lifted. */
        private val LIFTS = setOf(ServerStatus.PUBLISHED, ServerStatus.WITHDRAWN, ServerStatus.HIDDEN)

        /** Codes that mean the server was not reached (or not usable now): the sync counts as failed. */
        private val UNREACHABLE = setOf(
            MarketException.NETWORK, MarketException.BAD_RESPONSE, MarketException.SIGNUP_FAILED, MarketException.UNAUTHENTICATED,
            MarketException.RATE_LIMITED, MarketException.NOT_CONFIGURED, "SERVER", "INTERNAL",
        )

        /** What `install` answers about the macro itself (server `market_install`, request checks): these switch it off. */
        private val REFUSED = setOf("NOT_FOUND", "NOT_INSTALLABLE", "BAD_REQUEST")

        /** `install` answers this when the version is not the public one: the macro waits for an update (it does not run, it is not turned off). */
        private const val VERSION_NOT_CURRENT = "VERSION_NOT_CURRENT"

        /** When the next sync is due: a day after the last one that worked, a few hours after one that failed. */
        fun nextDueMs(state: SyncStateStore.State, nowMs: Long): Long {
            if (state.lastAttemptMs == 0L) return nowMs
            val wait = if (state.lastSuccessMs >= state.lastAttemptMs) TimeUnit.HOURS.toMillis(24) else TimeUnit.HOURS.toMillis(6)
            return state.lastAttemptMs + wait
        }
    }
}
