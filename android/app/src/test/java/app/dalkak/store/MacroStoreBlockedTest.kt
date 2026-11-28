package app.dalkak.store

import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A macro the market blocked cannot be turned on again: every way of turning it on ends in the store. */
class MacroStoreBlockedTest {
    private val root = Files.createTempDirectory("macro-store-blocked").toFile()
    private val blockedIds = mutableSetOf<String>()
    private val store = MacroStore(root, blocked = { it in blockedIds })

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun yaml(id: String, enabled: Boolean) =
        "dalkak: 1\nid: $id\nname: $id\nversion: 1.0.0\nenabled: $enabled\nwhen:\n  - manual: {}\ndo:\n  - log: {message: x}\n"

    @Test
    fun aBlockedMacroCannotBeSwitchedOn() {
        store.save(yaml("bad", enabled = false))
        blockedIds += "bad"
        assertThrows(IllegalArgumentException::class.java) { store.setEnabled("bad", true) }
        assertFalse(store.load("bad")!!.document.metadata.enabled)
    }

    @Test
    fun aBlockedMacroCannotBeSavedAsOn_NeitherNewNorOverTheOldFile() {
        store.save(yaml("bad", enabled = false))
        blockedIds += "bad"
        assertThrows(IllegalArgumentException::class.java) { store.save(yaml("bad", enabled = true), "bad") }
        assertFalse(store.load("bad")!!.document.metadata.enabled)
        // An edit that keeps it off is fine.
        assertEquals("bad", store.save(yaml("bad", enabled = false).replace("name: bad", "name: renamed"), "bad").document.metadata.id)
    }

    @Test
    fun aBlockedMacroCanBeSwitchedOffAndDeleted() {
        store.save(yaml("bad", enabled = true))
        blockedIds += "bad"
        assertFalse(store.setEnabled("bad", false).document.metadata.enabled)
        assertTrue(store.delete("bad"))
    }

    @Test
    fun aCopyOfAMarketMacroStartsOffAndIsNotBlocked() {
        store.save(yaml("src", enabled = true))
        val copy = store.duplicate("src", "copy", "복사", off = true)
        assertFalse(copy.document.metadata.enabled)
        // An ordinary copy keeps the switch as it was.
        assertTrue(store.duplicate("src", "copy2", "복사2").document.metadata.enabled)
        blockedIds += "src"
        assertTrue(store.setEnabled("copy", true).document.metadata.enabled)
    }

    @Test
    fun otherMacrosAreNotAffected() {
        blockedIds += "bad"
        store.save(yaml("fine", enabled = true))
        assertTrue(store.setEnabled("fine", false).document.metadata.id == "fine")
        assertTrue(store.setEnabled("fine", true).document.metadata.enabled)
    }
}
