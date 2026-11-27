package app.dalkak.outbox

import org.json.JSONObject

/**
 * One request waiting to be sent when the device has a network again. Everything is resolved: the template values
 * are filled in, and the header `Idempotency-Key` is already there. [headers] can hold secrets (an authorization
 * token) exactly as the macro file does: the file is in the app's private storage, and its content is never shown,
 * logged, recorded or copied. Screens and notices get [OutboxItem.host] and [OutboxItem.method] only.
 *
 * [body] is null in what [OutboxStore.list] returns (a list reads the small head of each file only, so 500 requests of
 * 256 KiB do not fill the memory); [OutboxStore.load] gives the whole item, and only that is sent or written back.
 * [hasBody] tells a request without a body from a body that was not read.
 */
data class OutboxItem(
    val id: String,
    val macroId: String,
    val runId: String,
    val stepPath: String,
    val createdAtMillis: Long,
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
    val timeoutMillis: Long,
    val attempts: Int = 0,
    val nextAttemptAtMillis: Long,
    val lastResult: String? = null,
    /** Counts up with every request put in the queue: the order they were made in, whatever the clock does. */
    val seq: Long = 0,
    val hasBody: Boolean = body != null,
) {
    val host: String get() = hostOf(url)

    // The secrets in a header must not reach a log through a stray toString().
    override fun toString(): String = "OutboxItem($id, $macroId, attempts=$attempts)"
}

internal fun hostOf(url: String): String = try {
    java.net.URL(url).host.orEmpty()
} catch (_: Exception) {
    ""
}

enum class DeliveryState { DELIVERED, FAILED }

enum class FailReason { EXPIRED, REJECTED }

/**
 * How a queued request ended. It holds no header and no body, and no URL either (a query can carry a token):
 * the method and the host are all a screen needs.
 */
data class DeliveryResult(
    val id: String,
    val macroId: String,
    val runId: String,
    val stepPath: String,
    val method: String,
    val host: String,
    val state: DeliveryState,
    /** The HTTP status of the answer, for [DeliveryState.DELIVERED]. Any status counts as delivered. */
    val status: Int?,
    val reason: FailReason?,
    val attempts: Int,
    val createdAtMillis: Long,
    val finishedAtMillis: Long,
)

/** What a screen shows for one queued request of a run: waiting (still in the queue) or ended. */
sealed interface DeliveryView {
    val stepPath: String
    val method: String
    val host: String

    data class Waiting(
        override val stepPath: String, override val method: String, override val host: String,
        val attempts: Int, val nextAttemptAtMillis: Long,
    ) : DeliveryView

    data class Ended(val result: DeliveryResult) : DeliveryView {
        override val stepPath get() = result.stepPath
        override val method get() = result.method
        override val host get() = result.host
    }
}

internal object OutboxJson {
    /**
     * The file of a queued request: one line of JSON (everything but the body; a JSON text has no raw line break)
     * and then the body as it is. The head is read alone for a list; the file is still written whole and atomically.
     */
    fun encode(item: OutboxItem): String = encodeHead(item) + "\n" + (item.body ?: "")

    /** Head and body. [text] is a whole file. */
    fun decode(text: String): OutboxItem {
        val cut = text.indexOf('\n')
        require(cut >= 0) { "머리 줄이 없습니다." }
        val head = decodeHead(text.substring(0, cut))
        return if (head.hasBody) head.copy(body = text.substring(cut + 1)) else head
    }

    private fun encodeHead(item: OutboxItem): String = JSONObject().apply {
        put("id", item.id)
        put("macroId", item.macroId)
        put("runId", item.runId)
        put("stepPath", item.stepPath)
        put("createdAt", item.createdAtMillis)
        put("method", item.method)
        put("url", item.url)
        put("headers", JSONObject().also { headers -> item.headers.forEach { (name, value) -> headers.put(name, value) } })
        put("hasBody", item.hasBody)
        put("timeoutMillis", item.timeoutMillis)
        put("attempts", item.attempts)
        put("nextAttemptAt", item.nextAttemptAtMillis)
        put("lastResult", item.lastResult ?: JSONObject.NULL)
        put("seq", item.seq)
    }.toString()

    /** The first line of a file: an item without its body. */
    fun decodeHead(line: String): OutboxItem = JSONObject(line).let { json ->
        val headers = json.getJSONObject("headers")
        OutboxItem(
            id = json.getString("id"),
            macroId = json.getString("macroId"),
            runId = json.getString("runId"),
            stepPath = json.getString("stepPath"),
            createdAtMillis = json.getLong("createdAt"),
            method = json.getString("method"),
            url = json.getString("url"),
            headers = headers.keys().asSequence().associateWith { headers.getString(it) },
            body = null,
            timeoutMillis = json.getLong("timeoutMillis"),
            attempts = json.getInt("attempts"),
            nextAttemptAtMillis = json.getLong("nextAttemptAt"),
            lastResult = if (json.isNull("lastResult")) null else json.getString("lastResult"),
            seq = json.getLong("seq"),
            hasBody = json.getBoolean("hasBody"),
        )
    }

    fun encode(result: DeliveryResult): String = JSONObject().apply {
        put("id", result.id)
        put("macroId", result.macroId)
        put("runId", result.runId)
        put("stepPath", result.stepPath)
        put("method", result.method)
        put("host", result.host)
        put("state", result.state.name.lowercase())
        put("status", result.status ?: JSONObject.NULL)
        put("reason", result.reason?.name?.lowercase() ?: JSONObject.NULL)
        put("attempts", result.attempts)
        put("createdAt", result.createdAtMillis)
        put("finishedAt", result.finishedAtMillis)
    }.toString()

    fun decodeResult(text: String): DeliveryResult = JSONObject(text).let { json ->
        DeliveryResult(
            id = json.getString("id"),
            macroId = json.getString("macroId"),
            runId = json.getString("runId"),
            stepPath = json.getString("stepPath"),
            method = json.getString("method"),
            host = json.getString("host"),
            state = DeliveryState.valueOf(json.getString("state").uppercase()),
            status = if (json.isNull("status")) null else json.getInt("status"),
            reason = if (json.isNull("reason")) null else FailReason.valueOf(json.getString("reason").uppercase()),
            attempts = json.getInt("attempts"),
            createdAtMillis = json.getLong("createdAt"),
            finishedAtMillis = json.getLong("finishedAt"),
        )
    }
}
