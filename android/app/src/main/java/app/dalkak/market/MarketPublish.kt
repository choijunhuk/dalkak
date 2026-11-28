package app.dalkak.market

import app.dalkak.engine.market.MarketCheck
import app.dalkak.engine.market.MarketFacts
import app.dalkak.engine.market.MarketIssue
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.Step
import app.dalkak.engine.registry.Risk
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.Severity
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult

/** One row of `my_macros()`: a macro of the signed-in account, with the columns the public list hides. */
data class MyMacro(
    val id: String,
    val slug: String,
    val status: String,
    val publishedVersion: String?,
    val pendingVersion: String?,
    val blockReason: String?,
    val forkedFrom: String?,
)

/**
 * `forked_from` of a copy made from the market macro [origin] (null: the macro is no copy). Sent only when the original's
 * install is registered ([MarketLink.installId], not waiting to be registered again) by the account in use now; when that
 * cannot be told the upload goes without it and says so. An original that is blocked or unknown to the market stops the upload.
 */
internal fun forkInputOf(origin: String?, links: MarketLinks, currentUser: () -> String?): ForkInput? {
    if (origin == null) return null
    val originLink = links.all().values.firstOrNull { it.macroId == origin && !it.removed } ?: return ForkInput(null, ForkNote.UNKNOWN)
    if (originLink.denied) return ForkInput(null, ForkNote.ORIGIN_DENIED)
    val user = currentUser()
    val sure = originLink.installId != null && !originLink.reregister && user != null && originLink.userId == user
    return if (sure) ForkInput(origin, ForkNote.SENT) else ForkInput(null, ForkNote.UNKNOWN)
}

class PublishRequest(
    val slug: String,
    val version: String,
    val yaml: String,
    val title: String,
    val summary: String,
    val changelog: String,
    val forkedFrom: String?,
)

/** [review] is `auto` or `pending` (a version of risk `high` waits for an admin); [status] is the macro's status after the call. */
data class PublishResult(val version: String, val review: String, val status: String, val published: Boolean)

/** What upload, the list of the account's macros and reports need from the server. [RestMarketServer] is the REST one. */
interface PublishServer {
    /** Throws [MarketException]. */
    fun myMacros(): List<MyMacro>

    /** Throws [MarketException]; a `CHECK_FAILED` carries the server's issues. */
    fun publish(request: PublishRequest): PublishResult

    /** Throws [MarketException]. */
    fun report(macroId: String, reason: String)
}

/** Why a macro that passed the device checks still cannot be uploaded as it is. */
enum class PublishProblem { VERSION_NOT_INCREASED, MACRO_BLOCKED, MACRO_WITHDRAWN, ORIGIN_DENIED }

/** What the upload of a copy says about `forked_from`: [SENT] with the original's id, [UNKNOWN] not sent (the device cannot tell the original is this account's), [ORIGIN_DENIED] the original is blocked or unknown to the market. */
enum class ForkNote { SENT, UNKNOWN, ORIGIN_DENIED }

/** [macroId] is what is sent as `forked_from` (null for [ForkNote.UNKNOWN] and [ForkNote.ORIGIN_DENIED]). */
class ForkInput(val macroId: String?, val note: ForkNote)

/**
 * A macro that passed the checks on this device. [shareYaml] is exactly what is sent (secret defaults removed) and
 * [facts] is derived from that text: the screen shows these, the server derives the same again.
 */
class PublishDraft(
    val slug: String,
    val version: String,
    val name: String,
    val shareYaml: String,
    /** [shareYaml] read again: what the screen describes. */
    val document: MacroDoc,
    val facts: MarketFacts,
    /** Secret variables whose value was in the macro and is left out of the upload. */
    val removedSecretValues: List<String>,
    /** Where a long random-looking text sits in an HTTP body (`do[1].body`): a warning only. */
    val warnings: List<String>,
    /** The macro the user installed from the market that this one is made from. Sent for a new macro only. */
    val forkedFrom: String?,
    /** Why [forkedFrom] is what it is, for a copy of a market macro; null for a macro that is not one. */
    val forkNote: ForkNote?,
    /** The account's macro with this slug, when one exists. */
    val existing: MyMacro?,
) {
    /** The highest version the server holds for the slug (public or waiting). */
    val serverVersion: String? get() = listOfNotNull(existing?.publishedVersion, existing?.pendingVersion).maxWithOrNull(::compareVersions)

    val problem: PublishProblem?
        get() = when {
            existing?.status == ServerStatus.BLOCKED -> PublishProblem.MACRO_BLOCKED
            existing?.status == ServerStatus.WITHDRAWN -> PublishProblem.MACRO_WITHDRAWN
            forkNote == ForkNote.ORIGIN_DENIED -> PublishProblem.ORIGIN_DENIED
            serverVersion?.let { compareVersions(version, it) <= 0 } == true -> PublishProblem.VERSION_NOT_INCREASED
            else -> null
        }

    /** A version of risk `high` is public only after an admin looked at it. */
    val needsReview: Boolean get() = facts.risk == Risk.HIGH
}

sealed interface PublishPrep {
    /** The device refused: nothing was sent to the server. [issues] are the engine's codes (empty when the macro is not valid at all). */
    class Refused(val issues: List<MarketIssue>) : PublishPrep
    class Ready(val draft: PublishDraft) : PublishPrep

    /**
     * The macro came from the market (it has a link): it is not uploaded as it is, its id is the original's slug. The screen offers a
     * copy under a new id. [copyAllowed] is false when the original is blocked, unknown to the market or waits for registration.
     */
    class Linked(val copyAllowed: Boolean) : PublishPrep
}

