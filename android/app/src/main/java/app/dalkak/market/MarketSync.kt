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

/** What the sync needs from the server. [MarketServer] is the REST one. */
interface SyncServer {
    /** Throws [MarketException]. */
    fun heartbeat(items: List<HeartbeatItem>): List<HeartbeatAnswer>

    /** Registers the install. Returns the install id. Throws [MarketException]. */
    fun install(macroId: String, version: String, deviceHash: String): String
}

/** What the sync needs from the app: the macro files and switches. */
interface SyncHost {
    /** Ids of the macro files on the device, or null when that cannot be told. */
    fun macroIdsOnDisk(): Set<String>?
    fun isEnabled(macroId: String): Boolean
    fun nameOf(macroId: String): String

    /** Turns the macro off. False when it could not be done. */
    suspend fun disable(macroId: String): Boolean
    fun runsBetween(macroId: String, fromMs: Long, toMs: Long): Int
}

interface MarketNotifier {
    fun blocked(macroId: String, name: String, reason: String?)
    fun notFound(macroId: String, name: String)
    fun staleDisabled(macroId: String, name: String)
}

/** The daily sync (market design section 6): reports, takes the server's status for each install and acts on it. */
class MarketSync(
    private val server: SyncServer,
    private val links: MarketLinks,
    private val deviceHash: () -> String,
    private val host: SyncHost,
    private val notifier: MarketNotifier,
    private val state: SyncStateStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()

    suspend fun sync(): SyncResult = lock.withLock {
        if (links.all().isEmpty()) return@withLock SyncResult.NOTHING_TO_DO
        val now = clock()
        val before = state.read()
        state.write(before.copy(lastAttemptMs = now))
        var failed = false

        forgetDeleted()
        failed = registerPending() || failed
        failed = reportAll(now) || failed
        // After the attempt, answered or not: a device that cannot reach the server is the case this rule is for.
        applyStaleRule(now)

        if (!failed) state.write(SyncStateStore.State(now, now))
        if (failed) SyncResult.FAILED else SyncResult.OK
    }

    /** A macro that is gone from the device (deleted some other way than the screen) is reported as removed. */
    private fun forgetDeleted() {
        val present = host.macroIdsOnDisk() ?: return
        links.all().filter { (id, link) -> !link.removed && id !in present }.keys.forEach { links.markRemoved(it) }
    }

    /** Installs the server does not know yet (saved while the server could not be reached). Returns true when the server could not be reached. */
    private fun registerPending(): Boolean {
        var unreachable = false
        links.all().filter { (_, link) -> link.installId == null && !link.removed }.forEach { (id, link) ->
            try {
                val installId = server.install(link.macroId, link.version, deviceHash())
                links.update(id) { it.copy(installId = installId) }
            } catch (failure: MarketException) {
                // The server answered and refused (the version is old, the macro is not installable): the install stays unregistered.
                if (failure.code in UNREACHABLE) unreachable = true
            } catch (_: IOException) {
                unreachable = true
            }
        }
        return unreachable
    }

    /** One heartbeat for every registered install. Returns true when the server could not be reached. */
    private suspend fun reportAll(now: Long): Boolean {
        val entries = links.all().filter { (_, link) -> link.installId != null }
        if (entries.isEmpty()) return false
        val byInstall = entries.entries.associate { (id, link) -> link.installId!! to (id to link) }
        val runs = entries.mapValues { (id, link) -> host.runsBetween(id, link.reportedUntilMs, now) }
        val items = entries.map { (id, link) ->
            HeartbeatItem(link.installId!!, !link.removed && host.isEnabled(id), runs.getValue(id), link.removed)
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
                val (localId, link) = byInstall[answer.installId] ?: return@forEach
                apply(localId, link, answer, now)
            }
        }
        return unreachable
    }

    private suspend fun apply(localId: String, link: MarketLink, answer: HeartbeatAnswer, now: Long) {
        when (answer.result) {
            "ok" -> {
                if (link.removed) {
                    links.delete(localId)
                    return
                }
                val status = answer.macroStatus
                links.update(localId) {
                    it.copy(
                        serverStatus = status, publishedVersion = answer.publishedVersion, blockReason = answer.blockReason,
                        reportedUntilMs = now, lastSyncedAtMs = now, staleHandled = false,
                        notified = if (status == ServerStatus.BLOCKED) it.notified else null,
                    )
                }
                if (status == ServerStatus.BLOCKED) {
                    if (host.isEnabled(localId)) host.disable(localId)
                    if (link.notified != ServerStatus.BLOCKED) {
                        notifier.blocked(localId, host.nameOf(localId), answer.blockReason)
                        links.update(localId) { it.copy(notified = ServerStatus.BLOCKED) }
                    }
                }
            }
            "not_found" -> {
                if (link.removed) {
                    links.delete(localId)
                    return
                }
                // The server does not know this install (fail closed): off, and told once.
                links.update(localId) { it.copy(serverStatus = ServerStatus.NOT_FOUND, lastSyncedAtMs = now, staleHandled = false) }
                if (host.isEnabled(localId)) host.disable(localId)
                if (link.notified != ServerStatus.NOT_FOUND) {
                    notifier.notFound(localId, host.nameOf(localId))
                    links.update(localId) { it.copy(notified = ServerStatus.NOT_FOUND) }
                }
            }
            // "rate_limited": nothing changes; the runs stay unreported and go with the next call.
        }
    }

    /**
     * More than [STALE_MILLIS] without an answer (strictly more: exactly seven days is not yet) turns off a macro
     * whose device-derived risk is `high` (market design section 2), and tells the user once.
     */
    private suspend fun applyStaleRule(now: Long) {
        links.all().filter { (_, link) -> !link.removed && !link.staleHandled && link.risk == "high" && now - link.lastSyncedAtMs > STALE_MILLIS }
            .forEach { (id, _) ->
                val wasOn = host.isEnabled(id)
                if (wasOn && !host.disable(id)) return@forEach
                links.update(id) { it.copy(staleHandled = true) }
                if (wasOn) notifier.staleDisabled(id, host.nameOf(id))
            }
    }

    companion object {
        val STALE_MILLIS: Long = TimeUnit.DAYS.toMillis(7)
        const val MAX_ITEMS = 100

        /** Codes that mean the server was not reached (or not usable now): the sync counts as failed. */
        private val UNREACHABLE = setOf(
            MarketException.NETWORK, MarketException.BAD_RESPONSE, MarketException.SIGNUP_FAILED, MarketException.UNAUTHENTICATED,
            MarketException.RATE_LIMITED, MarketException.NOT_CONFIGURED, "SERVER", "INTERNAL",
        )

        /** When the next sync is due: a day after the last one that worked, a few hours after one that failed. */
        fun nextDueMs(state: SyncStateStore.State, nowMs: Long): Long {
            if (state.lastAttemptMs == 0L) return nowMs
            val wait = if (state.lastSuccessMs >= state.lastAttemptMs) TimeUnit.HOURS.toMillis(24) else TimeUnit.HOURS.toMillis(6)
            return state.lastAttemptMs + wait
        }
    }
}
