package app.dalkak.engine.market

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.validate.CredentialKind
import app.dalkak.engine.validate.CredentialRules
import app.dalkak.engine.yaml.MacroWriter
import java.util.Locale

/**
 * Why a macro may not be shared. The engine gives codes only; the app words them for its screen.
 * [UNKNOWN_TYPE] is rule 5; [URL_NOT_HTTP] is added beyond the listed rules: a URL with no http(s) host cannot be
 * shown as a destination (rule 6), so it cannot be shared. [HOST_HEADER], [HEADERS_NOT_LITERAL], [SECRET_LITERAL_SET],
 * [PRIVATE_ADDRESS] and [USES_MACRO_CONTROL] close ways around the other rules (market design section 4).
 */
enum class MarketIssueCode {
    TOO_LARGE, SECRET_DEFAULT, CREDENTIAL_HEADER, CREDENTIAL_QUERY, USES_CALL, USES_WEBHOOK, UNKNOWN_TYPE, URL_NOT_HTTP,
    HOST_HEADER, HEADERS_NOT_LITERAL, SECRET_LITERAL_SET, PRIVATE_ADDRESS, USES_MACRO_CONTROL,
}

/** [path] uses the validator's form (`vars.token`, `when[0]`, `do[1].headers.Authorization`); empty for the whole text. [detail] is the unknown type id. */
data class MarketIssue(val code: MarketIssueCode, val path: String = "", val detail: String? = null) {
    fun toJsonValue(): Map<String, Any?> = linkedMapOf<String, Any?>("code" to code.name, "path" to path)
        .also { if (detail != null) it["detail"] = detail }
}

/**
 * The market design's section 4 checks that run on the device before upload (the server repeats them).
 * Issue order is part of the rule: size, vars, when, if, do, on_error; inside one step, the order of the code in this file.
 */
object MarketCheck {
    fun check(doc: MacroDoc): List<MarketIssue> {
        val issues = mutableListOf<MarketIssue>()
        // What is uploaded is the shared text (secret defaults removed); the writer refuses to go past the limit.
        try {
            MacroWriter().writeForShare(doc)
        } catch (_: IllegalArgumentException) {
            issues += MarketIssue(MarketIssueCode.TOO_LARGE)
        }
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
                    if (step.typeId == "macro.enable" || step.typeId == "macro.disable") issues += MarketIssue(MarketIssueCode.USES_MACRO_CONTROL, path)
                    if (step.typeId == "var.set") {
                        // A secret variable may only receive another secret variable or a trigger value, never text written in the macro.
                        val name = step.parameters["name"] as? String
                        val mayBeSecret = name != null && ("{{" in name && secretNames.isNotEmpty() || name in secretNames)
                        val safe = (step.parameters["value"] as? String)?.let { value ->
                            CredentialRules.onlyReference(value) { it.startsWith("trigger.") || it.startsWith("vars.") && it.substringAfter("vars.") in secretNames }
                        } == true
                        if (mayBeSecret && !safe) issues += MarketIssue(MarketIssueCode.SECRET_LITERAL_SET, "$path.value")
                    }
                    if (step.typeId !in URL_ACTIONS) return
                    // Only http.request has headers; both actions can carry a credential in the URL's query.
                    val headers = if (step.typeId == "http.request") step.parameters["headers"] else null
                    // A whole map written as one template cannot be read, so the checks below could be skipped through it.
                    if (headers != null && headers !is Map<*, *>) issues += MarketIssue(MarketIssueCode.HEADERS_NOT_LITERAL, "$path.headers")
                    (headers as? Map<*, *>)?.keys?.forEach { name ->
                        if (name is String && name.trim { it <= ' ' }.lowercase(Locale.ROOT) == "host") issues += MarketIssue(MarketIssueCode.HOST_HEADER, "$path.headers.$name")
                    }
                    CredentialRules.findings(secretNames, headers, step.parameters["url"], strict = true, resolveKey = urls::resolve).forEach { finding ->
                        issues += if (finding.kind == CredentialKind.HEADER) MarketIssue(MarketIssueCode.CREDENTIAL_HEADER, "$path.headers.${finding.name}")
                        else MarketIssue(MarketIssueCode.CREDENTIAL_QUERY, "$path.url")
                    }
                    when (val reading = (step.parameters["url"] as? String)?.let(urls::read)) {
                        UrlReading.NoHost -> issues += MarketIssue(MarketIssueCode.URL_NOT_HTTP, "$path.url")
                        is UrlReading.Static -> if (MarketDomains.isPrivate(reading.host)) issues += MarketIssue(MarketIssueCode.PRIVATE_ADDRESS, "$path.url")
                        else -> Unit
                    }
                }
                else -> Unit
            }
        }
        doc.steps.walk("do", ::visit)
        doc.onError.walk("on_error", ::visit)
        return issues.distinct() // two bad query keys in one URL are one problem at one place
    }
}
