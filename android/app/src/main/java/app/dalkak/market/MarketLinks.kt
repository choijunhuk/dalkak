package app.dalkak.market

import app.dalkak.store.atomicWrite
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONException
import org.json.JSONObject

/** What the server last said about a macro (`macro_status` of the sync). */
object ServerStatus {
    const val PUBLISHED = "published"
    const val PENDING_REVIEW = "pending_review"
    const val HIDDEN = "hidden"
    const val BLOCKED = "blocked"
    const val WITHDRAWN = "withdrawn"

    /** The install id is unknown to the server (answer of the sync, not a macro status). Fail closed. */
    const val NOT_FOUND = "not_found"
}

/**
 * Where an installed macro came from: `files/market/links/<local macro id>.json`. Source information only; the macro
 * itself is the YAML file. [installId] is null while the server has not registered the install ("서버 등록 대기").
 */
data class MarketLink(
    val macroId: String,
    val slug: String,
    val title: String,
    val version: String,
    val installId: String?,
    /** SHA-256 of the YAML text as received. */
    val yamlSha256: String,
    val installedAtMs: Long,
    /** `low`, `medium` or `high`, derived on this device. */
    val risk: String,
    /** The runs that started before this time are reported already. */
    val reportedUntilMs: Long,
    val serverStatus: String? = null,
    val publishedVersion: String? = null,
    val blockReason: String? = null,
    /** The user deleted the macro; the next sync tells the server, then the file goes. */
    val removed: Boolean = false,
    /** Last time the server answered for this install. Starts at the install time. */
    val lastSyncedAtMs: Long,
    /** The 7 day rule turned this macro off (or found it off); cleared by the next answer. */
    val staleHandled: Boolean = false,
    /** What the user was told already ([ServerStatus.BLOCKED] or [ServerStatus.NOT_FOUND]), so it is told once. */
    val notified: String? = null,
    /** The anonymous account that registered the install. Null for a link made before it was recorded. */
    val userId: String? = null,
    /** The account changed and the server does not know the install: it is registered again, a few at a time. */
    val reregister: Boolean = false,
    /** Blocked or not found, and turning the macro off did not work yet: the next start and the next sync try again. */
    val disablePending: Boolean = false,
    /** SHA-256 of the YAML text that was saved (the received one is [yamlSha256]); a later "your edits are lost" warning compares with it. */
    val savedSha256: String? = null,
    /**
     * SHA-256 of the saved macro without its id, its switch and its secret values ([coreSha256]). The switch and the
     * secret values change the file's text without being the user's edits, so "your edits are lost" compares this.
     */
    val coreSha256: String? = null,
    /** The server refused to register this install again because its version is not the current one: it runs again after an update. */
    val updateRequired: Boolean = false,
) {
    val blocked: Boolean get() = serverStatus == ServerStatus.BLOCKED

    /** Blocked, or the server does not know the install: the macro does not run and cannot be turned on. */
    val denied: Boolean get() = blocked || serverStatus == ServerStatus.NOT_FOUND
    val withdrawn: Boolean get() = serverStatus == ServerStatus.WITHDRAWN
    val registrationPending: Boolean get() = installId == null

    /** A newer public version exists and the author has not withdrawn the macro. */
    val updateAvailable: Boolean
        get() = serverStatus == ServerStatus.PUBLISHED && publishedVersion != null && compareVersions(publishedVersion, version) > 0

    /** The update screen is offered: an update is out, or the install cannot be registered again without one. */
    val canUpdate: Boolean get() = !removed && !denied && (updateAvailable || updateRequired)

    fun toJson(): JSONObject = JSONObject()
        .put("macro_id", macroId).put("slug", slug).put("title", title).put("version", version)
        .put("install_id", installId ?: JSONObject.NULL).put("yaml_sha256", yamlSha256).put("installed_at", installedAtMs)
        .put("risk", risk).put("reported_until", reportedUntilMs)
        .put("server_status", serverStatus ?: JSONObject.NULL).put("published_version", publishedVersion ?: JSONObject.NULL)
        .put("block_reason", blockReason ?: JSONObject.NULL).put("removed", removed).put("last_synced_at", lastSyncedAtMs)
        .put("stale_handled", staleHandled).put("notified", notified ?: JSONObject.NULL)
        .put("user_id", userId ?: JSONObject.NULL).put("reregister", reregister).put("disable_pending", disablePending)
        .put("saved_sha256", savedSha256 ?: JSONObject.NULL).put("core_sha256", coreSha256 ?: JSONObject.NULL)
        .put("update_required", updateRequired)

    companion object {
        fun fromJson(json: JSONObject): MarketLink = MarketLink(
            macroId = json.getString("macro_id"), slug = json.getString("slug"), title = json.optString("title"),
            version = json.getString("version"), installId = json.optStringOrNull("install_id"),
            yamlSha256 = json.getString("yaml_sha256"), installedAtMs = json.getLong("installed_at"), risk = json.getString("risk"),
            reportedUntilMs = json.getLong("reported_until"), serverStatus = json.optStringOrNull("server_status"),
            publishedVersion = json.optStringOrNull("published_version"), blockReason = json.optStringOrNull("block_reason"),
            removed = json.optBoolean("removed", false), lastSyncedAtMs = json.getLong("last_synced_at"),
            staleHandled = json.optBoolean("stale_handled", false), notified = json.optStringOrNull("notified"),
            userId = json.optStringOrNull("user_id"), reregister = json.optBoolean("reregister", false),
            disablePending = json.optBoolean("disable_pending", false), savedSha256 = json.optStringOrNull("saved_sha256"),
            coreSha256 = json.optStringOrNull("core_sha256"), updateRequired = json.optBoolean("update_required", false),
        )

        private fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else getString(key)
    }
}

