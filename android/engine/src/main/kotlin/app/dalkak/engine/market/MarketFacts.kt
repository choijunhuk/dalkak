package app.dalkak.engine.market

import app.dalkak.engine.expr.Templates
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.registry.BuildVariant
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.registry.Risk
import app.dalkak.engine.validate.MacroValidator

enum class MarketVariant { ANY, FULL }

/** A URL that cannot be read from the macro text alone; [path] is the step (`do[2]`, `do[0].then[1]`, `on_error[0]`, `do[1].do[0]`). */
data class DynamicUrl(val path: String, val typeId: String)

/**
 * What a macro does, as the market shows it before install (market design sections 3 and 4). A pure function of
 * the document: same input, same output, every list sorted. The installing device computes this itself and
 * refuses the install when it differs from what the server stored.
 */
data class MarketFacts(
    val permissions: List<String>,
    val risk: Risk,
    val typeIds: List<String>,
    val variant: MarketVariant,
    val domains: List<String>,
    val dynamicUrls: List<DynamicUrl>,
    val usesCall: Boolean,
    val usesWebhook: Boolean,
) {
    val hasDynamicUrls: Boolean get() = dynamicUrls.isNotEmpty()

    fun toJsonValue(): Map<String, Any?> = linkedMapOf(
        "permissions" to permissions,
        "risk" to risk.name.lowercase(),
        "typeIds" to typeIds,
        "variant" to variant.name.lowercase(),
        "domains" to domains,
        "dynamicUrls" to dynamicUrls.map { linkedMapOf("path" to it.path, "typeId" to it.typeId) },
        "usesCall" to usesCall,
        "usesWebhook" to usesWebhook,
    )

    companion object {
        fun derive(doc: MacroDoc): MarketFacts {
            val typeIds = sortedSetOf<String>()
            var full = false
            fun note(typeId: String, kind: Kind) {
                typeIds += typeId
                val definition = Registry.find(typeId, kind) ?: return
                if (BuildVariant.PLAY !in definition.variants) full = true
            }
            doc.triggers.forEach { note(it.typeId, Kind.TRIGGER) }
            doc.conditions.forEach { note(it.typeId, Kind.CONDITION) }
            var usesCall = false
            val urls = StaticUrls(doc)
            val domains = sortedSetOf<String>()
            val dynamic = mutableListOf<DynamicUrl>()
            fun visit(path: String, step: Step) {
                when (step) {
                    is Step.Call -> usesCall = true
                    is Step.Action -> {
                        note(step.typeId, Kind.ACTION)
                        if (step.typeId in URL_ACTIONS && step.parameters.containsKey("url")) {
                            val reading = (step.parameters["url"] as? String)?.let(urls::read)
                            // A URL read statically but without a host is as unknown as a computed one: fail closed.
                            if (reading is UrlReading.Static) domains += reading.host else dynamic += DynamicUrl(path, step.typeId)
                        }
                    }
                    else -> Unit
                }
            }
            doc.steps.walk("do", ::visit)
            doc.onError.walk("on_error", ::visit)
            return MarketFacts(
                permissions = MacroValidator.permissions(doc).sorted(),
                risk = maxOf(MacroValidator.risk(doc), if (dynamic.isEmpty() && domains.none(MarketDomains::isPrivate)) Risk.LOW else Risk.HIGH),
                typeIds = typeIds.toList(),
                variant = if (full) MarketVariant.FULL else MarketVariant.ANY,
                domains = domains.toList(),
                dynamicUrls = dynamic.sortedWith(compareBy({ it.path }, { it.typeId })),
                usesCall = usesCall,
                usesWebhook = doc.triggers.any { it.typeId == "webhook" },
            )
        }
    }
}

/** Visits every step of [this], nested ones included (`if` branches, `repeat` bodies), with its path as `MacroValidator` writes it. */
internal fun List<Step>.walk(prefix: String, visit: (String, Step) -> Unit) {
    forEachIndexed { index, step ->
        val path = "$prefix[$index]"
        visit(path, step)
        when (step) {
            is Step.If -> {
                step.thenSteps.walk("$path.then", visit)
                step.elseSteps.walk("$path.else", visit)
            }
            is Step.Repeat -> step.steps.walk("$path.do", visit)
            else -> Unit
        }
    }
}

/**
 * Reads a URL from the macro text alone. A `{{vars.name}}` is replaced by the variable's default only when nothing
 * can change it: the variable is declared, not secret (its default is removed before sharing), has a plain default,
 * and no `var.set` writes it. Any other reference (`trigger.*`, a `save_as` result, a field, a name that
 * a `var.set` computes) and any template that does not parse leaves the URL unreadable.
 */
internal class StaticUrls(doc: MacroDoc) {
    private val values: Map<String, String>

    init {
        val written = mutableSetOf<String>()
        var computed = false
        fun scan(path: String, step: Step) {
            if (step is Step.Action && step.typeId == "var.set") {
                val name = step.parameters["name"]
                if (name is String && "{{" !in name) written += name else computed = true
            }
        }
        doc.steps.walk("do", ::scan)
        doc.onError.walk("on_error", ::scan)
        values = if (computed) emptyMap() else doc.variables
            .filter { !it.secret && it.name !in written }
            .mapNotNull { variable ->
                val default = variable.default
                // Reals and defaults that hold a template are not read (the server would have to copy JVM number printing).
                if ((default is String && "{{" !in default) || default is Long || default is Boolean) variable.name to default.toString() else null
            }.toMap()
    }

    /**
     * The host of [template] (market design section 4, rule 6). When the literal before the first `{{` already holds
     * `scheme://host[:port]` and the end of the authority (`/`, `?` or `#`), and that part normalizes, every reference after
     * it cannot change the host, so the host is static whatever the references are. Otherwise the whole text is resolved
     * from variable defaults.
     */
    fun read(template: String): UrlReading {
        try {
            if (Templates.references(template).isEmpty()) return reading(template)
        } catch (_: IllegalArgumentException) {
            return UrlReading.Dynamic
        }
        val prefix = template.substring(0, template.indexOf("{{"))
        val schemeEnd = prefix.indexOf("://")
        if (schemeEnd >= 0) {
            val authorityEnd = prefix.indexOfAny(charArrayOf('/', '?', '#'), schemeEnd + 3)
            if (authorityEnd >= 0) MarketDomains.normalize(prefix.substring(0, authorityEnd))?.let { return UrlReading.Static(it) }
        }
        return resolve(template)?.let(::reading) ?: UrlReading.Dynamic
    }

    private fun reading(text: String): UrlReading =
        MarketDomains.normalize(text)?.let { UrlReading.Static(it) } ?: UrlReading.NoHost

    /** The URL text, or null when it cannot be read statically. */
    fun resolve(template: String): String? {
        var complete = true
        val text = try {
            Templates.render(template) { reference ->
                val name = reference.removePrefix("vars.")
                val value = if (reference.startsWith("vars.") && '.' !in name) values[name] else null
                if (value == null) complete = false
                value
            }
        } catch (_: IllegalArgumentException) {
            return null
        }
        return text.takeIf { complete }
    }
}

/** [Static] has a host; [NoHost] is readable text that is not an http(s) URL with a host; [Dynamic] cannot be read from the macro. */
internal sealed interface UrlReading {
    data class Static(val host: String) : UrlReading
    object NoHost : UrlReading
    object Dynamic : UrlReading
}

internal val URL_ACTIONS =setOf("http.request", "url.open")
