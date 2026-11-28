package app.dalkak.actions

import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.StepStatus
import app.dalkak.engine.spi.ActionFailure
import app.dalkak.engine.spi.QueueParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The run has an `sms.send` step that ended without a known result (the fixed "unknown" text [unknownText], the engine's
 * step time limit, or a cancel in the middle): the message may have gone out, so running it again may send it twice.
 */
fun RunRecord.mayHaveSentText(unknownText: String): Boolean = steps.any { step ->
    step.typeId == "sms.send" && (
        step.status == StepStatus.CANCELLED ||
            (step.status == StepStatus.FAILED && (step.errorMessage == unknownText || step.errorMessage?.startsWith("Step timed out after") == true))
        )
}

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

/** At most this many messages for each macro in this long a time (see the DEVLOG for the reason). */
const val SMS_LIMIT_COUNT = 5
const val SMS_LIMIT_WINDOW_MILLIS = 10 * 60_000L

/**
 * Send times of each macro. The app builds a new [SmsActions] for every run, so the count must live outside it:
 * [PROCESS] is the one the app uses. It is in memory only: a new process starts the count again (the limit guards a
 * send loop, not a quota).
 */
class SmsSendLimiter(private val clockMillis: () -> Long = System::currentTimeMillis) {
    private val sentAt = HashMap<String, ArrayDeque<Long>>()

    /** Records one message for [macro] and returns true, or returns false when the window already holds [SMS_LIMIT_COUNT]. */
    fun admit(macro: String): Boolean = synchronized(sentAt) {
        val now = clockMillis()
        val times = sentAt.getOrPut(macro) { ArrayDeque() }
        while (times.isNotEmpty() && now - times.first() >= SMS_LIMIT_WINDOW_MILLIS) times.removeFirst()
        if (times.size >= SMS_LIMIT_COUNT) return@synchronized false
        times.addLast(now)
        true
    }

    companion object {
        val PROCESS = SmsSendLimiter()
    }
}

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
class SmsActions(
    private val text: FailureText,
    private val port: SmsPort,
    internal val limiter: SmsSendLimiter = SmsSendLimiter.PROCESS,
) {
    /** Counts one message for [macro] and fails when it is the one after [SMS_LIMIT_COUNT] in [SMS_LIMIT_WINDOW_MILLIS]. */
    private fun countOrFail(macro: String) {
        if (!limiter.admit(macro)) text.fail(Failure.SMS_RATE_LIMITED)
    }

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
        countOrFail(parameters[QueueParams.MACRO_ID] as? String ?: "")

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
        val (failed, sentParts) = synchronized(results) { results.firstOrNull { it != SmsPartResult.SENT } to results.count { it == SmsPartResult.SENT } }
        // Some parts left and others did not: the receiver may have a message that stops in the middle.
        if (failed != null && sentParts > 0) throw ActionFailure(text.counted(Failure.SMS_PARTIAL, sentParts, parts.size))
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
