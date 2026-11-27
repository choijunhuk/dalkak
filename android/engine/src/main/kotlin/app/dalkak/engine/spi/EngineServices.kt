package app.dalkak.engine.spi

import app.dalkak.engine.model.MacroDoc
import java.time.Instant

fun interface ActionHandler {
    /**
     * Resolved parameters may contain secrets. Keep them out of platform logs. Never return a
     * transformed parameter or include it in an exception. The engine masks raw secrets and
     * only these encodings: JSON-escaped, URL percent-encoded (including form encoding with
     * '+' for space), and standard or URL-safe Base64 with or without padding.
     *
     * Handlers must suspend and cooperate with cancellation. Wrap blocking calls so they can
     * be interrupted, for example with kotlinx.coroutines.runInterruptible.
     */
    suspend fun execute(typeId: String, parameters: Map<String, Any?>): Map<String, Any?>
}

/**
 * Extra parameters the executor adds to an `http.request` whose step says `retry.when_offline: queue`; no other
 * request gets them. The engine never decides whether the device is offline: the handler does, and it may then hand
 * the request to its queue and return `{queued: true, delivery: "<id>"}` as a successful step.
 * [LAST_ATTEMPT] is true on the attempt after which the step's retries are used up, so a handler queues a failed
 * connection only then and not before the retries have had their turn. A handler that is offline when an attempt
 * starts may queue at once. [STEP_PATH] is the step's path in the run record.
 * [DELIVERY_ID] names the one delivery of this call of the step. The executor decides it before the first attempt and
 * passes the same value on every attempt (and every repeat after a timeout), so a handler can use it as the
 * `Idempotency-Key` of the online attempts and of the queued send alike, and queue the step only once.
 */
object QueueParams {
    const val WHEN_OFFLINE = "when_offline"
    const val LAST_ATTEMPT = "last_attempt"
    const val RUN_ID = "run_id"
    const val MACRO_ID = "macro_id"
    const val STEP_PATH = "step_path"
    const val DELIVERY_ID = "delivery_id"
    const val QUEUE = "queue"
}

open class ActionFailure(message: String) : RuntimeException(message)

fun interface ConditionProbe {
    suspend fun matches(typeId: String, parameters: Map<String, Any?>): Boolean
}

fun interface Clock {
    fun now(): Instant
    fun monotonicMillis(): Long = System.nanoTime() / 1_000_000

    companion object {
        val SYSTEM = Clock { Instant.now() }
    }
}

fun interface MacroLookup {
    suspend fun find(id: String): MacroDoc?
}
