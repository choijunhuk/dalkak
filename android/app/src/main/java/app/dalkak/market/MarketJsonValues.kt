package app.dalkak.market

import org.json.JSONArray
import org.json.JSONObject

/** An org.json value as plain Kotlin values: maps, lists, strings, numbers, booleans, null. */
internal fun jsonToKotlin(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> null
    is JSONObject -> value.keys().asSequence().associateWith { jsonToKotlin(value.get(it)) }
    is JSONArray -> (0 until value.length()).map { jsonToKotlin(value.get(it)) }
    else -> value
}

/**
 * Equal in meaning: objects by key and value whatever the key order (the server's jsonb keeps its own order), lists by
 * position (the facts' lists are sorted by rule), numbers by value. A key only one side has makes them different.
 */
internal fun sameMeaning(a: Any?, b: Any?): Boolean = when {
    a is Map<*, *> && b is Map<*, *> -> a.keys == b.keys && a.keys.all { sameMeaning(a[it], b[it]) }
    a is List<*> && b is List<*> -> a.size == b.size && a.indices.all { sameMeaning(a[it], b[it]) }
    a is Number && b is Number -> a.toDouble() == b.toDouble()
    else -> a == b
}
