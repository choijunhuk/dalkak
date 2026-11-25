package app.dalkak.engine.run

import java.net.URLEncoder
import java.util.Base64
import java.util.BitSet
import java.util.Collections
import java.util.IdentityHashMap

internal object UnknownValue

/**
 * Masks nonempty string secrets and their JSON, URL and Base64 encodings in recorded string values.
 * For secrets shorter than four characters, the raw or encoded form must equal the entire value.
 */
internal class SecretMask {
    private val secrets = mutableSetOf<String>()
    private val wholeValues = mutableSetOf<String>()
    private val substrings = mutableSetOf<String>()
    private val wholePercentValues = mutableSetOf<String>()
    private val percentSubstrings = mutableSetOf<String>()

    fun add(value: Any?) {
        if (value !is String || value.isEmpty() || !secrets.add(value)) return
        val short = isShort(value)
        val forms = if (short) wholeValues else substrings
        val percentForms = if (short) wholePercentValues else percentSubstrings
        forms += value
        val formEncoded = URLEncoder.encode(value, Charsets.UTF_8)
        val percentEncoded = formEncoded.replace("+", "%20")
        val urlEncoded = percentEncoded.replace("*", "%2A").replace("%7E", "~")
        for (encoded in listOf(formEncoded, percentEncoded, urlEncoded)) {
            if ('%' in encoded) percentForms += encoded else forms += encoded
        }
        val bytes = value.toByteArray()
        for (encoder in listOf(Base64.getEncoder(), Base64.getUrlEncoder())) {
            val encoded = encoder.encodeToString(bytes)
            forms += encoded
            forms += encoded.trimEnd('=')
        }
    }

    fun text(value: String): String {
        if (value in wholeValues) return "***"
        if (value.isEmpty() || secrets.isEmpty()) return value
        val covered = BitSet()
        coverMatches(covered, value, substrings)
        if ('%' in value && (wholePercentValues.isNotEmpty() || percentSubstrings.isNotEmpty())) {
            val normalized = percentEscape.replace(value) { it.value.uppercase() }
            if (normalized in wholePercentValues) return "***"
            coverMatches(covered, normalized, percentSubstrings)
        }
        if ('\\' in value) {
            for (secret in secrets) {
                if (isShort(secret)) {
                    if (jsonMatchEnd(value, 0, secret) == value.length) return "***"
                    continue
                }
                for (start in 0..value.length - secret.length) {
                    if (value[start] != secret[0] && value[start] != '\\') continue
                    val end = jsonMatchEnd(value, start, secret)
                    if (end >= 0) covered.set(start, end)
                }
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

    fun fields(values: Map<String, Any?>): Map<String, Any?> = copyFields(values, this)

    private fun coverMatches(covered: BitSet, value: String, forms: Set<String>) {
        for (form in forms) {
            var start = value.indexOf(form)
            while (start >= 0) {
                covered.set(start, start + form.length)
                start = value.indexOf(form, start + 1)
            }
        }
    }

    /** Match escapes in place so the original span can be redacted regardless of escape spelling. */
    private fun jsonMatchEnd(value: String, start: Int, secret: String): Int {
        var cursor = start
        var escaped = false
        for (expected in secret) {
            val char = value.getOrNull(cursor++) ?: return -1
            if (char != '\\') {
                if (char != expected || char == '"' || char < ' ') return -1
                continue
            }
            escaped = true
            val decoded = when (val code = value.getOrNull(cursor++)) {
                '"', '\\', '/' -> code
                'b' -> '\b'
                'f' -> '\u000c'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    var unit = 0
                    repeat(4) {
                        val digit = value.getOrNull(cursor++)?.digitToIntOrNull(16) ?: return -1
                        unit = 16 * unit + digit
                    }
                    unit.toChar()
                }
                else -> return -1
            }
            if (decoded != expected) return -1
        }
        return if (escaped) cursor else -1
    }

    private fun isShort(value: String) = value.codePointCount(0, value.length) < 4

    private companion object {
        val percentEscape = Regex("%[0-9A-Fa-f]{2}")
    }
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
    name to copyValue(value, active, depth + 1, mask)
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
    val copied = when (value) {
        is String -> render(value)
        is Byte, is Short, is Int, is Long, is Float, is Double, is Boolean, is java.math.BigDecimal,
        is java.math.BigInteger -> value
        is Map<*, *> -> copyMap(value, active, depth, mask)
        is List<*> -> Collections.unmodifiableList(value.map { copyValue(it, active, depth + 1, mask) })
        UnknownValue -> if (mask == null) UnknownValue else render("<unresolved>")
        else -> render("<unsupported value>")
    }
    active.remove(value)
    return copied
}
