package app.dalkak.actions

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** What the system reported for one part of a sent message. */
enum class SmsPartResult { SENT, RADIO_OFF, NO_SERVICE, REFUSED, FAILED }

/** The platform side of `sms.send` (only the `full` build has one: [SmsPlatform]). */
interface SmsPort {
    fun permissionGranted(): Boolean

    /** Splits [text] the way the radio will send it (one part for a short message). */
    fun split(text: String): List<String>

    /**
     * Hands [parts] to the radio. [onResult] is called once for each part, on any thread, with the part's index.
     * Throws [SecurityException] when the permission is missing and [IllegalStateException] when the device cannot send.
     * Closing the returned handle stops listening for results.
     */
    fun send(to: String, parts: List<String>, onResult: (Int, SmsPartResult) -> Unit): AutoCloseable
}

/** A sanity limit on one step's message (the radio's own limit is carrier-specific): 10 parts, about 1500 plain or 670 non-Latin characters. */
const val MAX_SMS_PARTS = 10
const val SMS_DEFAULT_WAIT_MILLIS = 30_000L

// The step's timeout covers the whole step; the handler answers just before it so the fixed "unknown" text is the one the user sees.
private const val SMS_TIMEOUT_MARGIN_MILLIS = 200L

private val SMS_SEPARATORS = Regex("[ \\-().]")
private val SMS_NUMBER = Regex("\\+?[0-9]{3,15}")

/** Digits with an optional leading `+`, after spaces, hyphens, dots and parentheses are dropped; null when it is not a number. */
fun normalizeSmsNumber(raw: String): String? = SMS_SEPARATORS.replace(raw.trim(), "").takeIf { SMS_NUMBER.matches(it) }

/**
 * `sms.send`. The step ends when the system has reported the result of every part (or the wait is over), never
 * when the message is only handed over. Neither the number nor the text is in an output or an error: both may be
 * secrets or personal data. A step never repeats (the engine does not retry [app.dalkak.engine.registry.NO_RETRY_ACTIONS]).
 */
class SmsActions(private val text: FailureText, private val port: SmsPort) {
    suspend fun send(parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        val number = normalizeSmsNumber(parameters.getValue("to") as String) ?: text.fail(Failure.SMS_NUMBER_INVALID)
        val body = parameters.getValue("text") as String
        if (body.isEmpty()) text.fail(Failure.SMS_TEXT_EMPTY)
        if (!port.permissionGranted()) text.fail(Failure.SMS_NO_PERMISSION)
        val parts = try {
            port.split(body)
        } catch (_: RuntimeException) {
            text.fail(Failure.SMS_FAILED)
        }
        if (parts.isEmpty() || parts.size > MAX_SMS_PARTS) text.fail(Failure.SMS_TOO_LONG)

        val results = arrayOfNulls<SmsPartResult>(parts.size)
        val finished = CompletableDeferred<Unit>()
        val handle = try {
            port.send(number, parts) { index, result ->
                synchronized(results) {
                    if (index in results.indices) results[index] = result
                    if (results.all { it != null }) finished.complete(Unit)
                }
            }
        } catch (_: SecurityException) {
            text.fail(Failure.SMS_NO_PERMISSION)
        } catch (_: RuntimeException) {
            text.fail(Failure.SMS_FAILED)
        }
        handle.use {
            val wait = (parameters["timeout"] as? Number)?.toLong()
                ?.let { (it - SMS_TIMEOUT_MARGIN_MILLIS).coerceAtLeast(1L) } ?: SMS_DEFAULT_WAIT_MILLIS
            withTimeoutOrNull(wait) { finished.await() }
            if (!finished.isCompleted) text.fail(Failure.SMS_UNKNOWN)
        }
        val failed = synchronized(results) { results.firstOrNull { it != SmsPartResult.SENT } }
        when (failed) {
            null, SmsPartResult.SENT -> Unit
            SmsPartResult.RADIO_OFF -> text.fail(Failure.SMS_RADIO_OFF)
            SmsPartResult.NO_SERVICE -> text.fail(Failure.SMS_NO_SERVICE)
            SmsPartResult.REFUSED -> text.fail(Failure.SMS_REFUSED)
            SmsPartResult.FAILED -> text.fail(Failure.SMS_FAILED)
        }
        return mapOf("sent" to true, "parts" to parts.size)
    }
}
