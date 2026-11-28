package app.dalkak.actions

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

interface VibratorPort {
    fun available(): Boolean

    /** Starts one vibration of [millis]; a later [cancel] stops it. */
    fun start(millis: Long)
    fun cancel()
}

/** The longest one `vibrate` step buzzes. A longer `for` is cut to this and the output says so (`capped`). */
const val MAX_VIBRATE_MILLIS = 10_000L
const val DEFAULT_VIBRATE_MILLIS = 500L

private val DURATION = Regex("([0-9]+)(ms|s|m|h)")

/** A duration text (`500ms`, `2s`) in milliseconds; null when it is not one (the engine's own parser is not visible to the app). */
internal fun vibrateMillis(text: String): Long? = DURATION.matchEntire(text)?.let {
    // Anything past a billion is far over the limit already; the cut keeps the product below Long.MAX_VALUE.
    val amount = (it.groupValues[1].toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(1_000_000_000L)
    when (it.groupValues[2]) {
        "ms" -> amount
        "s" -> amount * 1_000L
        "m" -> amount * 60_000L
        else -> amount * 3_600_000L
    }
}

/** `vibrate`: buzzes for `for` (default 500 ms, at most [MAX_VIBRATE_MILLIS]) and ends when the buzz does. A cancelled step stops the motor. */
class VibrateActions(private val text: FailureText, private val vibrator: VibratorPort) {
    suspend fun vibrate(parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        // The validator checks a written duration; one filled in from a template or a variable is only known now.
        val asked = if (parameters["for"] == null) DEFAULT_VIBRATE_MILLIS
        else (parameters["for"] as? String)?.let(::vibrateMillis) ?: text.fail(Failure.VIBRATE_DURATION_INVALID)
        val millis = asked.coerceIn(0L, MAX_VIBRATE_MILLIS)
        if (!vibrator.available()) text.fail(Failure.VIBRATE_NONE)
        if (millis > 0L) {
            vibrator.start(millis)
            try {
                delay(millis)
            } finally {
                vibrator.cancel()
            }
        }
        return mapOf("duration_ms" to millis, "capped" to (asked > MAX_VIBRATE_MILLIS))
    }
}
