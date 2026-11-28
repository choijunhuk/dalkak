package app.dalkak.engine.market

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.validate.CredentialKind
import app.dalkak.engine.validate.CredentialRules
import app.dalkak.engine.yaml.MAX_DOCUMENT_BYTES

/**
 * Why a macro may not be shared. The engine gives codes only; the app words them for its screen.
 * [UNKNOWN_TYPE] is rule 5; [URL_NOT_HTTP] is added beyond the listed rules: a URL with no http(s) host cannot be
 * shown as a destination (rule 6), so it cannot be shared.
 */
enum class MarketIssueCode {
    TOO_LARGE, SECRET_DEFAULT, CREDENTIAL_HEADER, CREDENTIAL_QUERY, USES_CALL, USES_WEBHOOK, UNKNOWN_TYPE, URL_NOT_HTTP,
}

/** [path] uses the validator's form (`vars.token`, `when[0]`, `do[1].headers.Authorization`); empty for the whole text. [detail] is the unknown type id. */
data class MarketIssue(val code: MarketIssueCode, val path: String = "", val detail: String? = null) {
    fun toJsonValue(): Map<String, Any?> = linkedMapOf<String, Any?>("code" to code.name, "path" to path)
        .also { if (detail != null) it["detail"] = detail }
}

/** The market design's section 4 checks that run on the device before upload (the server repeats them). */
object MarketCheck {
    fun check(doc: MacroDoc, originalText: String): List<MarketIssue> {
        val issues = mutableListOf<MarketIssue>()
        if (originalText.toByteArray(Charsets.UTF_8).size > MAX_DOCUMENT_BYTES) issues += MarketIssue(MarketIssueCode.TOO_LARGE)
        doc.variables.filter { it.secret && it.default != null }.forEach { issues += MarketIssue(MarketIssueCode.SECRET_DEFAULT, "vars.${it.name}") }
        doc.triggers.forEachIndexed { index, trigger ->
            if (Registry.find(trigger.typeId, Kind.TRIGGER) == null) issues += MarketIssue(MarketIssueCode.UNKNOWN_TYPE, "when[$index]", trigger.typeId)
            if (trigger.typeId == "webhook") issues += MarketIssue(MarketIssueCode.USES_WEBHOOK, "when[$index]")
        }
        doc.conditions.forEachIndexed { index, condition ->
            if (Registry.find(condition.typeId, Kind.CONDITION) == null) issues += MarketIssue(MarketIssueCode.UNKNOWN_TYPE, "if[$index]", condition.typeId)
        }
        val secretNames = doc.variables.filter { it.secret }.map { it.name }.toSet()
        val urls = StaticUrls(doc)
        fun visit(path: String, step: Step) {
            when (step) {
                is Step.Call -> issues += MarketIssue(MarketIssueCode.USES_CALL, path)
                is Step.Action -> {
                    if (Registry.find(step.typeId, Kind.ACTION) == null) issues += MarketIssue(MarketIssueCode.UNKNOWN_TYPE, path, step.typeId)
                    if (step.typeId !in URL_ACTIONS) return
                    // Only http.request has headers; both actions can carry a credential in the URL's query.
                    val headers = if (step.typeId == "http.request") step.parameters["headers"] else null
                    CredentialRules.findings(secretNames, headers, step.parameters["url"]).forEach { finding ->
                        issues += if (finding.kind == CredentialKind.HEADER) MarketIssue(MarketIssueCode.CREDENTIAL_HEADER, "$path.headers.${finding.name}")
                        else MarketIssue(MarketIssueCode.CREDENTIAL_QUERY, "$path.url")
                    }
                    val resolved = (step.parameters["url"] as? String)?.let(urls::resolve)
                    if (resolved != null && MarketDomains.normalize(resolved) == null) issues += MarketIssue(MarketIssueCode.URL_NOT_HTTP, "$path.url")
                }
                else -> Unit
            }
        }
        doc.steps.walk("do", ::visit)
        doc.onError.walk("on_error", ::visit)
        return issues.distinct() // two bad query keys in one URL are one problem at one place
    }
}
