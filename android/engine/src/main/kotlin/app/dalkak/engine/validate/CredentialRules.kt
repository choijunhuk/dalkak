package app.dalkak.engine.validate

import app.dalkak.engine.expr.Templates

internal enum class CredentialKind { HEADER, QUERY }

/** [name] is the header name, or the decoded URL query key. */
internal data class CredentialFinding(val kind: CredentialKind, val name: String)

/**
 * One rule for "a credential written as a literal", shared by the validator's warning and the market's
 * share check (market design section 4, rule 4), so the two cannot drift apart.
 */
internal object CredentialRules {
    fun credentialLike(name: String): Boolean {
        val lower = name.lowercase()
        return lower in setOf("authorization", "proxy-authorization", "cookie") ||
            listOf("token", "secret", "key", "password").any(lower::contains)
    }

    /** Headers (a map, or anything else = none) and the URL's query keys whose value is not a reference to a secret variable. */
    fun findings(secretNames: Set<String>, headers: Any?, url: Any?): List<CredentialFinding> {
        fun referencesSecret(value: Any?): Boolean = (value as? String)?.let { text ->
            try {
                Templates.references(text).any { reference ->
                    reference.startsWith("vars.") && reference.substringAfter("vars.") in secretNames
                }
            } catch (_: IllegalArgumentException) {
                false
            }
        } == true
        val result = mutableListOf<CredentialFinding>()
        (headers as? Map<*, *>)?.forEach { (name, value) ->
            val header = name as? String ?: return@forEach
            if (credentialLike(header) && !referencesSecret(value)) result += CredentialFinding(CredentialKind.HEADER, header)
        }
        val text = url as? String ?: return result
        val query = text.substringBefore('#').substringAfter('?', "")
        query.split('&').forEach { parameter ->
            val key = try {
                java.net.URLDecoder.decode(parameter.substringBefore('='), "UTF-8")
            } catch (_: IllegalArgumentException) {
                return@forEach
            }
            val value = parameter.substringAfter('=', "")
            if (credentialLike(key) && value.isNotEmpty() && !referencesSecret(value)) result += CredentialFinding(CredentialKind.QUERY, key)
        }
        return result
    }
}
