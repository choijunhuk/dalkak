package app.dalkak.market

import app.dalkak.engine.market.MarketFacts
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.registry.Risk
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import app.dalkak.engine.market.MarketDomains
import app.dalkak.engine.model.Step
import java.io.IOException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What the new version asks for beyond the installed one, both read by this device. What grew is what the update
 * screen stresses ([increased]); what shrank is shown plainly.
 */
class FactsDiff(
    val addedPermissions: List<String>,
    val removedPermissions: List<String>,
    val addedDomains: List<String>,
    val removedDomains: List<String>,
    val riskBefore: Risk,
    val riskAfter: Risk,
    /** Addresses only known when the macro runs. Counted: the paths shift when steps are added. */
    val dynamicBefore: Int,
    val dynamicAfter: Int,
    /** Triggers, conditions and actions (type ids) the new version uses and the installed one does not. */
    val addedTypeIds: List<String> = emptyList(),
    val removedTypeIds: List<String> = emptyList(),
) {
    val riskIncreased: Boolean get() = riskAfter > riskBefore
    val dynamicIncreased: Boolean get() = dynamicAfter > dynamicBefore
    val increased: Boolean
        get() = addedPermissions.isNotEmpty() || addedDomains.isNotEmpty() || addedTypeIds.isNotEmpty() || riskIncreased || dynamicIncreased

    companion object {
        fun of(before: MarketFacts, after: MarketFacts) = FactsDiff(
            addedPermissions = after.permissions - before.permissions.toSet(),
            removedPermissions = before.permissions - after.permissions.toSet(),
            addedDomains = after.domains - before.domains.toSet(),
            removedDomains = before.domains - after.domains.toSet(),
            riskBefore = before.risk, riskAfter = after.risk,
            dynamicBefore = before.dynamicUrls.size, dynamicAfter = after.dynamicUrls.size,
            addedTypeIds = after.typeIds - before.typeIds.toSet(), removedTypeIds = before.typeIds - after.typeIds.toSet(),
        )
    }
}

/** An update that passed the install checks on this device, ready to be applied when the user says so. */
class UpdatePlan internal constructor(
    val localId: String,
    val name: String,
    val fromVersion: String,
    val toVersion: String,
    val changelog: String,
    val diff: FactsDiff,
    val facts: MarketFacts,
    /** The file was edited since the install (or the last update): the update replaces it with the author's version. */
    val editedLocally: Boolean,
    /** Secret variables of the new version that have no value on this device (new ones): "값을 넣어 주세요". */
    val secretsToFill: List<String>,
    /** Secret variables whose value the user typed and the update keeps. */
    val secretsKept: List<String>,
    /** For each kept secret, where the new version sends it (domains, [SecretRoutes.DYNAMIC], or an action's type id): shown on the update screen. */
    val keptRoutes: Map<String, List<String>>,
    /** The update asks for more than the installed version (permissions, risk, addresses, actions): it is saved switched off. */
    val savedOff: Boolean,
    internal val installPlan: InstallPlan,
    internal val currentYaml: String,
    internal val newYaml: String,
)

sealed interface UpdatePrep {
    class Ready(val plan: UpdatePlan) : UpdatePrep

    /** The new version failed one of the install checks (the same ones, in the same order): nothing is applied. */
    class Refused(val reason: RefusalReason) : UpdatePrep

    /** No newer public version, or the macro cannot be updated (not from the market, deleted, blocked). */
    data object NoUpdate : UpdatePrep

    /** The macro's file is gone or cannot be read: there is nothing to compare with. */
    data object CurrentUnreadable : UpdatePrep
}

sealed interface UpdateOutcome {
    /** [registered] is false when the server was not told (the update is applied; the next sync registers it). */
    class Done(val localId: String, val registered: Boolean, val secretsToFill: List<String>, val savedOff: Boolean = false) : UpdateOutcome
    class Failed(val code: String) : UpdateOutcome
}

/**
 * Update of an installed market macro (market design section 6). The new version goes the install's way: hash,
 * minimum version, parser and validator, `MarketCheck`, facts against the server's, the saved text against the
 * received one. The user decides on the screen; applying replaces the file in one step (the old file stays when it
 * fails), then tells the server with `install` for the new version, which updates the same install row.
 */