/**
 * Upload (market design section 6): the device checks first (engine validation, `MarketCheck`, `writeForShare`, `derive`)
 * and the server is not asked anything while one of them fails. Then the account's macros tell the version the server
 * holds, and `publish` repeats the checks on the server.
 */
class MarketPublisher(private val server: PublishServer) {
    /** Throws [MarketException] (the account's macro list could not be read). */
    fun prepare(yaml: String, fork: ForkInput? = null): PublishPrep {
        val document = (MacroParser().parse(yaml) as? ParseResult.Success)?.document ?: return PublishPrep.Refused(emptyList())
        val shareYaml = try {
            MacroWriter().writeForShare(document)
        } catch (_: IllegalArgumentException) {
            return PublishPrep.Refused(listOf(MarketIssue(app.dalkak.engine.market.MarketIssueCode.TOO_LARGE)))
        }
        // What is checked and shown is the text that goes out, read again: secret values are gone from it.
        val shared = (MacroParser().parse(shareYaml) as? ParseResult.Success)?.document ?: return PublishPrep.Refused(emptyList())
        if (MacroValidator.validate(shared).any { it.severity == Severity.ERROR }) return PublishPrep.Refused(emptyList())
        val issues = MarketCheck.check(shared)
        if (issues.isNotEmpty()) return PublishPrep.Refused(issues)

        val slug = shared.metadata.id
        val existing = server.myMacros().firstOrNull { it.slug == slug }
        return PublishPrep.Ready(
            PublishDraft(
                slug = slug, version = shared.metadata.version, name = shared.metadata.name, shareYaml = shareYaml,
                document = shared, facts = MarketFacts.derive(shared),
                removedSecretValues = document.variables.filter { it.secret && it.default != null }.map { it.name },
                warnings = longRandomTexts(shared),
                // The server takes it for a new macro only, and only when this account installed the original.
                forkedFrom = if (existing == null) fork?.macroId else null,
                forkNote = if (existing == null) fork?.note else null,
                existing = existing,
            ),
        )
    }

    /** Throws [MarketException]. An empty [title] becomes the macro's name. */
    fun publish(draft: PublishDraft, title: String, summary: String, changelog: String): PublishResult {
        draft.problem?.let { throw MarketException(it.name) }
        val finalTitle = title.trim().ifEmpty { draft.name.trim() }
        if (finalTitle.isEmpty() || finalTitle.length > MAX_TITLE || summary.length > MAX_SUMMARY || changelog.length > MAX_CHANGELOG) {
            throw MarketException("BAD_REQUEST")
        }
        return server.publish(PublishRequest(draft.slug, draft.version, draft.shareYaml, finalTitle, summary.trim(), changelog.trim(), draft.forkedFrom))
    }

    fun report(link: MarketLink, reason: String) {
        val clean = reason.trim()
        if (clean.isEmpty() || clean.length > MAX_REASON) throw MarketException("BAD_REQUEST")
        server.report(link.macroId, clean)
    }

    companion object {
        const val MAX_TITLE = 100
        const val MAX_SUMMARY = 500
        const val MAX_CHANGELOG = 2000
        const val MAX_REASON = 500

        private val LONG_RANDOM = Regex("[A-Za-z0-9+/=_-]{32,}")
        private val REFERENCE = Regex("\\{\\{.*?\\}\\}")

        /** `scheme://host[:port]` at the start of a URL: what is left is the path and the query. */
        private val URL_AUTHORITY = Regex("^[A-Za-z][A-Za-z0-9+.-]*://[^/?#]*")

        /**
         * Design section 4, rule 4: a long random-looking text in an HTTP body may be a pasted key. Only a warning: text that is
         * not a secret looks the same. A token of 32 or more letters, digits and `+/=_-` with at least one digit and one letter.
         * Returns the paths (`do[1].body`) in the order of the steps.
         */
        fun longRandomTexts(doc: MacroDoc): List<String> {
            val found = mutableListOf<String>()
            fun texts(value: Any?): List<String> = when (value) {
                is String -> listOf(value)
                is Map<*, *> -> value.values.flatMap(::texts)
                is List<*> -> value.flatMap(::texts)
                else -> emptyList()
            }
            fun looksRandom(text: String) = LONG_RANDOM.findAll(REFERENCE.replace(text, " ")).any { token ->
                token.value.any(Char::isDigit) && token.value.any(Char::isLetter)
            }
            fun visit(prefix: String, steps: List<Step>) {
                steps.forEachIndexed { index, step ->
                    val path = "$prefix[$index]"
                    when (step) {
                        is Step.Action -> if (step.typeId == "http.request") {
                            if (texts(step.parameters["url"]).any { looksRandom(URL_AUTHORITY.replaceFirst(it, "")) }) found += "$path.url"
                            if (texts(step.parameters["body"]).any(::looksRandom)) found += "$path.body"
                        }
                        is Step.If -> {
                            visit("$path.then", step.thenSteps)
                            visit("$path.else", step.elseSteps)
                        }
                        is Step.Repeat -> visit("$path.do", step.steps)
                        else -> Unit
                    }
                }
            }
            visit("do", doc.steps)
            visit("on_error", doc.onError)
            // A key pasted as a variable's default that is not marked secret travels with the macro.
            doc.variables.filter { !it.secret }.forEach { if (texts(it.default).any(::looksRandom)) found += "variables.${it.name}" }
            return found
        }
    }
}
