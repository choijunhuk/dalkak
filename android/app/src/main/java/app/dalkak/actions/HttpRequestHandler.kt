package app.dalkak.actions

import app.dalkak.engine.spi.ActionFailure
import app.dalkak.engine.spi.ActionHandler
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.Charset
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val MAX_RESPONSE_BYTES = 64 * 1024
private const val DEFAULT_TIMEOUT_MS = 30_000L

internal fun httpBodyText(value: Any?): String = when (value) {
    is Map<*, *> -> JSONObject(value).toString()
    is List<*> -> JSONArray(value).toString()
    null -> ""
    else -> value.toString()
}

/** Network failures return fixed messages because exception text can contain credentials or request data. */
class HttpRequestHandler(
    private val invalidUrlMessage: String,
    private val requestFailedMessage: String,
    private val methodBodyUnsupportedMessage: String,
    private val connectionFailedMessage: String = requestFailedMessage,
    private val timeoutMessage: String = "HTTP request timed out",
) : ActionHandler {
    override suspend fun execute(typeId: String, parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        val url = try {
            URL(parameters.getValue("url") as String).also {
                require(it.protocol.lowercase() in setOf("http", "https") && it.toURI().rawUserInfo == null)
            }
        } catch (_: Exception) {
            throw ActionFailure(invalidUrlMessage)
        }
        val method = (parameters["method"] as? String ?: "GET").uppercase()
        if (method in setOf("GET", "HEAD") && parameters.containsKey("body")) {
            throw ActionFailure(methodBodyUnsupportedMessage)
        }

        val timeoutMs = ((parameters["timeout"] as? Number)?.toLong() ?: DEFAULT_TIMEOUT_MS)
            .coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val connection = try {
            (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
        } catch (_: Exception) {
            throw ActionFailure(requestFailedMessage)
        }

        var worker: Job? = null
        return try {
            suspendCancellableCoroutine { continuation ->
                worker = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
                    val workerContext = currentCoroutineContext()
                    try {
                        val response = runInterruptible {
                            request(connection, method, parameters) {
                                continuation.isActive && workerContext.isActive && !Thread.currentThread().isInterrupted
                            }
                        }
                        if (continuation.isActive) continuation.resume(response)
                    } catch (failure: Exception) {
                        val message = when (failure) {
                            is SocketTimeoutException -> timeoutMessage
                            is ConnectException -> connectionFailedMessage
                            else -> requestFailedMessage
                        }
                        if (continuation.isActive) continuation.resumeWithException(ActionFailure(message))
                    } finally {
                        connection.disconnect()
                    }
                }
                continuation.invokeOnCancellation {
                    worker?.cancel()
                    connection.disconnect()
                }
                worker?.start()
            }
        } finally {
            connection.disconnect()
            withContext(NonCancellable) { worker?.join() }
        }
    }

    private fun request(
        connection: HttpURLConnection,
        method: String,
        parameters: Map<String, Any?>,
        isActive: () -> Boolean,
    ): Map<String, Any?> {
        connection.requestMethod = method
        val headers = parameters["headers"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        headers.forEach { (name, value) -> connection.setRequestProperty(name as String, value.toString()) }

        val requestBody = if (parameters.containsKey("body")) {
            val value = parameters["body"]
            if (value is Map<*, *> || value is List<*>) {
                if (headers.keys.none { it.toString().equals("Content-Type", ignoreCase = true) }) {
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            httpBodyText(value)
        } else null
        if (requestBody != null) connection.doOutput = true
        if (!isActive()) throw CancellationException("HTTP request cancelled")
        connection.connect()
        if (requestBody != null) {
            if (!isActive()) throw CancellationException("HTTP request cancelled")
            connection.outputStream.use { it.write(requestBody.toByteArray(Charsets.UTF_8)) }
        }

        if (!isActive()) throw CancellationException("HTTP request cancelled")
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        val (body, truncated) = stream?.use { input ->
            // Parameter names are case-insensitive (RFC 9110 section 8.3.1): "Charset=" is valid.
            val declaredCharset = connection.contentType?.split(';')?.drop(1)
                ?.map { it.trim() }
                ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
                ?.substringAfter('=')?.trim()?.trim('"').orEmpty()
            val charset = runCatching { Charset.forName(declaredCharset) }.getOrDefault(Charsets.UTF_8)
            input.reader(charset).use { reader ->
                val decoded = StringBuilder()
                var size = 0
                var cut = false
                while (true) {
                    val first = reader.read()
                    if (first < 0) break
                    val character = if (Character.isHighSurrogate(first.toChar())) {
                        val second = reader.read()
                        if (second < 0) first.toChar().toString() else "${first.toChar()}${second.toChar()}"
                    } else first.toChar().toString()
                    val bytes = character.toByteArray(Charsets.UTF_8).size
                    if (size + bytes > MAX_RESPONSE_BYTES) {
                        cut = true
                        break
                    }
                    decoded.append(character)
                    size += bytes
                }
                decoded.toString() to cut
            }
        } ?: ("" to false)
        val responseHeaders = connection.headerFields
            .filterKeys { it != null }
            .mapKeys { (name, _) -> name!! }
            .mapValues { (_, values) -> values.orEmpty() }
        return buildMap {
            put("status", status)
            put("body", body)
            put("headers", responseHeaders)
            if (truncated) put("truncated", true)
        }
    }
}
