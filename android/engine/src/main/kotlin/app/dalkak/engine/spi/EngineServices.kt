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

class ActionFailure(message: String) : RuntimeException(message)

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