/** Versions are three numbers (`1.10.0`); they compare by number, not by text. */
internal fun compareVersions(a: String, b: String): Int {
    val left = a.split('.').map { it.toLongOrNull() ?: 0L }
    val right = b.split('.').map { it.toLongOrNull() ?: 0L }
    for (index in 0 until maxOf(left.size, right.size)) {
        val order = (left.getOrElse(index) { 0L }).compareTo(right.getOrElse(index) { 0L })
        if (order != 0) return order
    }
    return 0
}

/**
 * The link files, with the current set kept in memory ([state]) so screens and the HTTP handler read them without
 * touching the disk. A file that cannot be read is remembered in [unreadableIds]: its macro is a blocked market macro.
 */
class MarketLinks(private val directory: File) {
    /** Link files that could not be read: their macros are taken for market macros that are blocked (fail closed). */
    private val unreadable = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val mutable = MutableStateFlow(load())
    val state: StateFlow<Map<String, MarketLink>> = mutable

    val unreadableIds: Set<String> get() = unreadable.toSet()

    fun all(): Map<String, MarketLink> = mutable.value

    fun get(localId: String): MarketLink? = mutable.value[localId]

    /** A macro that came from the market and is still on the device: its HTTP requests follow the stricter rules. */
    fun isMarketMacro(localId: String): Boolean = localId in unreadable || mutable.value[localId]?.removed == false

    /** A blocked macro cannot be turned on again. A link file that cannot be read counts as blocked. */
    fun isBlocked(localId: String): Boolean = localId in unreadable || mutable.value[localId]?.let { !it.removed && it.blocked } == true

    /** Blocked, or the server does not know the install: the macro does not run, its requests do not go out, it cannot be turned on. */
    fun isDenied(localId: String): Boolean = isBlocked(localId) || mutable.value[localId]?.let { !it.removed && it.denied } == true

    /**
     * Denied, or not registered with the server yet (a first registration that did not go through, or one again after the
     * account changed): the server could not tell this install about a block, so it does not run and its requests do not
     * go out until it is registered. Turning it on and off is left alone (a wait is not a block).
     */
    fun mayNotRun(localId: String): Boolean =
        isDenied(localId) || mutable.value[localId]?.let { !it.removed && (it.installId == null || it.reregister || it.updateRequired) } == true

    /** Writes the file first; the memory follows only when the write worked. Throws [IOException] when it did not. */
    @Synchronized
    fun put(localId: String, link: MarketLink) {
        require(ID.matches(localId)) { "올바른 매크로 id가 아닙니다." }
        atomicWrite(File(directory, "$localId.json"), link.toJson().toString())
        unreadable.remove(localId)
        mutable.value = mutable.value + (localId to link)
    }

    /**
     * The install of [localId] is registered as [installId] by [userId]. A link of a deleted macro that still holds the
     * same install id (the macro was installed again before the sync reported the deletion) is dropped: its report
     * would tell the server that this new install was removed.
     */
    @Synchronized
    fun registered(localId: String, installId: String, userId: String?) {
        update(localId) { it.copy(installId = installId, userId = userId, reregister = false, updateRequired = false) }
        mutable.value.filter { (id, link) -> id != localId && link.removed && link.installId == installId }.keys.forEach { delete(it) }
    }

    @Synchronized
    fun update(localId: String, change: (MarketLink) -> MarketLink) {
        val link = mutable.value[localId] ?: return
        put(localId, change(link))
    }

    /** The macro was deleted: the link stays, marked, until the next sync has told the server. A link the server never knew goes at once. */
    @Synchronized
    fun markRemoved(localId: String) {
        // A link file that cannot be read cannot be reported (its install id is unknown): it goes with the macro.
        if (localId in unreadable) return delete(localId)
        val link = mutable.value[localId] ?: return
        if (link.removed) return
        if (link.installId == null) delete(localId) else put(localId, link.copy(removed = true))
    }

    @Synchronized
    fun delete(localId: String) {
        if (!ID.matches(localId)) return
        java.nio.file.Files.deleteIfExists(File(directory, "$localId.json").toPath())
        unreadable.remove(localId)
        mutable.value = mutable.value - localId
    }

    private fun load(): Map<String, MarketLink> {
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(".json") } ?: return emptyMap()
        return files.mapNotNull { file ->
            val id = file.name.removeSuffix(".json")
            if (!ID.matches(id)) return@mapNotNull null
            try {
                id to MarketLink.fromJson(JSONObject(file.readText(Charsets.UTF_8)))
            } catch (_: IOException) {
                unreadable += id
                null
            } catch (_: JSONException) {
                unreadable += id
                null
            }
        }.toMap()
    }

    private companion object {
        val ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    }
}
