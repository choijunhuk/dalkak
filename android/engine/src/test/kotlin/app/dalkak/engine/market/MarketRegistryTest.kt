package app.dalkak.engine.market

import app.dalkak.engine.registry.Registry
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import kotlin.test.Test
import kotlin.test.assertEquals

class MarketRegistryTest {
    @Test
    fun registryChangeMustBumpTheVersionAndTheHash() {
        assertEquals(
            MarketRegistry.CONTENT_HASH, MarketRegistry.contentHash(),
            "The registry content the market exports changed. Bump MarketRegistry.VERSION and set CONTENT_HASH to the new hash.",
        )
    }

    @Test
    fun exportedRegistryIsValidJsonWithEveryDefinition() {
        @Suppress("UNCHECKED_CAST")
        val exported = Load(LoadSettings.builder().build()).loadFromString(MarketJson.write(MarketRegistry.toJson())) as Map<String, Any?>
        assertEquals(MarketRegistry.VERSION, exported["registryVersion"])
        assertEquals(MarketRegistry.contentHash(), exported["contentHash"])
        val definitions = exported["definitions"] as List<*>
        assertEquals(Registry.definitions.size, definitions.size)
        val sms = definitions.map { it as Map<*, *> }.first { it["id"] == "sms.send" }
        assertEquals(listOf("full"), sms["variants"])
        assertEquals("high", sms["risk"])
        assertEquals(listOf("android.permission.SEND_SMS"), sms["permissions"])
    }
}
