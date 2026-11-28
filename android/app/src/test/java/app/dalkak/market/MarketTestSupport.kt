package app.dalkak.market

import app.dalkak.engine.market.MarketFacts
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import java.io.IOException
import org.json.JSONObject

/** A transport that answers from a script and records what was asked. */
class FakeTransport(private val answer: (MarketRequest) -> MarketResponse) : MarketTransport {
    val requests = mutableListOf<MarketRequest>()

    override fun send(request: MarketRequest): MarketResponse {
        requests += request
        return answer(request)
    }

    fun paths() = requests.map { it.method + " " + it.url.removePrefix(BASE) }

    companion object {
        const val BASE = "http://market.test"
    }
}

fun tokens(access: String, refresh: String, expiresAt: Long) =
    MarketResponse(200, JSONObject().put("access_token", access).put("refresh_token", refresh).put("expires_at", expiresAt).put("user", JSONObject().put("id", "u1")).toString())

const val MINIMAL = """dalkak: 1
id: minimal
name: 최소
version: 1.0.0
when:
  - manual: {}
do:
  - log: {message: hello}
"""

/** What `server/` stores for [MINIMAL] (hand written in the engine's golden file 01, keys in the server's own order). */
const val MINIMAL_FACTS_SERVER_ORDER = """{"usesWebhook": false, "usesCall": false, "dynamicUrls": [], "domains": [], "variant": "any", "typeIds": ["log", "manual"], "risk": "low", "permissions": []}"""

fun serverVersion(yaml: String, facts: String, minApp: Int = 1, sha: String = sha256Hex(yaml)) =
    ServerVersion(yaml, sha, JSONObject(facts), minApp)

fun factsOf(yaml: String): String {
    val document = (MacroParser().parse(yaml) as ParseResult.Success).document
    return JSONObject(MarketFacts.derive(document).toJsonValue()).toString()
}

fun listing(id: String = "11111111-1111-1111-1111-111111111111", slug: String = "minimal", version: String = "1.0.0") =
    MarketListing(id, slug, "최소", "", version, "any", 0, null)

class FakeSyncServer : SyncServer {
    var heartbeatAnswer: (List<HeartbeatItem>) -> List<HeartbeatAnswer> = { items -> items.map { HeartbeatAnswer(it.installId, "ok", "published", "1.0.0", null) } }
    var installAnswer: () -> String = { "install-1" }
    val heartbeats = mutableListOf<List<HeartbeatItem>>()
    val installs = mutableListOf<Triple<String, String, String>>()
    var user = "u1"

    override fun userId(): String = user

    override fun heartbeat(items: List<HeartbeatItem>): List<HeartbeatAnswer> {
        heartbeats += items
        return heartbeatAnswer(items)
    }

    override fun install(macroId: String, version: String, deviceHash: String): String {
        installs += Triple(macroId, version, deviceHash)
        return installAnswer()
    }

    /** The `previous_install_id` of every registration that went through [reinstall]. */
    val previous = mutableListOf<String?>()

    /** When set, answers a registration that carries a previous install id (the server moved it, or not). */
    var reinstallAnswer: ((String?) -> InstallAnswer?)? = null

    override fun reinstall(macroId: String, version: String, deviceHash: String, previousInstallId: String?): InstallAnswer {
        previous += previousInstallId
        val answer = reinstallAnswer?.invoke(previousInstallId)
        if (answer == null) return InstallAnswer(install(macroId, version, deviceHash))
        installs += Triple(macroId, version, deviceHash)
        return answer
    }
}

class FakeHost : MarketHost {
    val enabled = mutableMapOf<String, Boolean>()
    var disk: Set<String>? = null
    var runs: (String, Long, Long) -> Int = { _, _, _ -> 0 }
    val disabled = mutableListOf<String>()
    val saved = mutableMapOf<String, String>()
    val deleted = mutableListOf<String>()
    val dropped = mutableListOf<String>()
    var disableWorks = true
    var taken: Set<String>? = emptySet()
    var saveWorks = true

    override fun macroIdsOnDisk(): Set<String>? = disk ?: enabled.keys
    override fun isEnabled(macroId: String) = enabled[macroId] == true
    override fun nameOf(macroId: String) = "이름-$macroId"
    override suspend fun disable(macroId: String): Boolean {
        disabled += macroId
        if (!disableWorks) return false
        enabled[macroId] = false
        return true
    }
    override fun dropQueued(macroId: String) {
        dropped += macroId
    }
    override fun runsBetween(macroId: String, fromMs: Long, toMs: Long) = runs(macroId, fromMs, toMs)
    override suspend fun takenIds() = taken
    override suspend fun saveNew(localId: String, yaml: String): Boolean {
        if (saveWorks) saved[localId] = yaml
        return saveWorks
    }
    override suspend fun delete(localId: String) {
        deleted += localId
    }

    /** The files as the update flow sees them: [yamlOf] reads them and [replace] writes one only while it still has the expected text. */
    val files = mutableMapOf<String, String>()
    var replaceWorks = true

    /** Runs once, at the first [replace] (something that happens between the file and the link being written). */
    var onReplace: (() -> Unit)? = null
    val replaced = mutableListOf<String>()
    override suspend fun yamlOf(localId: String): String? = files[localId]
    override suspend fun replace(localId: String, expected: String, yaml: String): Boolean {
        replaced += localId
        onReplace?.also { onReplace = null }?.invoke()
        if (!replaceWorks || files[localId] != expected) return false
        files[localId] = yaml
        return true
    }
}

/** A market browser that answers from what the test sets. */
class FakeBrowser : MarketBrowser {
    var listing: MarketListing? = null
    var version: ServerVersion? = null
    override fun list(search: String, isFullBuild: Boolean, offset: Int): List<MarketListing> = emptyList()
    override fun macro(id: String): MarketListing? = listing
    override fun version(macroId: String, version: String): ServerVersion? = this.version
}

class FakePublishServer : PublishServer {
    var mine: List<MyMacro> = emptyList()
    var publishAnswer: (PublishRequest) -> PublishResult = { PublishResult(it.version, "auto", "published", true) }
    var reportFailure: MarketException? = null
    var calls = 0
    val published = mutableListOf<PublishRequest>()
    val reports = mutableListOf<Pair<String, String>>()

    override fun myMacros(): List<MyMacro> {
        calls++
        return mine
    }

    override fun publish(request: PublishRequest): PublishResult {
        calls++
        published += request
        return publishAnswer(request)
    }

    override fun report(macroId: String, reason: String) {
        calls++
        reportFailure?.let { throw it }
        reports += macroId to reason
    }
}

class RecordingNotifier : MarketNotifier {
    val events = mutableListOf<String>()
    override fun blocked(macroId: String, name: String, reason: String?) { events += "blocked:$macroId:$reason" }
    override fun notFound(macroId: String, name: String) { events += "not_found:$macroId" }
    override fun staleDisabled(macroId: String, name: String) { events += "stale:$macroId" }
}

fun failingTransport() = MarketTransport { throw IOException("down") }
