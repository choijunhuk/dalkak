package app.dalkak.market

import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** One public macro of the market. [facts] is the server's value for [version]; the install screen shows what the device derives itself. */
data class MarketListing(
    val id: String,
    val slug: String,
    val title: String,
    val summary: String,
    val version: String,
    val variant: String,
    val retainedInstalls: Int,
    val facts: JSONObject?,
) {
    /** The server's word for the list card only (the install screen uses the device's own value). */
    val risk: String? get() = facts?.optString("risk")?.takeIf { it.isNotEmpty() }
}

/** What the screens use. [RestMarketServer] is the one over [MarketClient]. */
interface MarketBrowser {
    /** Throws [MarketException]. */
    fun list(search: String, isFullBuild: Boolean, offset: Int): List<MarketListing>

    /** The macro as it is now (its public version may have moved since the list was read). Null when it is gone. */
    fun macro(id: String): MarketListing?
    fun version(macroId: String, version: String): ServerVersion?
}

/**
 * The query text of the market list. The search term goes into a PostgREST `or=(...)` filter, so its syntax characters
 * (`*` `,` `(` `)` `.` `:` and the quote) and the `ilike` wildcards (`%` `_` `\`) are removed first; what is left is URL encoded.
 */
object MarketQueries {
    const val PAGE_SIZE = 50
    const val MAX_SEARCH = 50

    private val REMOVED = setOf('*', ',', '(', ')', '.', ':', '"', '%', '_', '\\')
    private const val SELECT = "id,slug,title,summary,published_version,variant,retained_installs,macro_versions(version,facts)"
    private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val VERSION = Regex("[0-9]{1,9}\\.[0-9]{1,9}\\.[0-9]{1,9}")

    /** The search words with the syntax characters taken out, trimmed, at most [MAX_SEARCH] characters. Empty means no filter. */
    fun cleanSearch(text: String): String =
        text.filterNot { it in REMOVED || it.isISOControl() }.trim().replace(Regex("\\s+"), " ").take(MAX_SEARCH).trim()

    fun list(search: String, isFullBuild: Boolean, offset: Int): String {
        val parts = mutableListOf("select=$SELECT", "order=retained_installs.desc,id.asc", "limit=$PAGE_SIZE", "offset=${offset.coerceAtLeast(0)}")
        // The Play build shows `variant = any` only.
        if (!isFullBuild) parts += "variant=eq.any"
        val clean = cleanSearch(search)
        if (clean.isNotEmpty()) {
            val encoded = URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
            parts += "or=(title.ilike.*$encoded*,summary.ilike.*$encoded*)"
        }
        return "/rest/v1/macros?" + parts.joinToString("&")
    }

    fun macro(id: String): String? =
        if (UUID.matches(id)) "/rest/v1/macros?id=eq.$id&select=$SELECT" else null

    fun version(macroId: String, version: String): String? =
        if (UUID.matches(macroId) && VERSION.matches(version)) {
            "/rest/v1/macro_versions?macro_id=eq.$macroId&version=eq.$version&select=yaml,yaml_sha256,facts,min_app_version,changelog"
        } else null
}

