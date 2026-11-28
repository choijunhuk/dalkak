package app.dalkak.triggers

/** One PDU of a received message as the platform reports it. */
data class SmsPart(val from: String?, val text: String?, val timestampMillis: Long)

/**
 * A received text message. The sender and the text are personal data: they go into trigger values (clipped there)
 * and nowhere else, and they are never logged.
 */
data class SmsInfo(val from: String, val text: String, val receivedAtMillis: Long)

object SmsRules {
    /**
     * The parts of a long message arrive as several PDUs in one broadcast: they are joined, in order, into one text
     * per sender (a broadcast holds one message, so normally one result). The time is the first part's.
     */
    fun combine(parts: List<SmsPart>): List<SmsInfo> =
        parts.groupBy { it.from.orEmpty() }.map { (from, group) ->
            SmsInfo(from, group.joinToString("") { it.text.orEmpty() }, group.first().timestampMillis)
        }

    /**
     * `from` empty: every sender. With a letter in it (an alphanumeric sender id such as "KB"): the same text, not
     * regarding case. Otherwise only the digits are compared (the `+` is remembered apart): the same digits match, and
     * the one other thing that matches is a national number against its international form, so `010-1234-5678`
     * finds `+82 10 1234 5678`: one side starts with `0` (not `00`), the other with `+<country code>`, and the national
     * number without its `0` is what follows the country code (1 to 3 digits are tried). Both sides need
     * [MIN_CROSS_DIGITS] digits or more; a short number (a service code like 1588) must be the same digits exactly.
     * A number that only ends like the filter never matches.
     */
    fun matches(spec: TriggerSpec.SmsReceived, info: SmsInfo): Boolean {
        val filter = spec.from.trim()
        if (filter.isEmpty()) return true
        if (filter.any(Char::isLetter)) return filter.equals(info.from.trim(), ignoreCase = true)
        val wanted = filter.filter(Char::isDigit)
        val actual = info.from.filter(Char::isDigit)
        if (wanted.isEmpty() || actual.isEmpty()) return false
        if (wanted == actual) return true
        if (wanted.length < MIN_CROSS_DIGITS || actual.length < MIN_CROSS_DIGITS) return false
        val wantedInternational = filter.startsWith("+")
        val actualInternational = info.from.trim().startsWith("+")
        return when {
            wantedInternational && !actualInternational -> isInternationalForm(national = actual, international = wanted)
            actualInternational && !wantedInternational -> isInternationalForm(national = wanted, international = actual)
            else -> false
        }
    }

    private fun isInternationalForm(national: String, international: String): Boolean {
        if (!national.startsWith("0") || national.startsWith("00")) return false
        val subscriber = national.drop(1)
        return (1..3).any { country -> international.length > country && international.drop(country) == subscriber }
    }

    private const val MIN_CROSS_DIGITS = 7
}
