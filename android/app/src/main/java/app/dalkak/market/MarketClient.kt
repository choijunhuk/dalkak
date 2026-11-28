package app.dalkak.market

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONException
import org.json.JSONObject

/** [code] is a fixed code (the server's `{"error": ...}` or one of this file's); the screens word it. It never holds a token or any request text. */
class MarketException(val code: String) : Exception(code) {
    companion object {
        const val NETWORK = "NETWORK"
        const val NOT_CONFIGURED = "NOT_CONFIGURED"
        const val BAD_RESPONSE = "BAD_RESPONSE"
        const val SIGNUP_FAILED = "SIGNUP_FAILED"
        const val UNAUTHENTICATED = "UNAUTHENTICATED"
        const val RATE_LIMITED = "RATE_LIMITED"
        const val UNKNOWN = "UNKNOWN"
    }
}

/** What the build was given in `local.properties` (`dalkak.marketUrl`, `dalkak.marketAnonKey`). Empty means the market is not connected. */
data class MarketConfig(val url: String, val anonKey: String) {
    val configured: Boolean = anonKey.isNotBlank() && (url.startsWith("http://") || url.startsWith("https://")) && url.length > 8
    val base: String = url.trim().trimEnd('/')
}

data class MarketRequest(val method: String, val url: String, val headers: Map<String, String>, val body: String? = null) {
    // Headers hold the tokens: they are never part of a message.
    override fun toString() = "MarketRequest($method)"
}

data class MarketResponse(val status: Int, val body: String)

/** The one seam the tests replace. Throws [IOException] when no answer came. */
fun interface MarketTransport {
    fun send(request: MarketRequest): MarketResponse
}

/** Plain `HttpURLConnection`, like the HTTP action. No redirects; the answer is read up to [MAX_BYTES]. */
class HttpMarketTransport(private val timeoutMillis: Int = 15_000) : MarketTransport {
    override fun send(request: MarketRequest): MarketResponse {
        val connection = URL(request.url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            connection.requestMethod = request.method
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (request.body != null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(request.body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val text = stream?.use { input ->
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    buffer.write(chunk, 0, read)
                    if (buffer.size() > MAX_BYTES) throw IOException("response too large")
                }
                buffer.toString(Charsets.UTF_8.name())
            } ?: ""
            return MarketResponse(status, text)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val MAX_BYTES = 2 * 1024 * 1024
    }
}

/**
 * Talks to Supabase over REST with an anonymous account (market design section 3). The session is kept in
 * `files/market/session.json`; a 401 refreshes it once and repeats the call. Tokens are never logged or put in an error.
 */
class MarketClient(
    private val config: MarketConfig,
    private val transport: MarketTransport,
    private val sessions: SessionStore,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private var cached: MarketSession? = null

    val configured: Boolean get() = config.configured

    /** GET of a path under the project (for example `/rest/v1/macros?...`). Returns the body. */
    fun get(path: String): String = call("GET", path, null).body

    /** POST of a JSON body to an Edge Function or RPC. Returns the JSON answer (an empty answer is `{}`). */
    fun post(path: String, body: JSONObject): JSONObject {
        val text = call("POST", path, body.toString()).body
        if (text.isBlank()) return JSONObject()
        return try {
            JSONObject(text)
        } catch (_: JSONException) {
            throw MarketException(MarketException.BAD_RESPONSE)
        }
    }

    private fun call(method: String, path: String, body: String?): MarketResponse {
        if (!config.configured) throw MarketException(MarketException.NOT_CONFIGURED)
        var used = session()
        var response = send(method, path, body, used.accessToken)
        if (response.status == 401) {
            used = refresh(used)
            response = send(method, path, body, used.accessToken)
        }
        if (response.status !in 200..299) throw MarketException(errorCode(response))
        return response
    }

    private fun send(method: String, path: String, body: String?, token: String?): MarketResponse {
        val headers = linkedMapOf("apikey" to config.anonKey, "Accept" to "application/json")
        if (token != null) headers["Authorization"] = "Bearer $token"
        if (body != null) headers["Content-Type"] = "application/json"
        return try {
            transport.send(MarketRequest(method, config.base + path, headers, body))
        } catch (_: IOException) {
            throw MarketException(MarketException.NETWORK)
        }
    }

    @Synchronized
    private fun session(): MarketSession {
        val current = cached ?: sessions.read() ?: return signUp()
        cached = current
        return if (current.expiresAtSeconds - nowSeconds() < EXPIRY_MARGIN_SECONDS) refresh(current) else current
    }

    @Synchronized
    private fun refresh(old: MarketSession): MarketSession {
        // Another caller may have renewed it while this one waited for the lock.
        cached?.let { if (it.accessToken != old.accessToken) return it }
        val response = send("POST", "/auth/v1/token?grant_type=refresh_token", JSONObject().put("refresh_token", old.refreshToken).toString(), null)
        return when {
            response.status in 200..299 -> readSession(response)
            // The refresh token is refused (the server forgot it): start again as a new anonymous account.
            response.status in 400..499 -> signUp()
            else -> throw MarketException(errorCode(response))
        }
    }

    private fun signUp(): MarketSession {
        val response = send("POST", "/auth/v1/signup", "{}", null)
        if (response.status !in 200..299) {
            throw MarketException(if (response.status == 429) MarketException.RATE_LIMITED else MarketException.SIGNUP_FAILED)
        }
        return readSession(response)
    }

    private fun readSession(response: MarketResponse): MarketSession {
        val session = try {
            val json = JSONObject(response.body)
            val expiresAt = if (json.has("expires_at")) json.getLong("expires_at") else nowSeconds() + json.getLong("expires_in")
            MarketSession(json.getString("access_token"), json.getString("refresh_token"), expiresAt, json.optJSONObject("user")?.optString("id").orEmpty())
        } catch (_: JSONException) {
            throw MarketException(MarketException.BAD_RESPONSE)
        }
        cached = session
        try {
            sessions.write(session)
        } catch (_: IOException) {
            // The session works for this process; the next start signs in again.
        }
        return session
    }

    internal fun errorCode(response: MarketResponse): String {
        val coded = try {
            JSONObject(response.body).optString("error")
        } catch (_: JSONException) {
            ""
        }
        if (CODE.matches(coded)) return coded
        return when (response.status) {
            401 -> MarketException.UNAUTHENTICATED
            429 -> MarketException.RATE_LIMITED
            403 -> "FORBIDDEN"
            404 -> "NOT_FOUND"
            in 500..599 -> "SERVER"
            else -> MarketException.UNKNOWN
        }
    }

    private companion object {
        const val EXPIRY_MARGIN_SECONDS = 60L
        val CODE = Regex("[A-Z][A-Z_]{1,39}")
    }
}
