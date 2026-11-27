package app.dalkak.actions

import app.dalkak.engine.spi.ActionFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VibrateActionsTest {
    private class FakeVibrator(var present: Boolean = true) : VibratorPort {
        val started = mutableListOf<Long>()
        var cancels = 0
        val onStart = CompletableDeferred<Unit>()
        override fun available() = present
        override fun start(millis: Long) { started += millis; onStart.complete(Unit) }
        override fun cancel() { cancels++ }
    }

    private fun actions(vibrator: VibratorPort) = VibrateActions({ it.name }, vibrator)

    @Test
    fun buzzesForTheGivenTimeAndStopsTheMotorAtTheEnd() = runBlocking {
        val vibrator = FakeVibrator()
        val started = System.nanoTime()
        val output = actions(vibrator).vibrate(mapOf("for" to "120ms"))
        assertTrue("the step waits for the buzz", (System.nanoTime() - started) / 1_000_000 >= 100)
        assertEquals(listOf(120L), vibrator.started)
        assertEquals(1, vibrator.cancels)
        assertEquals(mapOf("duration_ms" to 120L, "capped" to false), output)
    }

    @Test
    fun theDefaultIsHalfASecond() = runBlocking {
        val vibrator = FakeVibrator()
        actions(vibrator).vibrate(emptyMap())
        assertEquals(listOf(DEFAULT_VIBRATE_MILLIS), vibrator.started)
    }

    @Test
    fun aDeviceWithoutAVibratorFailsWithTheFixedText() {
        val vibrator = FakeVibrator(present = false)
        try {
            runBlocking { actions(vibrator).vibrate(mapOf("for" to "1s")) }
            fail("an ActionFailure was expected")
        } catch (failure: ActionFailure) {
            assertEquals(Failure.VIBRATE_NONE.name, failure.message)
        }
        assertTrue(vibrator.started.isEmpty())
    }

    @Test
    fun aCancelledStepStopsTheMotor() = runBlocking {
        val vibrator = FakeVibrator()
        val job = launch { actions(vibrator).vibrate(mapOf("for" to "5s")) }
        withTimeout(2_000) { vibrator.onStart.await() }
        job.cancel()
        job.join()
        assertEquals(1, vibrator.cancels)
    }

    @Test
    fun aLongerTimeIsCutToTheLimitAndSaidSo() = runBlocking {
        val vibrator = FakeVibrator()
        // Not waited for in full: the step is cancelled once the motor has started, and the cut is in the request that started it.
        val job = launch { actions(vibrator).vibrate(mapOf("for" to "1h")) }
        withTimeout(2_000) { vibrator.onStart.await() }
        job.cancel()
        job.join()
        assertEquals(listOf(MAX_VIBRATE_MILLIS), vibrator.started)
    }

    @Test
    fun aDurationThatIsNotOneFailsWithTheFixedTextInsteadOfBuzzingForTheDefault() {
        // A template or a variable can fill in anything; the validator only saw the written text.
        listOf("soon", "", "1.5s", "5 s", "-1s", "1d").forEach { bad ->
            val vibrator = FakeVibrator()
            try {
                runBlocking { actions(vibrator).vibrate(mapOf("for" to bad)) }
                fail("an ActionFailure was expected for '$bad'")
            } catch (failure: ActionFailure) {
                assertEquals(bad, Failure.VIBRATE_DURATION_INVALID.name, failure.message)
            }
            assertTrue(vibrator.started.isEmpty())
        }
        val vibrator = FakeVibrator()
        try {
            runBlocking { actions(vibrator).vibrate(mapOf("for" to 500)) }
            fail("an ActionFailure was expected for a number")
        } catch (failure: ActionFailure) {
            assertEquals(Failure.VIBRATE_DURATION_INVALID.name, failure.message)
        }
    }

    @Test
    fun zeroTimeBuzzesNothingAndTheLimitIsTenSeconds() = runBlocking {
        val vibrator = FakeVibrator()
        assertEquals(mapOf("duration_ms" to 0L, "capped" to false), actions(vibrator).vibrate(mapOf("for" to "0ms")))
        assertTrue(vibrator.started.isEmpty())
        assertEquals(10_000L, MAX_VIBRATE_MILLIS)
    }
}
