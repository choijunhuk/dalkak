package app.dalkak.actions

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeEngine : SpeechEngine {
    var accepts = true
    var onEnd: ((Failure?) -> Unit)? = null
    var stopped = 0
    var shutdowns = 0
    override fun speak(text: String, onEnd: (Failure?) -> Unit): Boolean {
        this.onEnd = onEnd
        return accepts
    }

    override fun stop() { stopped++ }
    override fun shutdown() { shutdowns++ }
}

class SpeakWithTest {
    private val engine = FakeEngine()

    /** [ready]: what the engine reports at start; [silent] means it never calls back. */
    private fun speak(silent: Boolean = false, ready: Failure? = null, initLimit: Long = 50, speakLimit: Long = 50): Failure? = runBlocking {
        try {
            speakWith("hi", { onReady -> engine.also { if (!silent) onReady(ready) } }, initLimit, speakLimit)
            null
        } catch (failure: SpeechFailure) {
            failure.failure
        }
    }

    @Test
    fun anEngineThatNeverCallsBackEndsWithTheInitFailureAndIsShutDown() {
        assertEquals(Failure.TTS_INIT, speak(silent = true))
        assertEquals(1, engine.shutdowns)
        assertNull(engine.onEnd)
    }

    @Test
    fun aSpeechThatNeverEndsEndsWithTheSpeechFailureAndIsShutDown() {
        assertEquals(Failure.TTS_FAILED, speak())
        assertEquals(1, engine.shutdowns)
    }

    @Test
    fun aStoppedSpeechCountsAsEndedAndTheEngineIsShutDown() = runBlocking {
        val step = launch { speakWith("hi", { onReady -> engine.also { onReady(null) } }, 1_000, 60_000) }
        while (engine.onEnd == null) yield()
        // onStop reports the end like onDone: no failure.
        engine.onEnd!!(null)
        step.join()
        assertTrue(!step.isCancelled)
        assertEquals(1, engine.shutdowns)
    }

    @Test
    fun aRefusedSpeechAndAMissingLanguageAreFailuresAndShutDownToo() {
        engine.accepts = false
        assertEquals(Failure.TTS_FAILED, speak())
        assertEquals(1, engine.shutdowns)
        assertEquals(Failure.TTS_LANGUAGE, speak(ready = Failure.TTS_LANGUAGE))
        assertEquals(2, engine.shutdowns)
    }

    @Test
    fun aCancelledSpeechStopsAndShutsTheEngineDown() = runBlocking {
        val step = launch { speakWith("hi", { onReady -> engine.also { onReady(null) } }, 1_000, 60_000) }
        while (engine.onEnd == null) yield()
        step.cancelAndJoin()
        assertEquals(1, engine.stopped)
        assertEquals(1, engine.shutdowns)
    }

    @Test
    fun theSpeechLimitGrowsWithTheTextAndIsGenerous() {
        assertTrue(speechLimitMillis("") >= 30_000)
        assertTrue(speechLimitMillis("가".repeat(1_000)) > speechLimitMillis("가".repeat(10)) + 200_000)
        assertTrue(SPEECH_INIT_LIMIT_MILLIS in 1..15_000)
    }
}
