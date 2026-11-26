package app.dalkak.store

import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrokenFilesAndKindTest {
    private fun yaml(id: String) = "dalkak: 1\nid: $id\nname: $id\nversion: 1.0.0\nwhen: [{manual: {}}]\ndo: [{log: {message: hi}}]\n"

    @Test
    fun listAllReturnsFilesThatCannotRunWithTheirReasonAndText() {
        val root = Files.createTempDirectory("macro-store").toFile()
        try {
            val store = MacroStore(root)
            store.save(yaml("fine"))
            root.resolve("syntax.yaml").writeText("dalkak: 1\nname: [oops\n")
            root.resolve("mismatch.yaml").writeText(yaml("other"))
            root.resolve("invalid.yaml").writeText(yaml("invalid").replace("log: {message: hi}", "no.such.action: {}"))
            root.resolve("huge.yaml").writeText("x".repeat(256 * 1024 + 1))
            root.resolve("Bad Name.yaml").writeText("x")

            val listing = store.listAll()
            assertEquals(listOf("fine"), listing.macros.map { it.document.metadata.id })
            val broken = listing.broken.associateBy { it.id }
            assertEquals(setOf("syntax", "mismatch", "invalid", "huge"), broken.keys)
            assertEquals(BrokenReason.NOT_PARSEABLE, broken.getValue("syntax").reason)
            assertTrue(broken.getValue("syntax").yaml!!.startsWith("dalkak: 1"))
            assertTrue(broken.getValue("syntax").detail!!.contains("행"))
            assertEquals(BrokenReason.ID_MISMATCH, broken.getValue("mismatch").reason)
            assertEquals(BrokenReason.INVALID, broken.getValue("invalid").reason)
            assertEquals(BrokenReason.TOO_LARGE, broken.getValue("huge").reason)
            assertNull(broken.getValue("huge").yaml)
            // list() keeps its old meaning: only what can run.
            assertEquals(listOf("fine"), store.list().map { it.document.metadata.id })
            assertTrue(store.loadResult("syntax") is LoadResult.Broken)
            assertTrue(store.loadResult("fine") is LoadResult.Loaded)
            assertTrue(store.loadResult("absent") is LoadResult.Missing)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aFileThatCannotRunCanBeFixedBySavingOverIt() {
        val root = Files.createTempDirectory("macro-store").toFile()
        try {
            val store = MacroStore(root)
            root.resolve("fixme.yaml").writeText("dalkak: 1\nname: [oops\n")
            assertTrue(store.listAll().macros.isEmpty())
            val fixed = store.save(yaml("fixme"), previousId = "fixme")
            assertEquals("fixme", fixed.document.metadata.id)
            val listing = store.listAll()
            assertEquals(listOf("fixme"), listing.macros.map { it.document.metadata.id })
            assertTrue(listing.broken.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun savingOverAFileThatDoesNotExistIsStillRefused() {
        val root = Files.createTempDirectory("macro-store").toFile()
        try {
            val failure = runCatching { MacroStore(root).save(yaml("ghost"), previousId = "ghost") }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun theKindOfARecordSurvivesSaveAndLoadAndOldRecordsAreNormal() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            val start = Instant.parse("2026-11-27T01:00:00Z")
            fun record(id: String, at: Instant) =
                RunRecord(id, "m", "1.0.0", "time.at", at, at, RunStatus.FAILED, emptyList(), false, "message")
            store.save(record("r-normal", start), null)
            store.save(record("r-int", start.plusSeconds(1)), "hash", RunKind.INTERRUPTED)
            store.save(record("r-miss", start.plusSeconds(2)), null, RunKind.MISSED)

            assertEquals(RunKind.NORMAL, store.load("m", "r-normal")!!.kind)
            assertEquals(RunKind.INTERRUPTED, store.load("m", "r-int")!!.kind)
            assertEquals("hash", store.load("m", "r-int")!!.yamlHash)
            assertEquals(
                mapOf("r-normal" to RunKind.NORMAL, "r-int" to RunKind.INTERRUPTED, "r-miss" to RunKind.MISSED),
                store.listSummaries("m").associate { it.id to it.kind },
            )
            // A new store over the same folder (the next start) reads the same kinds.
            assertEquals(RunKind.MISSED, JsonRunStore(root).listSummaries("m").first { it.id == "r-miss" }.kind)
            assertEquals(
                listOf("r-miss", "r-int"),
                store.listSystemIssuesSince("m", start.minusSeconds(60)).map { it.id },
            )
            assertEquals(listOf("r-miss"), store.listSystemIssuesSince("m", start.plusSeconds(2)).map { it.id })
        } finally {
            root.deleteRecursively()
        }
    }
}