class MarketUpdater(
    private val browser: MarketBrowser,
    private val server: SyncServer,
    private val links: MarketLinks,
    private val deviceHash: () -> String,
    private val host: MarketHost,
    private val isFullBuild: Boolean,
    /** The lock the sync holds: [MarketHub] gives both the same one. */
    private val lock: Mutex = Mutex(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Throws [MarketException] when the server could not be read. */
    suspend fun prepare(localId: String): UpdatePrep {
        val link = links.get(localId)?.takeIf { !it.removed && !it.denied } ?: return UpdatePrep.NoUpdate
        val listing = browser.macro(link.macroId) ?: return UpdatePrep.NoUpdate
        if (compareVersions(listing.version, link.version) <= 0) return UpdatePrep.NoUpdate
        val version = browser.version(listing.id, listing.version) ?: return UpdatePrep.NoUpdate
        val plan = when (val check = InstallVerifier.verify(version, isFullBuild)) {
            is InstallCheck.Refused -> return UpdatePrep.Refused(check.reason)
            is InstallCheck.Ready -> check.plan
        }
        // The text must be the macro the market named and the version it listed (the server enforces both; a device does not trust that).
        if (plan.wantedId != link.slug || plan.version != listing.version) return UpdatePrep.Refused(RefusalReason.FACTS_MISMATCH)

        val currentYaml = host.yamlOf(localId) ?: return UpdatePrep.CurrentUnreadable
        val current = (MacroParser().parse(currentYaml) as? ParseResult.Success)?.document ?: return UpdatePrep.CurrentUnreadable
        val kept = keptSecrets(current, plan.document)
        val diff = FactsDiff.of(MarketFacts.derive(current), plan.facts)
        // An update that asks for more is saved switched off, like an install: the user turns it on after reading.
        val savedOff = diff.increased
        val newYaml = plan.yamlForUpdate(localId, current.metadata.enabled && !savedOff, kept) ?: return UpdatePrep.Refused(RefusalReason.REWRITE_MISMATCH)
        return UpdatePrep.Ready(
            UpdatePlan(
                localId = localId, name = plan.document.metadata.name, fromVersion = link.version, toVersion = plan.version,
                changelog = version.changelog.take(MarketPublisher.MAX_CHANGELOG), diff = diff, facts = plan.facts,
                keptRoutes = kept.keys.associateWith { SecretRoutes.of(plan.document, it).sorted() },
                savedOff = savedOff && current.metadata.enabled,
                // The switch and the secret values change the text without being edits: the core hash leaves them out.
                editedLocally = sha256Hex(currentYaml) != link.savedSha256 && coreSha256(current) != link.coreSha256,
                secretsToFill = plan.secretNames.filter { it !in kept }, secretsKept = plan.secretNames.filter { it in kept },
                installPlan = plan, currentYaml = currentYaml, newYaml = newYaml,
            ),
        )
    }

    /**
     * The secret values the user typed, for the secret variables the new version still has (same name and type) and
     * only while the new version sends the secret nowhere it did not send it before ([SecretRoutes.covers]).
     */
    private fun keptSecrets(current: MacroDoc, next: MacroDoc): Map<String, Any?> {
        val typed = current.variables.filter { it.secret && it.default != null }.associateBy { it.name }
        return next.variables.filter { it.secret }.mapNotNull { variable ->
            typed[variable.name]?.takeIf { it.type == variable.type && SecretRoutes.covers(SecretRoutes.of(current, variable.name), SecretRoutes.of(next, variable.name)) }
                ?.let { variable.name to it.default }
        }.toMap()
    }

    /** Applies under the lock the sync holds too: an update and a sync never write the links at once. */
    suspend fun apply(plan: UpdatePlan): UpdateOutcome = lock.withLock { applyLocked(plan) }

    private suspend fun applyLocked(plan: UpdatePlan): UpdateOutcome {
        val localId = plan.localId
        val link = links.get(localId)?.takeIf { !it.removed && !it.denied } ?: return UpdateOutcome.Failed(NOT_UPDATABLE)
        // One step: the file is replaced only when it still is the text the screen compared. Otherwise it is left as it is.
        if (!host.replace(localId, plan.currentYaml, plan.newYaml)) {
            return UpdateOutcome.Failed(if (host.yamlOf(localId) != plan.currentYaml) CHANGED else MarketInstaller.FAILED_SAVE)
        }
        val saved = (MacroParser().parse(plan.newYaml) as? ParseResult.Success)?.document
        try {
            // The link is read again under the links' own lock: a deletion or a block that came in meanwhile stops the update.
            var written = false
            links.update(localId) { cur ->
                if (cur.removed || cur.denied) {
                    cur
                } else {
                    written = true
                    cur.copy(
                        version = plan.toVersion, yamlSha256 = plan.installPlan.yamlSha256, risk = plan.facts.risk.name.lowercase(),
                        savedSha256 = sha256Hex(plan.newYaml), coreSha256 = saved?.let(::coreSha256), updateRequired = false,
                    )
                }
            }
            if (!written) {
                host.replace(localId, plan.newYaml, plan.currentYaml)
                return UpdateOutcome.Failed(NOT_UPDATABLE)
            }
        } catch (_: IOException) {
            // The file and its link must agree: the old text goes back (best effort; the old link still names the old version).
            host.replace(localId, plan.newYaml, plan.currentYaml)
            return UpdateOutcome.Failed(MarketInstaller.FAILED_SAVE)
        }
        // The server row of this install moves to the new version. If that fails the update stays applied; a link that
        // was waiting to be registered again is registered by the next sync.
        val registered = try {
            val installId = server.install(link.macroId, plan.toVersion, deviceHash())
            links.registered(localId, installId, userIdOrNull())
            links.update(localId) { it.copy(lastSyncedAtMs = clock(), staleHandled = false) }
            true
        } catch (_: MarketException) {
            false
        } catch (_: IOException) {
            false
        }
        return UpdateOutcome.Done(localId, registered, plan.secretsToFill, plan.savedOff)
    }

    private fun userIdOrNull(): String? = try {
        server.userId()
    } catch (_: MarketException) {
        null
    }

    companion object {
        const val NOT_UPDATABLE = "NOT_UPDATABLE"

        /** The file changed after the update screen read it. */
        const val CHANGED = "CHANGED"
    }
}

/**
 * Where the value of a secret variable can go: the set of destinations of the steps that use `vars.<name>`. An action
 * with a `url` sends it to that address's domain ([DYNAMIC] when the address is only known at run time); another action
 * to itself (its type id); `var.set` and `call` hand it on to something unknown ([ANYWHERE]). A typed secret value stays
 * through an update only when the new version's set is inside the old one ([covers]), so an update cannot send a value
 * the user typed for one service to another.
 */
object SecretRoutes {
    const val DYNAMIC = "*dynamic"
    const val ANYWHERE = "*anywhere"

    fun of(doc: MacroDoc, secret: String): Set<String> {
        // Any text that names `vars.<secret>` counts, even one that does not parse as a template: over-reading only keeps fewer values.
        val escapedSecret = Regex.escape(secret)
        val reference = Regex("vars\\.$escapedSecret(?![A-Za-z0-9_])")
        fun mentions(value: Any?): Boolean = when (value) {
            is String -> value.contains("{{") && reference.containsMatchIn(value)
            is Map<*, *> -> value.values.any(::mentions)
            is List<*> -> value.any(::mentions)
            else -> false
        }
        val own = Regex("\\{\\{\\s*vars\\.$escapedSecret\\s*\\}\\}")
        fun othersIn(value: Any?): Boolean = when (value) {
            is String -> own.replace(value, "").contains("{{")
            is Map<*, *> -> value.values.any(::othersIn)
            is List<*> -> value.any(::othersIn)
            else -> false
        }
        val found = mutableSetOf<String>()
        fun visit(steps: List<Step>) {
            steps.forEach { step ->
                when (step) {
                    is Step.Action -> if (mentions(step.parameters)) {
                        found += when {
                            step.typeId == "var.set" -> ANYWHERE
                            step.parameters.containsKey("url") -> domainOf(step.parameters["url"])
                            // No address: the action and everything it is told (an `sms.send` to another number is another
                            // destination), so any change to the step counts as a new route. A parameter that names anything
                            // else (`{{vars.number}}`, a trigger field, a step's output) can change without the step changing:
                            // the route is then only known at run time.
                            othersIn(step.parameters) -> DYNAMIC
                            else -> step.typeId + canonical(step.parameters)
                        }
                    }
                    is Step.Call -> if (mentions(step.args)) found += ANYWHERE
                    is Step.If -> {
                        visit(step.thenSteps)
                        visit(step.elseSteps)
                    }
                    is Step.Repeat -> visit(step.steps)
                    is Step.Stop -> Unit
                }
            }
        }
        visit(doc.steps)
        visit(doc.onError)
        return found
    }

    /**
     * True when [next] sends the value only where [old] already did. An address known only at run time ([DYNAMIC]) or a
     * hand-on ([ANYWHERE]) in the new version is never covered: two such routes need not be the same place.
     */
    fun covers(old: Set<String>, next: Set<String>): Boolean =
        DYNAMIC !in next && ANYWHERE !in next && old.containsAll(next)

    /** One text per parameter structure: keys sorted, strings quoted and escaped, so two different steps never read the same. */
    private fun canonical(value: Any?): String = when (value) {
        null -> "null"
        is String -> org.json.JSONObject.quote(value)
        is Map<*, *> -> value.entries.sortedBy { it.key.toString() }
            .joinToString(",", "{", "}") { org.json.JSONObject.quote(it.key.toString()) + ":" + canonical(it.value) }
        is List<*> -> value.joinToString(",", "[", "]") { canonical(it) }
        else -> value.toString()
    }

    /** The domain of a URL text, read from the text alone: what comes before the first `{{` must hold the whole authority. */
    private fun domainOf(url: Any?): String {
        val text = url as? String ?: return DYNAMIC
        val brace = text.indexOf("{{")
        if (brace < 0) return MarketDomains.normalize(text) ?: DYNAMIC
        val prefix = text.substring(0, brace)
        val schemeEnd = prefix.indexOf("://")
        if (schemeEnd < 0) return DYNAMIC
        val authorityEnd = prefix.indexOfAny(charArrayOf('/', '?', '#'), schemeEnd + 3)
        if (authorityEnd < 0) return DYNAMIC
        return MarketDomains.normalize(prefix.substring(0, authorityEnd)) ?: DYNAMIC
    }
}