class RestMarketServer(private val client: MarketClient) : MarketBrowser, SyncServer, PublishServer {
    override fun myMacros(): List<MyMacro> {
        val rows = client.postForArray("/rest/v1/rpc/my_macros", JSONObject())
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            try {
                MyMacro(
                    row.getString("id"), row.getString("slug"), row.getString("status"),
                    row.textOrNull("published_version"), row.textOrNull("pending_version"), row.textOrNull("block_reason"), row.textOrNull("forked_from"),
                )
            } catch (_: JSONException) {
                null
            }
        }
    }

    override fun publish(request: PublishRequest): PublishResult {
        val body = JSONObject().put("slug", request.slug).put("version", request.version).put("yaml", request.yaml)
            .put("title", request.title).put("summary", request.summary).put("changelog", request.changelog)
        request.forkedFrom?.let { body.put("forked_from", it) }
        val answer = client.post("/functions/v1/publish", body)
        return try {
            PublishResult(answer.getString("version"), answer.getString("review"), answer.getString("status"), answer.getBoolean("published"))
        } catch (_: JSONException) {
            throw MarketException(MarketException.BAD_RESPONSE)
        }
    }

    override fun report(macroId: String, reason: String) {
        client.post("/functions/v1/report", JSONObject().put("macro_id", macroId).put("reason", reason))
    }

    private fun JSONObject.textOrNull(key: String): String? = if (isNull(key)) null else getString(key).takeIf { it.isNotEmpty() }

    override fun list(search: String, isFullBuild: Boolean, offset: Int): List<MarketListing> =
        listings(client.get(MarketQueries.list(search, isFullBuild, offset)))

    override fun macro(id: String): MarketListing? =
        listings(client.get(MarketQueries.macro(id) ?: throw MarketException(MarketException.BAD_RESPONSE))).firstOrNull()

    override fun version(macroId: String, version: String): ServerVersion? {
        val path = MarketQueries.version(macroId, version) ?: throw MarketException(MarketException.BAD_RESPONSE)
        val row = parseArray(client.get(path)).optJSONObject(0) ?: return null
        return try {
            ServerVersion(row.getString("yaml"), row.getString("yaml_sha256"), row.getJSONObject("facts"), row.getInt("min_app_version"), row.optString("changelog"))
        } catch (_: JSONException) {
            throw MarketException(MarketException.BAD_RESPONSE)
        }
    }

    override fun userId(): String = client.userId()

    override fun install(macroId: String, version: String, deviceHash: String): String = reinstall(macroId, version, deviceHash, null).installId

    override fun reinstall(macroId: String, version: String, deviceHash: String, previousInstallId: String?): InstallAnswer {
        val body = JSONObject().put("macro_id", macroId).put("version", version).put("device_hash", deviceHash)
        previousInstallId?.let { body.put("previous_install_id", it) }
        val answer = client.post("/functions/v1/install", body)
        val installId = answer.optString("install_id").takeIf { it.isNotEmpty() } ?: throw MarketException(MarketException.BAD_RESPONSE)
        fun text(key: String) = answer.optString(key).takeIf { it.isNotEmpty() && !answer.isNull(key) }
        return InstallAnswer(installId, answer.optBoolean("adopted", false), text("macro_status"), text("published_version"), text("block_reason"))
    }

    override fun heartbeat(items: List<HeartbeatItem>): List<HeartbeatAnswer> {
        val body = JSONObject().put(
            "installs",
            JSONArray(items.map { JSONObject().put("install_id", it.installId).put("enabled", it.enabled).put("runs", it.runs).put("removed", it.removed) }),
        )
        val results = try {
            client.post("/functions/v1/heartbeat", body).getJSONArray("results")
        } catch (_: JSONException) {
            throw MarketException(MarketException.BAD_RESPONSE)
        }
        return (0 until results.length()).mapNotNull { index ->
            val row = results.optJSONObject(index) ?: return@mapNotNull null
            val installId = row.optString("install_id")
            if (installId.isEmpty()) return@mapNotNull null
            HeartbeatAnswer(
                installId, row.optString("result"),
                row.optString("macro_status").takeIf { it.isNotEmpty() && !row.isNull("macro_status") },
                row.optString("published_version").takeIf { it.isNotEmpty() && !row.isNull("published_version") },
                row.optString("block_reason").takeIf { it.isNotEmpty() && !row.isNull("block_reason") },
            )
        }
    }

    private fun parseArray(text: String): JSONArray = parseJsonArray(text)

    private fun listings(text: String): List<MarketListing> {
        val rows = parseArray(text)
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            try {
                val version = row.getString("published_version")
                val versions = row.optJSONArray("macro_versions") ?: JSONArray()
                val facts = (0 until versions.length()).mapNotNull { versions.optJSONObject(it) }
                    .firstOrNull { it.optString("version") == version }?.optJSONObject("facts")
                MarketListing(
                    row.getString("id"), row.getString("slug"), row.getString("title"), row.optString("summary"), version,
                    row.optString("variant", "any"), row.optInt("retained_installs", 0), facts,
                )
            } catch (_: JSONException) {
                // A row the app cannot read (no public version yet) is left out of the list.
                null
            }
        }
    }
}
