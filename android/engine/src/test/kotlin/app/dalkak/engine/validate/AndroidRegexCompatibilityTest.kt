package app.dalkak.engine.validate

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class AndroidRegexCompatibilityTest {
    @Test
    fun scannerDistinguishesQuantifiersAndClassesFromLiteralClosers() {
        assertTrue(hasUnescapedClosingDelimiter("a}"))
        assertTrue(hasUnescapedClosingDelimiter("a]"))
        assertTrue(hasUnescapedClosingDelimiter("[}]"))
        assertTrue(!hasUnescapedClosingDelimiter("[a-z]"))
        assertTrue(!hasUnescapedClosingDelimiter("a{2}"))
        assertTrue(!hasUnescapedClosingDelimiter("\\}\\]"))
    }

    @Test
    fun regexLiteralsDoNotContainUnescapedClosingDelimiters() {
        val android = generateSequence(File(".").absoluteFile) { it.parentFile }
            .first { File(it, "engine/src/main").isDirectory && File(it, "app/src/main").isDirectory }
        val sources = listOf("engine/src/main", "app/src/main")
            .flatMap { File(android, it).walkTopDown().filter { file -> file.isFile && file.extension == "kt" }.toList() }
        val literal = Regex("""Regex\("((?:\\.|[^"\\])*)"\)""")
        val bad = sources.flatMap { file ->
            literal.findAll(file.readText()).mapNotNull { match ->
                val pattern = match.groupValues[1].replace("\\\\", "\\")
                if (hasUnescapedClosingDelimiter(pattern)) "${file.path}: ${match.value}" else null
            }.toList()
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    private fun hasUnescapedClosingDelimiter(pattern: String): Boolean {
        var inClass = false
        var inQuantifier = false
        var index = 0
        while (index < pattern.length) {
            when (pattern[index]) {
                '\\' -> index++
                '[' -> if (!inClass) inClass = true
                ']' -> if (inClass) inClass = false else return true
                '{' -> if (!inClass && pattern.getOrNull(index + 1)?.isDigit() == true) inQuantifier = true
                '}' -> {
                    if (inClass || !inQuantifier) return true
                    inQuantifier = false
                }
            }
            index++
        }
        return false
    }
}
