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
     * regarding case. Otherwise the digits are compared, leading zeros dropped, so `010-1234-5678` finds
     * `+82 10 1234 5678`: for long numbers (7 digits or more on both sides) one must end with the other; a short
     * number (a service code like 1588) must be the same digits exactly.
     */
    fun matches(spec: TriggerSpec.SmsReceived, info: SmsInfo): Boolean {
        val filter = spec.from.trim()
        if (filter.isEmpty()) return true
        if (filter.any(Char::isLetter)) return filter.equals(info.from.trim(), ignoreCase = true)
        val wanted = filter.filter(Char::isDigit).trimStart('0')
        val actual = info.from.filter(Char::isDigit).trimStart('0')
        if (wanted.isEmpty() || actual.isEmpty()) return false
        return if (wanted.length < MIN_SUFFIX_DIGITS || actual.length < MIN_SUFFIX_DIGITS) wanted == actual
        else actual.endsWith(wanted) || wanted.endsWith(actual)
    }

    private const val MIN_SUFFIX_DIGITS = 7
}
