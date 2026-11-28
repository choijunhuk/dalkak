package app.dalkak.engine.market

/** Writes maps, lists, strings, numbers, booleans and null as JSON (keys in insertion order, 2-space indent). No dependency needed for this much. */
internal object MarketJson {
    fun write(value: Any?): String = StringBuilder().also { append(it, value, 0) }.append('\n').toString()

    private fun append(out: StringBuilder, value: Any?, depth: Int) {
        when (value) {
            null -> out.append("null")
            is String -> string(out, value)
            is Boolean, is Long, is Int -> out.append(value.toString())
            is Double -> out.append(value.toString())
            is Map<*, *> -> block(out, '{', '}', value.entries.toList(), depth) { entry ->
                string(out, entry.key as String)
                out.append(": ")
                append(out, entry.value, depth + 1)
            }
            is List<*> -> block(out, '[', ']', value, depth) { append(out, it, depth + 1) }
            else -> throw IllegalArgumentException("Unsupported JSON value: ${value.javaClass.simpleName}")
        }
    }

    private fun <T> block(out: StringBuilder, open: Char, close: Char, items: List<T>, depth: Int, item: (T) -> Unit) {
        out.append(open)
        if (items.isNotEmpty()) {
            items.forEachIndexed { index, entry ->
                out.append(if (index == 0) "\n" else ",\n").append("  ".repeat(depth + 1))
                item(entry)
            }
            out.append('\n').append("  ".repeat(depth))
        }
        out.append(close)
    }

    private fun string(out: StringBuilder, text: String) {
        out.append('"')
        text.forEach { c ->
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c < ' ' -> out.append("\\u%04x".format(c.code))
                else -> out.append(c)
            }
        }
        out.append('"')
    }
}
