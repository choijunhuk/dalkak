package app.dalkak.engine.yaml

import app.dalkak.engine.registry.ParameterType
import app.dalkak.engine.validate.MacroValidator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A variable's `default` can hold a secret, and the user can write anything there in the code tab,
 * including a default of the wrong type or a malformed one. No parser or validator diagnostic
 * (message, path, detail) may carry what the default holds. [MacroWriter.write] is not checked on
 * purpose: the saved YAML is the storage format and must contain the value.
 */
class SecretDefaultLeakTest {
    private val marker = "DEMO_ONLY_9731"

    private val types = (ParameterType.entries.map { it.name.lowercase() } +
        listOf("string", "integer", "number", "boolean", "list", "map", "String", "no_such_type")).distinct()

    private val shapes = mapOf(
        "scalar" to marker,
        "quoted" to "\"$marker\"",
        "list" to "[a, $marker]",
        "map value" to "{k: $marker}",
        "map key" to "{$marker: 1}",
        "duplicate key" to "{$marker: 1, $marker: 2}",
        "nested duplicate key" to "[{k: {$marker: 1, $marker: 2}}]",
        "bad number under key" to "{$marker: 99999999999999999999}",
        "tagged" to "!!binary $marker",
        "tagged map key" to "{!!set $marker: 1}",
        "undefined alias" to "*$marker",
        "undefined alias in list" to "[*$marker]",
        "undefined alias in map" to "{k: *$marker}",
        "unknown tag handle" to "!$marker!item x",
        "unknown escape" to "\"$marker\\q\"",
    )

    private fun text(type: String, default: String, secretFirst: Boolean): String {
        val body = if (secretFirst) "{secret: true, default: $default, type: $type}" else "{type: $type, default: $default, secret: true}"
        return "dalkak: 1\nid: sample\nname: S\nversion: 1.0.0\nvars:\n  demo: $body\nwhen: [{manual: {}}]\ndo:\n  - log: {message: hi}\n"
    }

    @Test
    fun noDiagnosticCarriesASecretDefault() {
        var checked = 0
        for (type in types) for ((shape, default) in shapes) for (secretFirst in listOf(true, false)) {
            val label = "$type / $shape / secretFirst=$secretFirst"
            val source = text(type, default, secretFirst)
            val seen = mutableListOf<String>()
            when (val parsed = MacroParser().parse(source)) {
                is ParseResult.Failure -> parsed.errors.forEach { seen += listOf(it.message, it.path) }
                is ParseResult.Success -> MacroValidator.validate(parsed.document).forEach {
                    seen += listOfNotNull(it.message, it.path, it.detail)
                }
            }
            MacroValidator.validate(source).forEach { seen += listOfNotNull(it.message, it.path, it.detail) }
            assertTrue(seen.none { marker in it }, "$label: $seen")
            checked++
        }
        assertEquals(types.size * shapes.size * 2, checked)
    }

    @Test
    fun aDuplicateKeyInADefaultIsReportedWithoutTheKeyAtTheDefaultsPath() {
        for (secretFirst in listOf(true, false)) {
            val failure = MacroParser().parse(text("map", "{$marker: 1, $marker: 2}", secretFirst)) as ParseResult.Failure
            val error = failure.errors.single()
            assertEquals("vars.demo.default", error.path)
            assertFalse(marker in error.message)
            assertEquals(6, error.line)
        }
    }

    @Test
    fun otherDuplicateKeysStillNameTheKey() {
        val source = "dalkak: 1\nid: s\nname: S\nname: T\nversion: 1.0.0\nwhen: [{manual: {}}]\ndo:\n  - log: {message: hi}\n"
        val failure = MacroParser().parse(source) as ParseResult.Failure
        assertTrue(failure.errors.any { it.message == "중복된 키 'name'입니다" && it.path == "name" })
    }
}
