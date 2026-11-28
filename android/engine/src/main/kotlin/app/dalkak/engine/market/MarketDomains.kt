package app.dalkak.engine.market

import java.net.IDN
import java.util.Locale

/**
 * The one rule that turns a URL into the host shown as "where this macro sends data" (market design section 4,
 * rule 6). The server implements the same rule and its tests read the golden corpus, so change both together.
 * The app's HTTP handler runs a request only when this returns a host, so what is shown is what is reached.
 *
 * Deliberately strict: anything a lenient parser could read two ways returns null instead of a guess.
 * - scheme (case-insensitive) must be `http` or `https`, followed by `//`
 * - no whitespace, control characters or backslashes anywhere
 * - the authority ends at the first `/`, `?` or `#`; at most one `@` (everything before it is user info and is dropped)
 * - port is digits only and is dropped
 * - IPv6 literal: lowercase RFC 5952 form in brackets (longest run of zero groups as `::`, no leading zeros);
 *   no zone id, no dotted tail, and IPv4-mapped (`::ffff:0:0/96`) is null
 * - host is lowercased, one trailing dot is dropped, IDN labels become punycode (`java.net.IDN`, available since API 9);
 *   a host with a character that IDNA2003 and UTS46 read differently (`ß`, `ς`, zero-width joiners) or that is
 *   an ideographic full stop (`。`, U+FF0E, U+FF61) is null
 * - every label of the result is `[a-z0-9_-]+` and the host has no empty label
 * - when the last label is all digits or starts with `0x`, the host must be dotted-decimal IPv4: four labels, each 0 to
 *   255 with no leading zero. `2130706433`, `0x7f.0.0.1`, `127.1` and `0177.0.0.1` are null
 */
object MarketDomains {
    private val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://")
    private val label = Regex("[a-z0-9_-]+")
    private val hexGroup = Regex("[0-9a-f]{1,4}")
    private val octet = Regex("0|[1-9][0-9]{0,2}")
    private val ambiguousChars = setOf('ß', 'ς', '‌', '‍', '。', '．', '｡')

    fun normalize(url: String): String? {
        if (url.any { it <= ' ' || it == '\u007f' || it == '\\' }) return null
        val head = scheme.find(url) ?: return null
        if (head.groupValues[1].lowercase(Locale.ROOT) !in setOf("http", "https")) return null
        val rest = url.substring(head.value.length)
        val authority = rest.substring(0, rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it })
        if (authority.count { it == '@' } > 1) return null
        val hostPort = authority.substringAfter('@')
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) return null
            val after = hostPort.substring(close + 1)
            if (after.isNotEmpty() && !after.startsWith(":")) return null
            if (!after.removePrefix(":").all(::isAsciiDigit)) return null
            val groups = ipv6Groups(hostPort.substring(1, close).lowercase(Locale.ROOT)) ?: return null
            return "[" + ipv6Text(groups) + "]"
        }
        val colon = hostPort.lastIndexOf(':')
        val host = if (colon < 0) hostPort else hostPort.substring(0, colon)
        val port = if (colon < 0) "" else hostPort.substring(colon + 1)
        if (!port.all(::isAsciiDigit)) return null
        val lower = host.lowercase(Locale.ROOT).removeSuffix(".")
        if (lower.any { it in ambiguousChars }) return null
        val ascii = try {
            IDN.toASCII(lower)
        } catch (_: IllegalArgumentException) {
            return null
        }.lowercase(Locale.ROOT)
        val labels = ascii.split('.')
        if (ascii.isEmpty() || !labels.all { label.matches(it) }) return null
        val last = labels.last()
        if ((last.all(::isAsciiDigit) || last.startsWith("0x")) && !(labels.size == 4 && labels.all { octet.matches(it) && it.toInt() <= 255 })) return null
        return ascii
    }

    /**
     * True for a host [normalize] returned that is on the installer's own machine or network: `localhost`, `*.local`,
     * IPv4 `0/8`, `127/8`, `10/8`, `172.16/12`, `192.168/16`, `169.254/16`, IPv6 `::`, `::1`, `fc00::/7`, `fe80::/10`.
     */
    fun isPrivate(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".local")) return true
        if (host.startsWith("[")) {
            val groups = ipv6Groups(host.removeSurrounding("[", "]")) ?: return false
            return groups.dropLast(1).all { it == 0 } && groups.last() <= 1 || groups[0] and 0xfe00 == 0xfc00 || groups[0] and 0xffc0 == 0xfe80
        }
        val parts = host.split('.')
        if (parts.size != 4 || !parts.all { octet.matches(it) }) return false
        val (a, b) = parts[0].toInt() to parts[1].toInt()
        return a == 0 || a == 127 || a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
    }

    /** Eight 16-bit groups of [text] (lowercase, no brackets), or null when it is not plain IPv6 text or is IPv4-mapped. */
    private fun ipv6Groups(text: String): List<Int>? {
        if (text.isEmpty() || text.any { it !in "0123456789abcdef:" }) return null
        val halves = text.split("::")
        if (halves.size > 2) return null
        fun groups(part: String): List<Int>? =
            if (part.isEmpty()) emptyList() else part.split(':').map { if (hexGroup.matches(it)) it.toInt(16) else return null }
        val head = groups(halves[0]) ?: return null
        val all = if (halves.size == 1) {
            head
        } else {
            val tail = groups(halves[1]) ?: return null
            if (head.size + tail.size > 7) return null
            head + List(8 - head.size - tail.size) { 0 } + tail
        }
        if (all.size != 8) return null
        return if (all.take(5).all { it == 0 } && all[5] == 0xffff) null else all
    }

    private fun ipv6Text(groups: List<Int>): String {
        var start = -1
        var length = 0
        var index = 0
        while (index < 8) {
            if (groups[index] != 0) {
                index++
                continue
            }
            var end = index
            while (end < 8 && groups[end] == 0) end++
            if (end - index > length) {
                start = index
                length = end - index
            }
            index = end
        }
        fun hex(from: Int, to: Int) = groups.subList(from, to).joinToString(":") { it.toString(16) }
        return if (length < 2) hex(0, 8) else hex(0, start) + "::" + hex(start + length, 8)
    }

    private fun isAsciiDigit(c: Char) = c in '0'..'9'
}
