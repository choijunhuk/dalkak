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

/**
 * Hides raw secrets, JSON-escaped and Base64 forms, and percent encodings (up to three
 * decoding passes). It also checks these forms wrapped once in percent or JSON escaping.
 * Secrets under four Unicode code points are masked only on a whole recorded value match.
 * A known span is replaced in place. A decoded-only match without a known span hides
 * the whole value.
 *
 * Hashing, encryption, hex, compression and encodings of larger strings that contain
 * a secret (for example, Basic auth's Base64 of "user:" plus the token) are outside
 * this coverage. Action handlers must never return or throw those forms. Handlers
 * that send credentials must keep request headers out of their output.
 */
internal class SecretMask {
    private val secrets = mutableSetOf<String>()
    private val wholeValues = mutableSetOf<String>()
    private val substrings = mutableMapOf<String, Pattern>()
    private val wholePercentValues = mutableSetOf<String>()
    private val percentSubstrings = mutableMapOf<String, Pattern>()
    private val wholeFoldedBase64 = mutableSetOf<String>()
    private val foldedBase64 = mutableMapOf<String, Pattern>()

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
        fun addPercentForms(form: String) {
            val formEncoded = URLEncoder.encode(form, Charsets.UTF_8.name())
            val percentEncoded = formEncoded.replace("+", "%20")
            val urlEncoded = percentEncoded.replace("*", "%2A").replace("%7E", "~")
            for (encoded in listOf(formEncoded, percentEncoded, urlEncoded)) {
                addForm(encoded, percent = '%' in encoded)
            }
        }
        addForm(value)
        addPercentForms(value)
        val bytes = value.toByteArray()
        for (encoder in listOf(Base64.getEncoder(), Base64.getUrlEncoder())) {
            val encoded = encoder.encodeToString(bytes)
            for (form in listOf(encoded, encoded.trimEnd('='))) {
                addForm(form)
                addPercentForms(form)
                val folded = form.asciiLowercase()
                if (short) wholeFoldedBase64.add(folded)
                else foldedBase64.getOrPut(folded) { Pattern(folded) }
            }
        }
    }

    fun text(value: String): String {
        val covered = BitSet()
        if (value.isNotEmpty() && secrets.isNotEmpty()) {
            val original = Decoded(value)
            coverKnownForms(covered, original)
            val json = coverJsonForms(covered, original)
            if (json !== original) coverNestedJsonForms(covered, original, json)
            if (hasPercentSecret(original, covered) ||
                json !== original && hasPercentSecret(json, covered)) return REDACTED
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

    private fun coverKnownForms(covered: BitSet, input: Decoded) {
        if (input.value in wholeValues) covered.set(input.start(0), input.end(input.value.length))
        coverMatches(covered, input.value, substrings.values, input)
        coverKnownPercentForms(covered, input)
    }

    private fun coverKnownPercentForms(covered: BitSet, input: Decoded) {
        if ('%' in input.value && (wholePercentValues.isNotEmpty() || percentSubstrings.isNotEmpty())) {
            val normalized = percentEscape.replace(input.value) { it.value.uppercase() }
            if (normalized in wholePercentValues) covered.set(input.start(0), input.end(normalized.length))
            coverMatches(covered, normalized, percentSubstrings.values, input)
        }
    }

    private fun coverJsonForms(covered: BitSet, source: Decoded): Decoded {
        if ('\\' !in source.value) return source
        val decoded = decode(source, ::jsonEscape)
        if (decoded !== source) coverKnownForms(covered, decoded)
        if ("\\\\" in source.value && substrings.isNotEmpty()) {
            val starts = JsonStarts(source.value)
            starts.cover(covered, source, substrings.values)
            starts.cover(covered, source, percentSubstrings.values)
        }
        return decoded
    }

    private fun coverNestedJsonForms(covered: BitSet, original: Decoded, json: Decoded) {
        if ('\\' !in json.value) return
        val nested = BitSet()
        coverJsonForms(nested, json)
        var start = nested.nextSetBit(0)
        while (start >= 0) {
            val end = nested.nextClearBit(start)
            // When both layers match, a leading backslash may be literal context.
            if (original.value[start] != '\\' || original.value.getOrNull(start + 1) != '\\' ||
                covered.nextClearBit(start + 1) < end) covered.set(start, end)
            start = nested.nextSetBit(end)
        }
    }

    private fun hasPercentSecret(source: Decoded, covered: BitSet): Boolean {
        var input = source
        repeat(3) {
            if ('+' in input.value) {
                val form = decode(input) { value, index ->
                    if (value[index] == '+') Escape(' '.code, 1) else percentEscapeAt(value, index)
                }
                coverKnownPercentForms(covered, form)
                if (hasUncoveredForms(form, covered)) return true
            }
            if ('%' !in input.value) return false
            val decoded = decode(input, ::percentEscapeAt)
            if (decoded === input) return false
            coverKnownPercentForms(covered, decoded)
            if (hasUncoveredForms(decoded, covered)) return true
            input = decoded
        }
        return false
    }

    private fun hasUncoveredForms(input: Decoded, covered: BitSet): Boolean {
        val matches = BitSet()
        coverKnownForms(matches, input)
        coverJsonForms(matches, input)
        matches.andNot(covered)
        if (!matches.isEmpty) return true

        // Some query-string echoes fold Base64 letters along with the percent escapes.
        val folded = input.value.asciiLowercase()
        if (folded in wholeFoldedBase64 && input.end(folded.length) - input.start(0) > folded.length &&
            covered.nextClearBit(input.start(0)) < input.end(folded.length)) return true
        return foldedBase64.values.any { pattern ->
            var nextClear = -1
            pattern.find(folded) { start, end ->
                val sourceStart = input.start(start)
                val sourceEnd = input.end(end)
                if (nextClear < sourceStart) nextClear = covered.nextClearBit(sourceStart)
                sourceEnd - sourceStart > end - start && nextClear < sourceEnd
            }
        }
    }

    private fun coverMatches(
        covered: BitSet,
        value: String,
        patterns: Collection<Pattern>,
        decoded: Decoded,
    ) {
        for (pattern in patterns) {
            var lastEnd = 0
            pattern.find(value) { start, end ->
                val sourceStart = decoded.start(start)
                val sourceEnd = decoded.end(end)
                // Overlapping matches only add the portion beyond the previous match.
                if (sourceEnd > lastEnd) covered.set(maxOf(sourceStart, lastEnd), sourceEnd)
                lastEnd = sourceEnd
                false
            }
        }
    }

    private companion object {
        val percentEscape = Regex("%[0-9A-Fa-f]{2}")
    }
}

private fun String.asciiLowercase(): String = buildString(length) {
    for (char in this@asciiLowercase) append(if (char in 'A'..'Z') char.lowercaseChar() else char)
}

/** KMP keeps near-matches and overlapping matches linear even for long secrets. */
private class Pattern(private val value: String) {
    val length: Int get() = value.length
    val reversed by lazy(LazyThreadSafetyMode.NONE) {
        Pattern(CharArray(length) { value[value.lastIndex - it] }.concatToString())
    }
    private val fallback = IntArray(value.length).also { lengths ->
        var matched = 0
        for (index in 1 until value.length) {
            while (matched > 0 && value[index] != value[matched]) matched = lengths[matched - 1]
            if (value[index] == value[matched]) matched++
            lengths[index] = matched
        }
    }

    val afterMatch: Int get() = fallback.last()

    fun advance(matched: Int, char: Char, cache: MutableMap<Long, Int>? = null): Int {
        var prefix = matched
        var next: Int? = null
        while (prefix > 0 && char != value[prefix]) {
            next = cache?.get(transitionKey(prefix, char))
            if (next != null) break
            prefix = fallback[prefix - 1]
        }
        val result = next ?: if (char == value[prefix]) prefix + 1 else prefix
        if (cache != null) {
            var skipped = matched
            while (skipped > prefix) {
                cache[transitionKey(skipped, char)] = result
                skipped = fallback[skipped - 1]
            }
        }
        return result
    }

    private fun transitionKey(prefix: Int, char: Char): Long = (prefix.toLong() shl 16) or char.code.toLong()

    fun find(text: String, onMatch: (start: Int, end: Int) -> Boolean): Boolean {
        var matched = 0
        for (index in text.indices) {
            matched = advance(matched, text[index])
            if (matched == length) {
                if (onMatch(index + 1 - matched, index + 1)) return true
                matched = afterMatch
            }
        }
        return false
    }
}

/** Decoding from each source offset forms a tree whose edges point toward the end. */
private class JsonStarts(value: String) {
    private val children = IntArray(value.length + 1) { -1 }
    private val siblings = IntArray(value.length)
    private val units = CharArray(value.length)

    init {
        for (start in value.indices) {
            val escape = jsonEscape(value, start)
            val end = start + (escape?.width ?: 1)
            units[start] = escape?.codePoint?.toChar() ?: value[start]
            siblings[start] = children[end]
            children[end] = start
        }
    }

    fun cover(covered: BitSet, source: Decoded, patterns: Collection<Pattern>) {
        if (patterns.isEmpty()) return
        val path = IntArray(children.size)
        val prefixes = IntArray(children.size)
        val ends = IntArray(units.size)
        path[0] = units.size
        for (forward in patterns) {
            val pattern = forward.reversed
            // Remember KMP fallback transitions shared by different branches of the tree.
            val cache = HashMap<Long, Int>()
            var depth = 0
            var node = children[path[0]]
            while (node >= 0 || depth > 0) {
                if (node < 0) {
                    node = siblings[path[depth--]]
                    continue
                }
                val prefix = pattern.advance(prefixes[depth], units[node], cache)
                path[++depth] = node
                if (prefix == pattern.length) {
                    ends[node] = maxOf(ends[node], path[depth - prefix])
                    prefixes[depth] = pattern.afterMatch
                } else {
                    prefixes[depth] = prefix
                }
                node = children[node]
            }
        }
        var lastEnd = 0
        for (start in ends.indices) {
            val end = ends[start]
            if (end <= lastEnd) continue
            covered.set(source.start(maxOf(start, lastEnd)), source.end(end))
            lastEnd = end
        }
    }
}

private data class Escape(val codePoint: Int, val width: Int)

private class Decoded(
    val value: String,
    private val sourceOffsets: IntArray? = null,
    private val source: Decoded? = null,
) {
    fun start(index: Int): Int = source?.start(checkNotNull(sourceOffsets)[index]) ?: index
    fun end(index: Int): Int {
        val offsets = sourceOffsets ?: return index
        // A supplementary character has two UTF-16 units with the same source start.
        val end = if (offsets[index] == offsets[index - 1]) offsets[index + 1] else offsets[index]
        return checkNotNull(source).end(end)
    }
}

private inline fun decode(source: Decoded, escapeAt: (String, Int) -> Escape?): Decoded {
    val value = source.value
    val offsets = IntArray(value.length + 1)
    val decoded = StringBuilder(value.length)
    var index = 0
    var changed = false
    while (index < value.length) {
        val escape = escapeAt(value, index)
        offsets[decoded.length] = index
        if (escape == null) {
            decoded.append(value[index++])
        } else {
            changed = true
            if (Character.isSupplementaryCodePoint(escape.codePoint)) offsets[decoded.length + 1] = index
            decoded.appendCodePoint(escape.codePoint)
            index += escape.width
        }
    }
    offsets[decoded.length] = value.length
    return if (changed) Decoded(decoded.toString(), offsets, source) else source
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
