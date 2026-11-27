package app.dalkak.actions

import app.dalkak.engine.spi.ActionFailure
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.engine.spi.QueueParams
import app.dalkak.outbox.Connectivity
import app.dalkak.outbox.NetworkFailure
import app.dalkak.outbox.Outbox
import app.dalkak.outbox.QueueRefused
import app.dalkak.outbox.QueuedRequest
import app.dalkak.outbox.Transport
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
    /** Where a request goes when its step says `retry.when_offline: queue` and the device is offline. Without them such a step just fails. */
    private val outbox: Outbox? = null,
    private val connectivity: Connectivity? = null,
    private val queueTooLargeMessage: String = "request too large for the queue",
    private val queueFullMessage: String = "queue is full",
    private val queueFailedMessage: String = "could not queue the request",
) : ActionHandler {
    /**
     * A step with `when_offline: queue` (the executor says so in [QueueParams]) goes to the queue when the device is
     * offline as the attempt starts, or when macro has requests waiting already (so they stay in order). After a
     * connection failure it goes there on the attempt that uses up the retries, if the device is offline just then.
     */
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
        val queueing = parameters[QueueParams.WHEN_OFFLINE] == QueueParams.QUEUE && outbox != null && connectivity != null
        val macroId = parameters[QueueParams.MACRO_ID] as? String
        if (queueing && (connectivity!!.isOffline() || (macroId != null && outbox!!.hasPending(macroId)))) {
            return enqueue(url.toString(), method, parameters, timeoutMs.toLong())
        }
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
            try {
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
                        if (continuation.isActive) continuation.resumeWithException(NetworkFailure(message))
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
            } catch (failure: NetworkFailure) {
                if (queueing && parameters[QueueParams.LAST_ATTEMPT] == true && connectivity!!.isOffline()) {
                    enqueue(url.toString(), method, parameters, timeoutMs.toLong())
                } else {
                    throw failure
                }
            }
        } finally {
            connection.disconnect()
            withContext(NonCancellable) { worker?.join() }
        }
    }

    private fun enqueue(url: String, method: String, parameters: Map<String, Any?>, timeoutMs: Long): Map<String, Any?> {
        val headers = (parameters["headers"] as? Map<*, *>).orEmpty().entries.associate { (name, value) -> name.toString() to value.toString() }
        val value = parameters["body"]
        val body = if (parameters.containsKey("body")) httpBodyText(value) else null
        val withType = if ((value is Map<*, *> || value is List<*>) && headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
            headers + ("Content-Type" to "application/json; charset=utf-8")
        } else headers
        val request = QueuedRequest(
            macroId = parameters[QueueParams.MACRO_ID] as? String ?: throw ActionFailure(queueFailedMessage),
            runId = parameters[QueueParams.RUN_ID] as? String ?: throw ActionFailure(queueFailedMessage),
            stepPath = parameters[QueueParams.STEP_PATH] as? String ?: throw ActionFailure(queueFailedMessage),
            method = method, url = url, headers = withType, body = body, timeoutMillis = timeoutMs,
        )
        val id = try {
            outbox!!.enqueue(request)
        } catch (refused: QueueRefused) {
            throw ActionFailure(
                when (refused.reason) {
                    QueueRefused.Reason.TOO_LARGE -> queueTooLargeMessage
                    QueueRefused.Reason.FULL -> queueFullMessage
                    QueueRefused.Reason.STORAGE -> queueFailedMessage
                },
            )
        }
        return mapOf("queued" to true, "delivery" to id)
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

/** Sends queued requests with the same code a live `http.request` uses. Only the status of the answer is kept. */
class HandlerTransport(private val handler: HttpRequestHandler) : Transport {
    override suspend fun send(item: app.dalkak.outbox.OutboxItem): Int {
        val answer = handler.execute("http.request", buildMap {
            put("method", item.method)
            put("url", item.url)
            put("headers", item.headers)
            item.body?.let { put("body", it) }
            put("timeout", item.timeoutMillis)
        })
        return (answer["status"] as Number).toInt()
    }
}
