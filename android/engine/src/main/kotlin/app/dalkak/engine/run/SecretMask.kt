package app.dalkak.engine.run

import java.math.BigDecimal
import java.net.URLEncoder
import java.util.Base64
import java.util.BitSet
import java.util.Collections
import java.util.IdentityHashMap

internal object UnknownValue

private const val REDACTED = "***"
private const val MAX_RECORDED_CHARACTERS = 8_192
private const val MAX_RECORDED_ENTRIES = 200

/** Masks secrets and their common encodings before limiting the values shown in a run record. */
internal class SecretMask {
    private val secrets = mutableSetOf<String>()
    private val shortSecrets = mutableSetOf<String>()
    private val rawSubstrings = mutableListOf<Pattern>()
    private val wholeValues = mutableSetOf<String>()
    private val substrings = mutableMapOf<String, Pattern>()
    private val wholePercentValues = mutableSetOf<String>()
    private val percentSubstrings = mutableMapOf<String, Pattern>()

    fun add(value: Any?) {
        if (value !is String || value.isEmpty() || !secrets.add(value)) return
        val short = value.codePointCount(0, value.length) < 4
        fun addForm(form: String, percent: Boolean = false) {
            if (short) {
                (if (percent) wholePercentValues else wholeValues).add(form)
            } else {
                (if (percent) percentSubstrings else substrings).getOrPut(form) { Pattern(form) }
            }
        }
        addForm(value)
        if (short) shortSecrets += value else rawSubstrings += substrings.getValue(value)
        val formEncoded = URLEncoder.encode(value, Charsets.UTF_8)
        val percentEncoded = formEncoded.replace("+", "%20")
        val urlEncoded = percentEncoded.replace("*", "%2A").replace("%7E", "~")
        for (encoded in listOf(formEncoded, percentEncoded, urlEncoded)) {
            addForm(encoded, percent = '%' in encoded)
        }
        val bytes = value.toByteArray()
        for (encoder in listOf(Base64.getEncoder(), Base64.getUrlEncoder())) {
            val encoded = encoder.encodeToString(bytes)
            addForm(encoded)
            addForm(encoded.trimEnd('='))
        }
    }

    fun text(value: String): String {
        if (value in wholeValues) return REDACTED
        val covered = BitSet()
        if (value.isNotEmpty() && secrets.isNotEmpty()) {
            coverMatches(covered, value, substrings.values)
            if ('%' in value && (wholePercentValues.isNotEmpty() || percentSubstrings.isNotEmpty())) {
                val normalized = percentEscape.replace(value) { it.value.uppercase() }
                if (normalized in wholePercentValues) return REDACTED
                coverMatches(covered, normalized, percentSubstrings.values)
            }
            if ('\\' in value) {
                val decoded = decode(value, ::jsonEscape)
                if (decoded.value in shortSecrets) return REDACTED
                coverMatches(covered, decoded.value, rawSubstrings, decoded)
            }
            if ('%' in value && hasUncoveredSecret(decode(value, ::percentEscapeAt), covered)) return REDACTED
            if ('+' in value && hasUncoveredSecret(decode(value) { input, index ->
                if (input[index] == '+') Escape(' '.code, 1) else percentEscapeAt(input, index)
            }, covered)) return REDACTED
        }
        return render(value, covered)
    }

    fun scalar(value: Any): Any {
        if (secrets.isEmpty()) return value
        val spelling = value.toString()
        if (spelling in secrets) return REDACTED
        val decimal = when (value) {
            is Double -> value.isFinite()
            is Float -> value.isFinite()
            else -> false
        }
        return if (decimal && BigDecimal(spelling).stripTrailingZeros().toPlainString() in secrets) REDACTED else value
    }

    fun fields(values: Map<String, Any?>): Map<String, Any?> = copyFields(values, this)

    private fun coverMatches(
        covered: BitSet,
        value: String,
        patterns: Collection<Pattern>,
        decoded: Decoded? = null,
    ) {
        for (pattern in patterns) {
            var lastEnd = 0
            pattern.find(value) { start, end ->
                val sourceStart = decoded?.start(start) ?: start
                val sourceEnd = decoded?.end(end) ?: end
                // Overlapping matches only add the portion beyond the previous match.
                if (sourceEnd > lastEnd) covered.set(maxOf(sourceStart, lastEnd), sourceEnd)
                lastEnd = sourceEnd
                false
            }
        }
    }

    private fun hasUncoveredSecret(decoded: Decoded, covered: BitSet): Boolean =
        decoded.value in shortSecrets || rawSubstrings.any { pattern ->
            var nextClear = -1
            pattern.find(decoded.value) { start, end ->
                val sourceStart = decoded.start(start)
                if (nextClear < sourceStart) nextClear = covered.nextClearBit(sourceStart)
                nextClear < decoded.end(end)
            }
        }

    private companion object {
        val percentEscape = Regex("%[0-9A-Fa-f]{2}")
    }
}

/** KMP keeps near-matches and overlapping matches linear even for long secrets. */
private class Pattern(private val value: String) {
    private val fallback = IntArray(value.length).also { lengths ->
        var matched = 0
        for (index in 1 until value.length) {
            while (matched > 0 && value[index] != value[matched]) matched = lengths[matched - 1]
            if (value[index] == value[matched]) matched++
            lengths[index] = matched
        }
    }

    fun find(text: String, onMatch: (start: Int, end: Int) -> Boolean): Boolean {
        var matched = 0
        for (index in text.indices) {
            while (matched > 0 && text[index] != value[matched]) matched = fallback[matched - 1]
            if (text[index] == value[matched]) matched++
            if (matched == value.length) {
                if (onMatch(index + 1 - matched, index + 1)) return true
                matched = fallback[matched - 1]
            }
        }
        return false
    }
}

