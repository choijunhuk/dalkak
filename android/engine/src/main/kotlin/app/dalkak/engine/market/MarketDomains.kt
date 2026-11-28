package app.dalkak.engine.market

import java.net.IDN
import java.util.Locale

/**
 * The one rule that turns a URL into the host shown as "where this macro sends data" (market design section 4,
 * rule 6). The server implements the same rule and its tests read the golden corpus, so change both together.
 *
 * Deliberately strict: anything a lenient parser could read two ways returns null instead of a guess.
 * - scheme (case-insensitive) must be `http` or `https`, followed by `//`
 * - no whitespace, control characters or backslashes anywhere
 * - the authority ends at the first `/`, `?` or `#`; at most one `@` (everything before it is user info and is dropped)
 * - port is digits only and is dropped
 * - IPv6 literal keeps its brackets and is lowercased (`[::1]`); no zone id
 * - host is lowercased, one trailing dot is dropped, IDN labels become punycode (`java.net.IDN`, available since API 9)
 * - every label of the result is `[a-z0-9_-]+` and the host has no empty label
 */
object MarketDomains {
    private val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://")
    private val label = Regex("[a-z0-9_-]+")
    private val ipv6 = Regex("\\[[0-9a-f:.]+\\]")

    fun normalize(url: String): String? {
        if (url.any { it <= ' ' || it == '\u007f' || it == '\\' }) return null
        val head = scheme.find(url) ?: return null
        if (head.groupValues[1].lowercase(Locale.ROOT) !in setOf("http", "https")) return null
        val rest = url.substring(head.value.length)
        val authority = rest.substring(0, rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it })
        if (authority.count { it == '@' } > 1) return null
        val hostPort = authority.substringAfter('@')
        val host: String
        val port: String
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) return null
            host = hostPort.substring(0, close + 1).lowercase(Locale.ROOT)
            val after = hostPort.substring(close + 1)
            if (after.isNotEmpty() && !after.startsWith(":")) return null
            port = after.removePrefix(":")
            return if (ipv6.matches(host) && port.all(::isAsciiDigit)) host else null
        }
        val colon = hostPort.lastIndexOf(':')
        host = if (colon < 0) hostPort else hostPort.substring(0, colon)
        port = if (colon < 0) "" else hostPort.substring(colon + 1)
        if (!port.all(::isAsciiDigit)) return null
        val ascii = try {
            IDN.toASCII(host.lowercase(Locale.ROOT).removeSuffix("."))
        } catch (_: IllegalArgumentException) {
            return null
        }.lowercase(Locale.ROOT)
        val labels = ascii.split('.')
        return if (ascii.isNotEmpty() && labels.all { label.matches(it) }) ascii else null
    }

    private fun isAsciiDigit(c: Char) = c in '0'..'9'
}
