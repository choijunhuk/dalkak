package app.dalkak.market

import org.json.JSONArray
import org.json.JSONObject

private const val MAX_JSON_DEPTH = 64

/**
 * Counted before parsing: the parser (and the code that walks its result) recurses once per level. org.json is lenient:
 * it also reads '...' strings and skips /* */, // and # comments, any of which could hide a `"` from this count. The
 * server only sends strict JSON, so those characters outside a "..." string are refused instead of being understood.
 */
private fun checkDepth(text: String) {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in text) {
        when {
            escaped -> escaped = false
            inString -> if (c == '\\') escaped = true else if (c == '"') inString = false
            c == '"' -> inString = true
            c == '\'' || c == '/' || c == '#' -> throw MarketException(MarketException.BAD_RESPONSE)
            c == '{' || c == '[' -> if (++depth > MAX_JSON_DEPTH) throw MarketException(MarketException.BAD_RESPONSE)
            c == '}' || c == ']' -> if (--depth < 0) throw MarketException(MarketException.BAD_RESPONSE)
        }
    }
}

/** Parses a server answer. Anything but a JSON object of at most 64 levels is [MarketException.BAD_RESPONSE]. */
internal fun parseJsonObject(text: String): JSONObject = parseJson(text) { JSONObject(it) }

internal fun parseJsonArray(text: String): JSONArray = parseJson(text) { JSONArray(it) }

private fun <T> parseJson(text: String, parse: (String) -> T): T {
    checkDepth(text)
    return try {
        parse(text)
    } catch (_: org.json.JSONException) {
        throw MarketException(MarketException.BAD_RESPONSE)
    } catch (_: StackOverflowError) {
        throw MarketException(MarketException.BAD_RESPONSE)
    }
}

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
