package app.dalkak.engine.validate

import app.dalkak.engine.expr.Templates

internal enum class CredentialKind { HEADER, QUERY }

/** [name] is the header name, or the decoded URL query key. */
internal data class CredentialFinding(val kind: CredentialKind, val name: String)

/**
 * One rule for "a credential written as a literal", shared by the validator's warning and the market's
 * share check (market design section 4, rule 4), so the two cannot drift apart.
 *
 * The validator keeps the loose reading (any reference to a secret variable is enough). The market passes
 * `strict = true`: the value must be exactly one `{{vars.<secret>}}`, optionally after a fixed `Bearer ` or `Basic `,
 * and a query key written with a template is resolved by [resolveKey] first (null = unknown, treated as a credential name).
 */
internal object CredentialRules {
    fun credentialLike(name: String): Boolean {
        val lower = name.lowercase()
        return lower in setOf("authorization", "proxy-authorization", "cookie") ||
            listOf("token", "secret", "key", "password").any(lower::contains)
    }

    /** True when [text] is nothing but one reference and [allowed] accepts it (no literal text around it). */
    fun onlyReference(text: String, allowed: (String) -> Boolean): Boolean = try {
        val references = Templates.references(text)
        references.size == 1 && Templates.render(text) { "" }.isEmpty() && allowed(references[0])
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun isSecretReference(reference: String, secretNames: Set<String>) =
        reference.startsWith("vars.") && reference.substringAfter("vars.") in secretNames

    private fun strictlyProtected(value: Any?, secretNames: Set<String>): Boolean {
        val text = value as? String ?: return false
        val rest = when {
            text.startsWith("Bearer ") -> text.substring("Bearer ".length)
            text.startsWith("Basic ") -> text.substring("Basic ".length)
            else -> text
        }
        return onlyReference(rest) { isSecretReference(it, secretNames) }
    }

    private fun looselyProtected(value: Any?, secretNames: Set<String>): Boolean = (value as? String)?.let { text ->
        try {
            Templates.references(text).any { isSecretReference(it, secretNames) }
        } catch (_: IllegalArgumentException) {
            false
        }
    } == true

    /** Headers (a map, or anything else = none) and the URL's query keys whose value is not a reference to a secret variable. */
    fun findings(
        secretNames: Set<String>,
        headers: Any?,
        url: Any?,
        strict: Boolean = false,
        resolveKey: (String) -> String? = { null },
    ): List<CredentialFinding> {
        fun protected(value: Any?) = if (strict) strictlyProtected(value, secretNames) else looselyProtected(value, secretNames)
        val result = mutableListOf<CredentialFinding>()
        (headers as? Map<*, *>)?.forEach { (name, value) ->
            val header = name as? String ?: return@forEach
            if (credentialLike(header) && !protected(value)) result += CredentialFinding(CredentialKind.HEADER, header)
        }
        val text = url as? String ?: return result
        val query = text.substringBefore('#').substringAfter('?', "")
        query.split('&').forEach { parameter ->
            val rawKey = parameter.substringBefore('=')
            val value = parameter.substringAfter('=', "")
            val key: String? = if (strict && "{{" in rawKey) resolveKey(rawKey)?.let(::decode) else decode(rawKey)
            // Strict: a key that cannot be read (unresolved template, broken %-escape) is treated as a credential name.
            val named = if (key == null) strict else credentialLike(key)
            if (named && value.isNotEmpty() && !protected(value)) result += CredentialFinding(CredentialKind.QUERY, key ?: rawKey)
        }
        return result
    }

    private fun decode(text: String): String? = try {
        java.net.URLDecoder.decode(text, "UTF-8")
    } catch (_: IllegalArgumentException) {
        null
    }
}
