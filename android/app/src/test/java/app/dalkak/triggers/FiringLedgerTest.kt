package app.dalkak.triggers

import app.dalkak.engine.run.RunStatus
import app.dalkak.runtime.MemoryLedgerFile
import app.dalkak.store.RunKind
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The transitions of the ledger and the one-write rule. */
class FiringLedgerTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun firing(id: String, macroId: String = "m", stage: Stage = Stage.ARRIVED, generation: Long = 0, outcome: Outcome? = null) =
        Firing(id, macroId, generation, "1.0.0", "power.connected", null, stage, 1_000L, "s", outcome = outcome)

    private val missed = Outcome(RunKind.MISSED, RunStatus.FAILED, 5L, 5L, "missed")

    private val slot = AlarmSlot("m#0", "m", 0, "rev", "1.0.0", "time.at", 8, 30, 0L, 9_000L, "next-id", true)

    @Test
    fun aFiringMovesForwardOnlyAndEveryStepBackOrRepeatIsRefused() {
        val start = LedgerState().accept(firing("a"))!!
        val queued = start.advance("a", Stage.QUEUED)!!
        assertNull(queued.advance("a", Stage.QUEUED))
        val running = queued.advance("a", Stage.RUNNING, "hash")!!
        assertEquals("hash", running.firings.getValue("a").yamlHash)
        assertNull(running.advance("a", Stage.QUEUED))
        assertNull(running.advance("a", Stage.RUNNING))
        assertNull(running.advance("absent", Stage.QUEUED))
        val done = running.finish("a", missed)!!
        assertEquals(Stage.DONE, done.firings.getValue("a").stage)
        assertNull(done.finish("a", missed))
        assertNull(done.advance("a", Stage.RUNNING))
        assertTrue(done.remove("a")!!.firings.isEmpty())
        assertNull(LedgerState().remove("a"))
    }

    @Test
    fun anIdThatIsThereAlreadyIsNotAcceptedAgainAndTheFirstStays() {
        val once = LedgerState().accept(firing("a"))!!.advance("a", Stage.RUNNING)!!
        // A second submission of the same id (a boot retry, a repeated delivery) changes nothing: RUNNING stays RUNNING.
        assertNull(once.accept(firing("a")))
        assertEquals(Stage.RUNNING, once.firings.getValue("a").stage)
    }

    @Test
    fun aDeletedMacroKeepsOnlyItsRunningFiringWhichThenLeavesWithoutARecord() {
        val state = LedgerState(slots = mapOf(slot.key to slot))
            .accept(firing("waiting"))!!
            .accept(firing("running"))!!.advance("running", Stage.RUNNING)!!
            .accept(firing("done", stage = Stage.DONE, outcome = missed))!!
            .accept(firing("other", macroId = "n"))!!
        val forgotten = state.forgetMacro("m", "s")
        assertTrue(forgotten.slots.isEmpty())
        assertEquals(setOf("running", "other"), forgotten.firings.keys)
        assertTrue(forgotten.firings.getValue("running").orphaned)
        assertEquals(1L, forgotten.generation("m"))
        // The run cannot go back to an earlier stage, and its end takes it out instead of writing an outcome.
        assertNull(forgotten.advance("running", Stage.RUNNING))
        assertEquals(setOf("other"), forgotten.finish("running", missed)!!.firings.keys)
        // A firing made from a plan of the old generation is refused; the new generation is accepted.
        assertNull(forgotten.accept(firing("late", generation = 0)))
        assertNotNull(forgotten.accept(firing("new", generation = 1)))
    }

    @Test
    fun aWriteThatFailsChangesNeitherMemoryNorDisk() {
        val file = MemoryLedgerFile()
        val ledger = FiringLedger(file)
        assertEquals(FiringLedger.Load.LOADED, ledger.load())
        ledger.transact({ it.accept(firing("a"))!! to Unit })
        val before = ledger.current()
        val text = file.text
        file.failWrite = true
        var committed = false
        assertThrows(IOException::class.java) {
            ledger.transact({ it.advance("a", Stage.RUNNING)!! to Unit }) { _, _ -> committed = true }
        }
        assertSame(before, ledger.current())
        assertEquals(text, file.text)
        assertEquals(false, committed)
        // A transition that changes nothing writes nothing (and so cannot fail).
        assertEquals(false, ledger.transact({ (it.accept(firing("a")) ?: it) to false }))
        file.failWrite = false
        ledger.transact({ it.advance("a", Stage.RUNNING)!! to Unit })
        assertEquals(ledger.current(), LedgerJson.decode(file.text!!))
    }

    @Test
    fun theFileIsReadOnceWithThreeOutcomes() {
        // Confirmed absent: an empty ledger.
        assertEquals(FiringLedger.Load.LOADED, FiringLedger(MemoryLedgerFile()).load())
        // Cannot be read: unknown, no transaction, and the next call reads again.
        val unreadable = MemoryLedgerFile(LedgerJson.encode(LedgerState(bootCount = 3))).apply { failRead = true }
        val held = FiringLedger(unreadable)
        assertEquals(FiringLedger.Load.UNKNOWN, held.load())
        assertNull(held.current())
        assertThrows(LedgerReadException::class.java) { held.transact({ it to Unit }) }
        unreadable.failRead = false
        assertEquals(FiringLedger.Load.LOADED, held.load())
        assertEquals(3, held.current()!!.bootCount)
        assertEquals(FiringLedger.Load.KNOWN, held.load())
        // Read to the end and not a ledger: put aside once, an empty ledger marked damaged.
        val broken = MemoryLedgerFile("{ not a ledger")
        val damaged = FiringLedger(broken) { 77L }
        assertEquals(FiringLedger.Load.LOADED_AFTER_DAMAGE, damaged.load())
        assertEquals("{ not a ledger", broken.aside)
        assertEquals(77L, damaged.current()!!.damagedAtMillis)
        assertEquals(damaged.current(), LedgerJson.decode(broken.text!!))
        // Damaged and cannot be put aside: unknown, and the file is left as it is (no loop, no overwrite).
        val stuck = MemoryLedgerFile("[]").apply { failPutAside = true }
        assertEquals(FiringLedger.Load.UNKNOWN, FiringLedger(stuck).load())
        assertEquals("[]", stuck.text)
    }

    @Test
    fun fieldValuesOutOfRangeMakeTheWholeFileDamaged() {
        val good = LedgerJson.encode(LedgerState(slots = mapOf(slot.key to slot)).accept(firing("a"))!!)
        assertEquals(1, LedgerJson.decode(good).firings.size)
        listOf(
            good.replace("\"hour\":8", "\"hour\":25"),
            good.replace("\"stage\":\"ARRIVED\"", "\"stage\":\"LATER\""),
            good.replace("\"key\":\"m#0\"", "\"key\":\"x#9\""),
            good.replace("\"version\":1", "\"version\":2"),
            good.replace("\"id\":\"a\"", "\"id\":\"../a\""),
            // A done firing without its outcome cannot be finished.
            good.replace("\"stage\":\"ARRIVED\"", "\"stage\":\"DONE\""),
        ).forEach { text ->
            val file = MemoryLedgerFile(text)
            assertEquals(text, FiringLedger.Load.LOADED_AFTER_DAMAGE, FiringLedger(file).load())
        }
    }

    @Test
    fun theDiskFileTellsAbsentFromUnreadableAndPutsADamagedFileAside() {
        val dir = temporary.newFolder()
        val file = DiskLedgerFile(dir)
        assertNull(file.read())
        file.write("{}")
        assertEquals("{}", file.read())
        file.putAside()
        assertNull(file.read())
        assertEquals("{}", File(dir, "ledger.broken.json").readText())
        file.write("{}")
        val onDisk = File(dir, "ledger.json")
        onDisk.setReadable(false)
        try {
            org.junit.Assume.assumeTrue("cannot make the file unreadable here", runCatching { onDisk.readText() }.isFailure)
            assertThrows(LedgerReadException::class.java) { file.read() }
        } finally {
            onDisk.setReadable(true)
        }
    }

    @Test
    fun aDeletionInProgressStopsEverythingOfTheMacroAndOnlyItsEndClearsTheMark() {
        val state = LedgerState(slots = mapOf(slot.key to slot)).accept(firing("waiting"))!!
        val deleting = state.beginDeletion("m")
        // Nothing new is accepted, nothing starts; the firing that waits stays as it is.
        assertNull(deleting.accept(firing("new")))
        assertNull(deleting.advance("waiting", Stage.QUEUED))
        assertEquals(setOf("waiting"), deleting.firings.keys)
        // Beginning again changes nothing. The mark stays through everything else a firing can do.
        assertEquals(deleting, deleting.beginDeletion("m"))
        assertEquals(setOf("m"), deleting.remove("waiting")!!.deleting.keys)
        // Ended: one transition takes slots and firings, moves the generation on and ends the deletion.
        val ended = deleting.forgetMacro("m", "s")
        assertTrue(ended.deleting.isEmpty() && ended.slots.isEmpty() && ended.firings.isEmpty())
        assertEquals(1L, ended.generation("m"))
    }

    @Test
    fun theVersionThatRunsIsWrittenWithRunning() {
        val running = LedgerState().accept(firing("a"))!!.advance("a", Stage.RUNNING, "h2", "2.0.0")!!
        assertEquals("2.0.0", running.firings.getValue("a").macroVersion)
        assertEquals("h2", running.firings.getValue("a").yamlHash)
    }

    @Test
    fun aMacroIdTheRecordStoreCannotTakeIsNeverAccepted() {
        assertThrows(IllegalArgumentException::class.java) { LedgerState().accept(firing("a", macroId = "m".repeat(65))) }
    }

    @Test
    fun generationsOfMacrosThatAreGoneAreDroppedAtAStart() {
        val state = LedgerState(generations = mapOf("gone" to 3L, "kept" to 2L, "busy" to 1L)).accept(firing("f", macroId = "busy", generation = 1L))!!
        val pruned = state.pruneGenerations(setOf("kept"))!!
        assertEquals(mapOf("kept" to 2L, "busy" to 1L), pruned.generations)
        assertNull(pruned.pruneGenerations(setOf("kept")))
    }

    @Test
    fun aLedgerFolderThatCannotBeMadeIsFoundByTheReadAndTheDamageIsSeenAfterARestart() {
        val dir = temporary.newFolder()
        // A file where the folder should be: making the file object must not throw; the write fails later instead.
        val blocked = File(dir, "blocked").apply { writeText("x") }
        val ledger = FiringLedger(DiskLedgerFile(File(blocked, "ledger")))
        assertTrue(ledger.load() != FiringLedger.Load.KNOWN)
        assertThrows(IOException::class.java) { ledger.transact({ it.copy(bootCount = 1) to Unit }) }
        // A damaged file put aside, and the new empty ledger could not be written: the file put aside still tells.
        val folder = File(dir, "ledger").apply { mkdirs() }
        File(folder, "ledger.json").writeText("{ broken")
        val file = object : LedgerFile by DiskLedgerFile(folder) {
            override fun write(text: String) = throw IOException("full")
        }
        assertEquals(FiringLedger.Load.LOADED_AFTER_DAMAGE, FiringLedger(file).load())
        val restarted = FiringLedger(DiskLedgerFile(folder))
        assertEquals(FiringLedger.Load.LOADED, restarted.load())
        assertNull(restarted.current()!!.damagedAtMillis)
        assertTrue(System.currentTimeMillis() - restarted.damagedAtMillis()!! < 60_000L)
    }
}
