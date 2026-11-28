package app.dalkak.market

import app.dalkak.engine.market.MarketCheck
import app.dalkak.engine.market.MarketFacts
import app.dalkak.engine.market.MarketRegistry
import app.dalkak.engine.market.MarketVariant
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.Severity
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult
import java.io.IOException
import org.json.JSONObject

/** The public version of a macro as the server stores it (`macro_versions`). [facts] is the server's value, kept as JSON. */
class ServerVersion(val yaml: String, val yamlSha256: String, val facts: JSONObject, val minAppVersion: Int, val changelog: String = "")

/** Why an install did not go on. Everything but [APP_TOO_OLD] and [NEEDS_FULL_BUILD] means "do not install, and report it" (fail closed). */
enum class RefusalReason {
    HASH_MISMATCH, NOT_PARSEABLE, INVALID, CHECK_FAILED, FACTS_MISMATCH, APP_TOO_OLD, NEEDS_FULL_BUILD, REWRITE_MISMATCH,
}

sealed interface InstallCheck {
    class Ready(val plan: InstallPlan) : InstallCheck
    class Refused(val reason: RefusalReason) : InstallCheck
}

/**
 * A verified install: what this device derived from the text it received. The screen shows [facts]; the saved macro is
 * [yamlFor], which is checked to derive the same facts again.
 */
