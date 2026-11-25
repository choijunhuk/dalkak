package app.dalkak.engine.spi

import app.dalkak.engine.model.MacroDoc
import java.time.Instant

fun interface ActionHandler {
    /** Values are resolved and may contain secrets. Keep them out of platform logs. */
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
