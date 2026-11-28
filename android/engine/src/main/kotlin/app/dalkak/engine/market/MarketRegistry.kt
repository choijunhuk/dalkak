package app.dalkak.engine.market

import app.dalkak.engine.registry.Registry
import java.security.MessageDigest

/**
 * The part of the registry that decides what the market shows (type ids, parameters, permissions, risk, variants),
 * exported to `registry.json` so the server derives facts from the same table.
 *
 * [VERSION] is a number a person bumps, because `min_app_version` compares it ("this app's registry is older than
 * the one this macro needs"). [CONTENT_HASH] pins the exported content: a registry change that does not also move
 * both constants fails `MarketRegistryTest`, so the version cannot be forgotten.
 */
object MarketRegistry {
    const val VERSION = 1
    const val CONTENT_HASH = "42259c1977c251444c13857c6b346953a4a1a6b4915fdb646bfc8562feaa7c32"

    fun definitionsJson(): List<Map<String, Any?>> = Registry.definitions
        .sortedWith(compareBy({ it.kind.name }, { it.id }))
        .map { definition ->
            linkedMapOf(
                "id" to definition.id,
                "kind" to definition.kind.name.lowercase(),
                "risk" to definition.risk.name.lowercase(),
                "permissions" to definition.permissions.sorted(),
                "variants" to definition.variants.map { it.name.lowercase() }.sorted(),
                "parameters" to definition.parameters.map { spec ->
                    linkedMapOf(
                        "name" to spec.name,
                        "type" to spec.type.name.lowercase(),
                        "required" to spec.required,
                        "default" to spec.default,
                        "permissions" to spec.permissions.sorted(),
                    )
                },
            )
        }

    fun contentHash(): String =
        MessageDigest.getInstance("SHA-256").digest(MarketJson.write(definitionsJson()).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "registryVersion" to VERSION,
        "contentHash" to contentHash(),
        "definitions" to definitionsJson(),
    )
}
