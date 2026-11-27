package app.dalkak.outbox

import app.dalkak.triggers.Firing
import app.dalkak.triggers.LedgerState
import app.dalkak.triggers.Stage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which runs may still queue a request: the ledger's word, through the real transitions of a deletion. */
class AdmissionTest {
    private val run = "123e4567-e89b-12d3-a456-426614174000"

    private fun running(generation: Long = 0, session: String = "s1") =
        Firing(run, "deposit", generation, "1.0.0", "manual", null, Stage.RUNNING, 0, session)

    private fun state(firing: Firing = running()) = LedgerState(firings = mapOf(run to firing))

    @Test
    fun aLiveRunOfTheCurrentGenerationMayQueue() {
        assertTrue(admitsRun(state(), "deposit", run))
    }

    @Test
    fun aRunTheLedgerDoesNotKnowOrAnUnreadableLedgerQueuesNothing() {
        assertFalse(admitsRun(null, "deposit", run))
        assertFalse(admitsRun(LedgerState(), "deposit", run))
        assertFalse(admitsRun(state(), "other", run))
    }

    @Test
    fun aMacroWhoseDeletionHasBegunQueuesNothing() {
        assertFalse(admitsRun(state().beginDeletion("deposit"), "deposit", run))
    }

    @Test
    fun aRunThatTheDeletionCutOffQueuesNothingAfterTheDeletionEnded() {
        // The run was going on while the macro was deleted (this process's own firing): the ledger keeps it, orphaned.
        val ended = state().beginDeletion("deposit").forgetMacro("deposit", "s1")
        assertTrue(ended.firings.getValue(run).orphaned)
        assertFalse("the deletion is over and the id is free, but this run is the old one", admitsRun(ended, "deposit", run))
    }

    @Test
    fun aRunOfAnOlderGenerationOfTheIdQueuesNothing() {
        assertFalse(admitsRun(LedgerState(firings = mapOf(run to running(generation = 0)), generations = mapOf("deposit" to 1L)), "deposit", run))
        assertTrue(admitsRun(LedgerState(firings = mapOf(run to running(generation = 1)), generations = mapOf("deposit" to 1L)), "deposit", run))
    }
}
