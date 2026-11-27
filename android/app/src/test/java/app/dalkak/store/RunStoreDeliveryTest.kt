package app.dalkak.store

import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.outbox.DeliveryResult
import app.dalkak.outbox.DeliveryState
import app.dalkak.outbox.DeliveryStore
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The results of queued requests live in the run folder, next to the records. */
class RunStoreDeliveryTest {
    @get:Rule val temporary = TemporaryFolder()

    private val runs get() = File(temporary.root, "runs")

    private fun record(id: String, at: Long = 1_000L) = RunRecord(
        id, "deposit", "1.0.0", "manual", Instant.ofEpochMilli(at), Instant.ofEpochMilli(at + 1), RunStatus.SUCCESS, emptyList(), false, null,
    )

    private fun result(run: String, id: String, state: DeliveryState = DeliveryState.DELIVERED, at: Long = 10L) = DeliveryResult(
        id, "deposit", run, "do[0]", "POST", "example.com", state, if (state == DeliveryState.DELIVERED) 200 else null, null, 1, 0L, at,
    )

    private fun deliveryFiles() = File(runs, "deposit").listFiles { f -> f.name.endsWith(".delivery.json") }.orEmpty().map { it.name }.sorted()

    @Test
    fun resultsAreReadBackPerRunAndNeverShowUpAsRecords() {
        val store = JsonRunStore(runs)
        val deliveries = DeliveryStore(runs)
        deliveries.write(result("run-1", "a"))
        deliveries.write(result("run-1", "b", DeliveryState.FAILED, at = 20L))
        deliveries.write(result("run-2", "c"))
        store.save(record("run-1"), null)
        assertEquals(listOf("a", "b"), deliveries.forRun("deposit", "run-1").map { it.id })
        assertEquals(listOf("b"), deliveries.failed(listOf("deposit")).map { it.id })
        assertEquals(listOf("run-1"), store.history("deposit", 0, 10).records.map { it.id })
        // A restart reads the folder again (reconcile) and leaves the results alone.
        JsonRunStore(runs)
        assertEquals(3, deliveryFiles().size)
    }

    @Test
    fun deletingTheMacroTakesTheResultsWithItsRecords() {
        val store = JsonRunStore(runs)
        store.save(record("run-1"), null)
        DeliveryStore(runs).write(result("run-1", "a"))
        store.deleteMacro("deposit")
        assertFalse(File(runs, "deposit").exists())
    }

    @Test
    fun resultsOfRunsWhoseRecordIsGoneAreRemovedUnlessTheyAreNewOrTheRunIsStillInTheLedger() {
        val protectedRuns = setOf("run-ledger")
        val store = JsonRunStore(runs, protect = { { it in protectedRuns } })
        val deliveries = DeliveryStore(runs)
        store.save(record("run-kept", at = 1_000L), null)
        listOf("run-kept", "run-old", "run-ledger", "run-new").forEach { deliveries.write(result(it, "d-$it")) }
        val day = 24L * 3_600_000L
        listOf("run-kept", "run-old", "run-ledger").forEach { File(runs, "deposit/$it.d-$it.delivery.json").setLastModified(System.currentTimeMillis() - 2 * day) }
        // The next save prunes.
        store.save(record("run-2", at = 2_000L), null)
        assertEquals(listOf("run-kept.d-run-kept.delivery.json", "run-ledger.d-run-ledger.delivery.json", "run-new.d-run-new.delivery.json"), deliveryFiles())
        assertTrue(store.history("deposit", 0, 10).records.size == 2)
    }
}
