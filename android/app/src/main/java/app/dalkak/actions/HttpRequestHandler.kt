package app.dalkak.actions

import app.dalkak.engine.spi.ActionFailure
import app.dalkak.engine.spi.ActionHandler
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val MAX_RESPONSE_BYTES = 64 * 1024

/** Network failures return fixed messages because exception text can contain credentials or request data. */
class HttpRequestHandler(
    private val invalidUrlMessage: String,
    private val requestFailedMessage: String,
    private val methodBodyUnsupportedMessage: String,
    private val connectionFailedMessage: String = requestFailedMessage,
) : ActionHandler {
    override suspend fun execute(typeId: String, parameters: Map<String, Any?>): Map<String, Any?> {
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

        val connection = try {
            (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 30_000
                readTimeout = 30_000
            }
        } catch (_: Exception) {
            throw ActionFailure(requestFailedMessage)
        }

        return suspendCancellableCoroutine { continuation ->
            val worker = CoroutineScope(Dispatchers.IO).launch {
                try {
                    val response = request(connection, method, parameters)
                    if (continuation.isActive) continuation.resume(response)
                } catch (failure: Exception) {
                    val message = if (failure is ConnectException) connectionFailedMessage else requestFailedMessage
                    if (continuation.isActive) continuation.resumeWithException(ActionFailure(message))
                } finally {
                    connection.disconnect()
                }
            }
            continuation.invokeOnCancellation {
                connection.disconnect()
                worker.cancel()
            }
        }
    }

    private fun request(connection: HttpURLConnection, method: String, parameters: Map<String, Any?>): Map<String, Any?> {
        connection.requestMethod = method
        val headers = parameters["headers"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        headers.forEach { (name, value) -> connection.setRequestProperty(name as String, value.toString()) }

        val requestBody = if (parameters.containsKey("body")) {
            when (val value = parameters["body"]) {
                is Map<*, *> -> {
                    if (headers.keys.none { it.toString().equals("Content-Type", ignoreCase = true) }) {
                        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    }
                    JSONObject(value).toString()
                }
                null -> ""
                else -> value.toString()
            }
        } else null
        if (requestBody != null) {
            connection.doOutput = true
            connection.outputStream.use { it.write(requestBody.toByteArray(Charsets.UTF_8)) }
        }

        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        val body = stream?.use { input ->
            val bytes = ByteArray(MAX_RESPONSE_BYTES)
            var count = 0
            while (count < bytes.size) {
                val read = input.read(bytes, count, bytes.size - count)
                if (read < 0) break
                count += read
            }
            String(bytes, 0, count, Charsets.UTF_8)
        } ?: ""
        val redactions = buildList {
            headers.forEach { (name, value) ->
                name.toString().takeIf { it.isNotEmpty() }?.let(::add)
                val text = value.toString()
                if (text.isNotEmpty()) add(text)
                if (name.toString().equals("Authorization", ignoreCase = true)) {
                    text.substringAfter(' ', "").takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
            requestBody?.takeIf { it.isNotEmpty() }?.let(::add)
            addBodyValues(parameters["body"])
        }.distinct().sortedByDescending(String::length)
        fun scrub(text: String): String = redactions.fold(text) { safe, secret -> safe.replace(secret, "***") }
        val responseHeaders = connection.headerFields
            .filterKeys { name -> name != null && headers.keys.none { it.toString().equals(name, ignoreCase = true) } }
            .mapKeys { (name, _) -> scrub(name!!) }
            .mapValues { (_, values) -> values.orEmpty().map(::scrub) }
        return mapOf("status" to status, "body" to scrub(body), "headers" to responseHeaders)
    }

    private fun MutableList<String>.addBodyValues(value: Any?) {
        when (value) {
            is Map<*, *> -> {
                value.keys.mapNotNull { it?.toString()?.takeIf(String::isNotEmpty) }.forEach(::add)
                value.values.forEach { addBodyValues(it) }
            }
            is List<*> -> value.forEach { addBodyValues(it) }
            null -> Unit
            else -> value.toString().takeIf { it.length >= 4 }?.let(::add)
        }
    }
}
