package app.dalkak.ui.screens

import app.dalkak.R
import app.dalkak.outbox.DeliveryResult
import app.dalkak.outbox.DeliveryState
import app.dalkak.outbox.DeliveryView
import app.dalkak.ui.components.PresentedStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RunDetailRulesTest {
    private fun ended(path: String) = DeliveryView.Ended(
        DeliveryResult("d-1", "deposit", "run-1", path, "POST", "example.com", DeliveryState.DELIVERED, 200, null, 1, 0, 0),
    )

    private fun waiting(path: String) = DeliveryView.Waiting(path, "POST", "example.com", 1, 0)

    @Test
    fun aQueuedRequestOfARunWithoutStepRecordsStillShows() {
        // A recovered run has no step records at all: every request of it is shown on its own.
        val shown = deliveriesWithoutStep(emptyList(), listOf(ended("do[0]"), waiting("do[1]")))
        assertEquals(2, shown.size)
    }

    @Test
    fun aRequestWhoseStepIsShownIsLeftToItsStepCard() {
        val steps = listOf(PresentedStep("do[0]", "http.request", null))
        val shown = deliveriesWithoutStep(steps, listOf(ended("do[0]"), waiting("do[1]")))
        assertEquals(listOf("do[1]"), shown.map { it.stepPath })
    }

    @Test
    fun anAutomaticRunWithItsMacroIsNotSaidToLackTheMacroFile() {
        assertEquals(R.string.run_detail_missing_macro, noRerunText(macroExists = false))
        assertNotEquals(R.string.run_detail_missing_macro, noRerunText(macroExists = true))
        assertEquals(R.string.run_detail_auto_trigger, noRerunText(macroExists = true))
        assertTrue(R.string.run_detail_auto_trigger != 0)
    }
}
