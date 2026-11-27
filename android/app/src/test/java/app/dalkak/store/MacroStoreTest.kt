package app.dalkak.store

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MacroStoreTest {
    @Test
    fun savingANewMacroWithATakenIdFailsAndKeepsTheOldFile() {
        val root = Files.createTempDirectory("macro-store-taken").toFile()
        try {
            val store = MacroStore(root)
            val original = yaml("taken", "원래 매크로")
            store.save(original)
            assertThrows(IllegalArgumentException::class.java) { store.save(yaml("taken", "덮어쓰기 시도"), null) }
            assertEquals(original, root.resolve("taken.yaml").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun saveLoadAtomicReplaceDeleteAndDuplicate() {
        val root = Files.createTempDirectory("macro-store").toFile()
        try {
            val store = MacroStore(root)
            val first = yaml("sample", "첫 매크로")
            assertEquals(first, store.save(first).yaml)
            assertEquals(first, store.load("sample")?.yaml)

            val changed = yaml("sample", "바뀐 이름")
            assertEquals(changed, store.save(changed, "sample").yaml)
            assertEquals(changed, root.resolve("sample.yaml").readText())
            assertThrows(IllegalArgumentException::class.java) { store.save("invalid: [", "sample") }
            assertEquals(changed, root.resolve("sample.yaml").readText())

            val renamed = yaml("renamed", "바뀐 이름")
            assertThrows(IllegalArgumentException::class.java) { store.save(renamed, "sample") }
            assertEquals(changed, store.load("sample")?.yaml)
            assertNull(store.load("renamed"))

            val copy = store.duplicate("sample", "sample-copy", "복제한 이름")
            assertEquals("sample-copy", copy.document.metadata.id)
            assertEquals("복제한 이름", copy.document.metadata.name)
            assertEquals(2, store.list().size)
            assertThrows(IllegalArgumentException::class.java) { store.save(yaml("sample-copy", "충돌")) }
            assertTrue(store.delete("sample-copy"))
            assertNull(store.load("sample-copy"))
            assertFalse(root.listFiles().orEmpty().any { it.extension == "tmp" })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsDirectoryTraversalEmptyAndCaseVariantIds() {
        val root = Files.createTempDirectory("macro-store").toFile()
        try {
            val store = MacroStore(root)
            store.save(yaml("sample", "기존 매크로"))
            for (id in listOf("../x", "a/b", "", "SAMPLE")) {
                assertThrows(IllegalArgumentException::class.java) { store.save(yaml(id, "잘못된 id")) }
            }
            assertEquals(listOf("sample.yaml"), root.listFiles().orEmpty().map { it.name })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun listSkipsInvalidFilesAndEnableTogglePreservesCode() {
        val root = Files.createTempDirectory("macro-store").toFile()
        try {
            val store = MacroStore(root)
            val source = "# 내 주석\n${yaml("sample", "수동 매크로").replace("enabled: true", "enabled: true # 유지할 주석")}"
            store.save(source)
            root.resolve("broken.yaml").writeText("enabled: [")
            root.resolve("mismatch.yaml").writeText(yaml("other", "다른 이름"))

            assertEquals(listOf("sample"), store.list().map { it.document.metadata.id })
            val disabled = store.setEnabled("sample", false)
            assertFalse(disabled.document.metadata.enabled)
            assertTrue(disabled.yaml.startsWith("# 내 주석\n"))
            assertTrue(disabled.yaml.contains("enabled: false # 유지할 주석"))
            assertTrue(store.setEnabled("sample", true).document.metadata.enabled)
            assertNotNull(store.load("sample"))

            val flow = "{dalkak: 1, id: flow, name: 흐름, version: 1.0.0, enabled: true, when: [{manual: {}}], do: [{log: {message: hi}}]}"
            store.save(flow)
            assertTrue(store.setEnabled("flow", false).yaml.contains("enabled: false,"))

            val withoutEnabled = yaml("default-on", "기본 켜짐").replace("enabled: true\n", "")
            store.save("---\n$withoutEnabled")
            assertFalse(store.setEnabled("default-on", false).document.metadata.enabled)

            root.resolve("huge.yaml").writeText("x".repeat(256 * 1024 + 1))
            assertNull(store.load("huge"))
            assertEquals(3, store.list().size)
            assertTrue("huge" in store.idsOnDisk()!!)
            assertTrue("broken" in store.idsOnDisk()!!)

            // A directory that cannot be listed is "unknown", never "no macros":
            // orphan cleanup deletes run records for every id missing from this set.
            val vanishing = root.resolve("vanishing")
            val unreadable = MacroStore(vanishing)
            assertEquals(emptySet<String>(), unreadable.idsOnDisk())
            assertTrue(vanishing.deleteRecursively())
            vanishing.writeText("no longer a directory")
            assertNull(unreadable.idsOnDisk())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aFolderThatListsNamesButRefusesLookupsKeepsItsMacrosAsUnknownNotAbsent() {
        val root = Files.createTempDirectory("macros").toFile()
        try {
            val store = MacroStore(root)
            store.save(yaml("kept", "남아 있음"))
            // Names can be listed, but no file inside can be looked at (no search permission on the folder).
            root.setExecutable(false)
            try {
                org.junit.Assume.assumeTrue("cannot make the folder untraversable here",
                    root.list()?.isNotEmpty() == true && runCatching { root.resolve("kept.yaml").readText() }.isFailure)
                // The id is there; reading it is "unknown" (unreadable), never "missing".
                assertEquals(setOf("kept"), store.idsOnDisk())
                assertTrue(store.loadResult("kept") is LoadResult.Broken)
                assertEquals(BrokenReason.UNREADABLE, (store.loadResult("kept") as LoadResult.Broken).broken.reason)
                assertEquals(listOf("kept"), store.listAll().broken.map { it.id })
                // Not free for a new macro, and a delete that cannot look at it fails instead of saying "not there".
                assertThrows(IllegalArgumentException::class.java) { store.save(yaml("kept", "덮어쓰기"), null) }
                assertThrows(java.io.IOException::class.java) { store.delete("kept") }
            } finally {
                root.setExecutable(true)
            }
            assertNotNull(store.load("kept"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aFolderThatCannotBeListedIsAnErrorNotAnEmptyListing() {
        val root = Files.createTempDirectory("macros").toFile()
        try {
            val store = MacroStore(root)
            store.save(yaml("kept", "남아 있음"))
            root.setReadable(false)
            try {
                org.junit.Assume.assumeTrue("cannot make the folder unlistable here", root.list() == null)
                assertNull(store.idsOnDisk())
                assertThrows(java.io.IOException::class.java) { store.listAll() }
            } finally {
                root.setReadable(true)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aListingWithoutDeletedIdsKeepsOnlyTheOthersWhateverTheirFilesStillSay() {
        val root = Files.createTempDirectory("macros").toFile()
        try {
            val store = MacroStore(root)
            store.save(yaml("alive", "살아 있음"))
            store.save(yaml("going", "지우는 중"))
            root.resolve("broken-going.yaml").writeText("not: [valid")
            root.resolve("broken-kept.yaml").writeText("not: [valid")
            val listing = store.listAll().without { it == "going" || it == "broken-going" }
            assertEquals(listOf("alive"), listing.macros.map { it.document.metadata.id })
            assertEquals(listOf("broken-kept"), listing.broken.map { it.id })
        } finally {
            root.deleteRecursively()
        }
    }

    private fun yaml(id: String, name: String) = """
        dalkak: 1
        id: $id
        name: $name
        version: 1.0.0
        enabled: true
        when:
          - manual: {}
        do:
          - log: { message: 준비됐어요 }
    """.trimIndent() + "\n"
}