class InstallPlan internal constructor(
    val yaml: String,
    val yamlSha256: String,
    val document: MacroDoc,
    val facts: MarketFacts,
) {
    val wantedId: String get() = document.metadata.id
    val version: String get() = document.metadata.version
    val secretNames: List<String> get() = document.variables.filter { it.secret }.map { it.name }

    /**
     * The text to save under [localId]: the macro with that id and switched off (secret values are empty and an SMS or
     * notification permission is asked when the user turns it on). Null when the written text does not derive the same
     * facts (never expected; then nothing is saved).
     */
    fun yamlFor(localId: String): String? = yamlForUpdate(localId, enabled = false, keep = emptyMap())

    /**
     * The text of an update of [localId]: the new version with the local id, the switch as it is now ([enabled]) and the
     * secret values the user typed ([keep], by variable name; only a secret variable of the new version takes one).
     * The kept values are taken out again for the checks, so what is compared is what the market sent. Null when the
     * written text does not pass them (never expected; then nothing is saved).
     */
    fun yamlForUpdate(localId: String, enabled: Boolean, keep: Map<String, Any?>): String? {
        val merged = document.copy(
            metadata = document.metadata.copy(id = localId, enabled = enabled),
            variables = document.variables.map { if (it.secret && it.name in keep) it.copy(default = keep[it.name]) else it },
        )
        val text = try {
            MacroWriter().write(merged)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val again = (MacroParser().parse(text) as? ParseResult.Success)?.document ?: return null
        val shared = again.copy(variables = again.variables.map { if (it.secret) it.copy(default = null) else it })
        if (MarketCheck.check(shared).isNotEmpty()) return null
        // The structure too, not the facts alone: what was received (parsed again) against what is saved, without id and enabled (positions are not compared by the model).
        val received = (MacroParser().parse(yaml) as? ParseResult.Success)?.document ?: return null
        if (neutral(received) != neutral(shared)) return null
        return text.takeIf { sameMeaning(MarketFacts.derive(shared).toJsonValue(), facts.toJsonValue()) }
    }

    private fun neutral(doc: MacroDoc) = doc.copy(metadata = doc.metadata.copy(id = "", enabled = false))
}

/** SHA-256 of the macro without its id, its switch and its secret values: what stays the same when only those change. */
internal fun coreSha256(doc: MacroDoc): String = sha256Hex(
    MacroWriter().write(
        doc.copy(
            metadata = doc.metadata.copy(id = "core", enabled = false),
            variables = doc.variables.map { if (it.secret) it.copy(default = null) else it },
        ),
    ),
)

object InstallVerifier {
    /**
     * The install checks of market design section 6, in this order: the text's SHA-256 against the server's, the version
     * of the registry this app has against what the macro needs, the parser and validator, the market check, and the
     * facts this device derives against the server's (by meaning: JSON key order does not matter).
     */
    fun verify(version: ServerVersion, isFullBuild: Boolean): InstallCheck {
        if (!sha256Hex(version.yaml).equals(version.yamlSha256, ignoreCase = true)) return refuse(RefusalReason.HASH_MISMATCH)
        // Before parsing: an older app may not know the macro's types and would say "report it" for what is only an old app.
        if (version.minAppVersion > MarketRegistry.VERSION) return refuse(RefusalReason.APP_TOO_OLD)
        val document = when (val parsed = MacroParser().parse(version.yaml)) {
            is ParseResult.Success -> parsed.document
            else -> return refuse(RefusalReason.NOT_PARSEABLE)
        }
        if (MacroValidator.validate(document).any { it.severity == Severity.ERROR }) return refuse(RefusalReason.INVALID)
        if (MarketCheck.check(document).isNotEmpty()) return refuse(RefusalReason.CHECK_FAILED)
        val facts = MarketFacts.derive(document)
        if (!sameMeaning(facts.toJsonValue(), jsonToKotlin(version.facts))) return refuse(RefusalReason.FACTS_MISMATCH)
        if (facts.variant == MarketVariant.FULL && !isFullBuild) return refuse(RefusalReason.NEEDS_FULL_BUILD)
        return InstallCheck.Ready(InstallPlan(version.yaml, version.yamlSha256.lowercase(), document, facts))
    }

    private fun refuse(reason: RefusalReason) = InstallCheck.Refused(reason)
}

/** The local id for a new macro: [wanted] when no file, link or pending deletion holds it, else `wanted-2`, `wanted-3`, ... The only place an installed macro's id changes. */
fun chooseLocalId(wanted: String, taken: Set<String>): String {
    if (wanted !in taken) return wanted
    var number = 2
    while (true) {
        val suffix = "-$number"
        val candidate = wanted.take(MAX_ID - suffix.length).trimEnd('-') + suffix
        if (candidate !in taken) return candidate
        number++
    }
}

private const val MAX_ID = 64

sealed interface InstallOutcome {
    class Done(val localId: String, val name: String, val secretNames: List<String>, val registered: Boolean) : InstallOutcome
    class Failed(val code: String) : InstallOutcome
}

/** What the install needs from the app: the macro files. */
interface InstallHost {
    /** Ids a new macro may not take: files, links, ledger deletions, unreadable files. Null when that cannot be told (nothing is installed then). */
    suspend fun takenIds(): Set<String>?

    /** Saves the YAML of [localId]; false when it could not be saved. */
    suspend fun saveNew(localId: String, yaml: String): Boolean
    suspend fun delete(localId: String)
}

/** Saves a verified macro and registers the install with the server (market design section 6, install 3 and 4). */
class MarketInstaller(
    private val server: SyncServer,
    private val links: MarketLinks,
    private val deviceHash: () -> String,
    private val host: InstallHost,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun install(listing: MarketListing, plan: InstallPlan): InstallOutcome {
        val taken = host.takenIds() ?: return InstallOutcome.Failed(FAILED_SAVE)
        val localId = chooseLocalId(plan.wantedId, taken + links.all().keys + links.unreadableIds)
        val yaml = plan.yamlFor(localId) ?: return InstallOutcome.Failed(RefusalReason.REWRITE_MISMATCH.name)
        if (!host.saveNew(localId, yaml)) return InstallOutcome.Failed(FAILED_SAVE)
        val now = clock()
        val link = MarketLink(
            macroId = listing.id, slug = listing.slug, title = listing.title, version = plan.version, installId = null,
            yamlSha256 = plan.yamlSha256, installedAtMs = now, risk = plan.facts.risk.name.lowercase(), reportedUntilMs = now,
            serverStatus = ServerStatus.PUBLISHED, publishedVersion = plan.version, lastSyncedAtMs = now,
            savedSha256 = sha256Hex(yaml), coreSha256 = (MacroParser().parse(yaml) as? ParseResult.Success)?.document?.let(::coreSha256),
        )
        try {
            links.put(localId, link)
        } catch (_: IOException) {
            // Without its link the macro would run as the user's own: it is not left behind.
            host.delete(localId)
            return InstallOutcome.Failed(FAILED_SAVE)
        }
        // If the server cannot be told now, the macro stays (off) and the link says "waiting"; the next sync tries again.
        val registered = try {
            val installId = server.install(listing.id, plan.version, deviceHash())
            links.registered(localId, installId, userIdOrNull())
            true
        } catch (_: MarketException) {
            false
        } catch (_: IOException) {
            false
        }
        return InstallOutcome.Done(localId, plan.document.metadata.name, plan.secretNames, registered)
    }

    private fun userIdOrNull(): String? = try {
        server.userId()
    } catch (_: MarketException) {
        null
    }

    companion object {
        const val FAILED_SAVE = "SAVE_FAILED"
    }
}
