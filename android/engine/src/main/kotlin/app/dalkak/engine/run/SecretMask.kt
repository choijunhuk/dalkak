package app.dalkak.engine.run

import java.util.BitSet
import java.util.Collections
import java.util.IdentityHashMap

internal object UnknownValue

internal class SecretMask {
    private val secrets = mutableSetOf<String>()
    private val collections = mutableSetOf<Any>()

    fun add(value: Any?) = collect(value, IdentityHashMap(), 0)

    private fun collect(value: Any?, active: IdentityHashMap<Any, Boolean>, depth: Int) {
        if (value == null || depth > 64 || active.put(value, true) != null) return
        when (value) {
            is Map<*, *> -> {
                if (collections.add(value)) {
                    secrets.add(value.toString())
                    value.forEach { (key, item) ->
                        collect(key, active, depth + 1)
                        collect(item, active, depth + 1)
                    }
                }
            }
            is List<*> -> {
                if (collections.add(value)) {
                    secrets.add(value.toString())
                    value.forEach { collect(it, active, depth + 1) }
                }
            }
            is String, is Number, is Boolean -> secrets.add(value.toString())
        }
        active.remove(value)
    }

    fun text(value: String): String {
        if (value.isEmpty()) return if (value in secrets) "***" else value
        if (secrets.isEmpty()) return value
        val covered = BitSet()
        for (secret in secrets) {
            if (secret.isEmpty()) continue
            var start = value.indexOf(secret)
            while (start >= 0) {
                covered.set(start, start + secret.length)
                start = value.indexOf(secret, start + 1)
            }
        }
        if (covered.isEmpty) return value
        return buildString {
            var end = 0
            var start = covered.nextSetBit(0)
            while (start >= 0) {
                append(value, end, start)
                append("***")
                end = covered.nextClearBit(start)
                start = covered.nextSetBit(end)
            }
            append(value, end, value.length)
        }
    }

    fun containsCollection(value: Any): Boolean = (value is Map<*, *> || value is List<*>) && value in collections

    fun fields(values: Map<String, Any?>): Map<String, Any?> = copyFields(values, this)
}

internal fun snapshotFields(values: Map<String, Any?>): Map<String, Any?> = copyFields(values, null)

internal fun snapshotValue(value: Any?): Any? = copyValue(value, IdentityHashMap(), 0, null)

private fun copyFields(values: Map<String, Any?>, mask: SecretMask?): Map<String, Any?> =
    copyMap(values, IdentityHashMap(), 0, mask)

private fun copyMap(
    values: Map<*, *>,
    active: IdentityHashMap<Any, Boolean>,
    depth: Int,
    mask: SecretMask?,
): Map<String, Any?> = Collections.unmodifiableMap(values.entries.associate { (key, value) ->
    val name = key as? String ?: "<unsupported key>"
    (mask?.text(name) ?: name) to copyValue(value, active, depth + 1, mask)
})

private fun copyValue(
    value: Any?,
    active: IdentityHashMap<Any, Boolean>,
    depth: Int,
    mask: SecretMask?,
): Any? {
    fun render(string: String) = mask?.text(string) ?: string
    if (value == null) return null
    if (depth > 64 || active.put(value, true) != null) return render("<unavailable>")
    val copied = if (mask?.containsCollection(value) == true) "***" else when (value) {
        is String -> render(value)
        is Byte, is Short, is Int, is Long, is Float, is Double, is Boolean, is java.math.BigDecimal,
        is java.math.BigInteger -> value.toString().let { original ->
            render(original).let { transformed -> if (transformed == original) value else transformed }
        }
        is Map<*, *> -> copyMap(value, active, depth, mask)
        is List<*> -> Collections.unmodifiableList(value.map { copyValue(it, active, depth + 1, mask) })
        UnknownValue -> if (mask == null) UnknownValue else render("<unresolved>")
        else -> render("<unsupported value>")
    }
    active.remove(value)
    return copied
}