private data class Escape(val codePoint: Int, val width: Int)

private class Decoded(val value: String, private val sourceOffsets: IntArray) {
    fun start(index: Int): Int = sourceOffsets[index]
    fun end(index: Int): Int {
        // A supplementary character has two UTF-16 units with the same source start.
        return if (sourceOffsets[index] == sourceOffsets[index - 1]) sourceOffsets[index + 1] else sourceOffsets[index]
    }
}

private inline fun decode(value: String, escapeAt: (String, Int) -> Escape?): Decoded {
    val offsets = IntArray(value.length + 1)
    val decoded = StringBuilder(value.length)
    var index = 0
    while (index < value.length) {
        val escape = escapeAt(value, index)
        offsets[decoded.length] = index
        if (escape == null) {
            decoded.append(value[index++])
        } else {
            if (Character.isSupplementaryCodePoint(escape.codePoint)) offsets[decoded.length + 1] = index
            decoded.appendCodePoint(escape.codePoint)
            index += escape.width
        }
    }
    offsets[decoded.length] = value.length
    return Decoded(decoded.toString(), offsets)
}

private fun jsonEscape(value: String, index: Int): Escape? {
    if (value[index] != '\\') return null
    val char = when (val code = value.getOrNull(index + 1)) {
        '"', '\\', '/' -> code
        'b' -> '\b'
        'f' -> '\u000c'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> {
            var unit = 0
            for (offset in 2..5) {
                val digit = value.getOrNull(index + offset)?.digitToIntOrNull(16) ?: return null
                unit = 16 * unit + digit
            }
            return Escape(unit, 6)
        }
        else -> return null
    }
    return Escape(char.code, 2)
}

private fun percentEscapeAt(value: String, index: Int): Escape? {
    val first = escapedByte(value, index) ?: return null
    if (first < 0x80) return Escape(first, 3)
    val bytes = when (first) {
        in 0xc2..0xdf -> 2
        in 0xe0..0xef -> 3
        in 0xf0..0xf4 -> 4
        else -> return null
    }
    var codePoint = first and (0x7f shr bytes)
    for (offset in 1 until bytes) {
        val next = escapedByte(value, index + 3 * offset) ?: return null
        if (next !in 0x80..0xbf) return null
        codePoint = (codePoint shl 6) or (next and 0x3f)
    }
    if (codePoint in 0xd800..0xdfff || codePoint > 0x10ffff ||
        bytes == 3 && codePoint < 0x800 || bytes == 4 && codePoint < 0x10000) return null
    return Escape(codePoint, 3 * bytes)
}

private fun escapedByte(value: String, index: Int): Int? {
    if (value.getOrNull(index) != '%') return null
    val high = value.getOrNull(index + 1)?.takeIf { it <= 'f' }?.digitToIntOrNull(16) ?: return null
    val low = value.getOrNull(index + 2)?.takeIf { it <= 'f' }?.digitToIntOrNull(16) ?: return null
    return 16 * high + low
}

private fun render(value: String, covered: BitSet): String {
    if (covered.isEmpty && value.length <= MAX_RECORDED_CHARACTERS) return value
    return buildString {
        var remaining = MAX_RECORDED_CHARACTERS
        var dropped = 0L
        fun appendLiteral(start: Int, end: Int) {
            val count = value.codePointCount(start, end)
            val kept = minOf(count, remaining)
            if (kept > 0) {
                val limit = if (kept == count) end else value.offsetByCodePoints(start, kept)
                append(value, start, limit)
            }
            remaining -= kept
            dropped += count - kept
        }

        var end = 0
        var start = covered.nextSetBit(0)
        while (start >= 0) {
            appendLiteral(end, start)
            if (remaining > 0) {
                append(REDACTED)
                remaining = (remaining - REDACTED.length).coerceAtLeast(0)
            } else {
                dropped += REDACTED.length
            }
            end = covered.nextClearBit(start)
            start = covered.nextSetBit(end)
        }
        appendLiteral(end, value.length)
        if (dropped > 0) append("… [$dropped characters dropped]")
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
): Map<String, Any?> {
    val kept = if (mask == null) values.size else minOf(values.size, MAX_RECORDED_ENTRIES)
    val copied = LinkedHashMap<String, Any?>()
    val entries = values.entries.iterator()
    repeat(kept) {
        val (key, value) = entries.next()
        val name = key as? String ?: "<unsupported key>"
        val child = copyValue(value, active, depth + 1, mask)
        if (mask == null) copied[name] = child else copied.putDistinct(mask.text(name), child)
    }
    val dropped = values.size - kept
    if (dropped > 0) copied.putDistinct(droppedEntries(dropped), dropped)
    return Collections.unmodifiableMap(copied)
}

private fun MutableMap<String, Any?>.putDistinct(name: String, value: Any?) {
    var key = name
    var suffix = 2
    while (containsKey(key)) key = "$name#${suffix++}"
    put(key, value)
}

private fun droppedEntries(count: Int) = "… [$count entries dropped]"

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
        is java.math.BigInteger -> mask?.scalar(value) ?: value
        is Map<*, *> -> copyMap(value, active, depth, mask)
        is List<*> -> {
            val kept = if (mask == null) value.size else minOf(value.size, MAX_RECORDED_ENTRIES)
            val children = ArrayList<Any?>(kept)
            val items = value.iterator()
            repeat(kept) { children.add(copyValue(items.next(), active, depth + 1, mask)) }
            if (value.size > kept) children.add(droppedEntries(value.size - kept))
            Collections.unmodifiableList(children)
        }
        UnknownValue -> if (mask == null) UnknownValue else render("<unresolved>")
        else -> render("<unsupported value>")
    }
    active.remove(value)
    return copied
}
