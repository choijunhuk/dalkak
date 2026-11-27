package app.dalkak.actions

import app.dalkak.engine.spi.ActionFailure
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SmsActionsTest {
    private class FakePort : SmsPort {
        var granted = true
        var splitInto: (String) -> List<String> = { listOf(it) }
        /** What each part reports, by index; a part not listed never reports. */
        var results: Map<Int, SmsPartResult> = mapOf(0 to SmsPartResult.SENT)
        var sendThrows: RuntimeException? = null
        val sent = mutableListOf<Pair<String, List<String>>>()
        var closed = 0

        override fun permissionGranted() = granted
        override fun split(text: String) = splitInto(text)
        override fun send(to: String, parts: List<String>, onResult: (Int, SmsPartResult) -> Unit): AutoCloseable {
            sendThrows?.let { throw it }
            sent += to to parts
            results.forEach { (index, result) -> onResult(index, result) }
            return AutoCloseable { closed++ }
        }
    }

    private val port = FakePort()

    // The failure text is the failure's own name: a test can tell which one it got, and a number or a text can never be in it.
    private val actions = SmsActions({ it.name }, port)

    private fun send(to: String = "+82 10-1234-5678", text: String = "비밀 본문", extra: Map<String, Any?> = emptyMap()) =
        runBlocking { actions.send(mapOf("to" to to, "text" to text) + extra) }

    private fun failure(block: () -> Unit): String = try {
        block()
        fail("an ActionFailure was expected")
        ""
    } catch (failure: ActionFailure) {
        failure.message.orEmpty()
    }

    @Test
    fun aShortMessageIsSentAndTheOutputHoldsOnlySuccessAndTheNumberOfParts() {
        val output = send()
        assertEquals(mapOf("sent" to true, "parts" to 1), output)
        // The number is cleaned of spaces and hyphens before it goes to the radio.
        assertEquals(listOf("+821012345678" to listOf("비밀 본문")), port.sent)
        assertEquals(1, port.closed)
    }

    @Test
    fun aLongMessageIsSplitAndEveryPartMustReport() {
        port.splitInto = { listOf("a", "b", "c") }
        port.results = mapOf(0 to SmsPartResult.SENT, 1 to SmsPartResult.SENT, 2 to SmsPartResult.SENT)
        assertEquals(mapOf("sent" to true, "parts" to 3), send(text = "long"))
        assertEquals(listOf("a", "b", "c"), port.sent.single().second)
    }

    @Test
    fun aPartThatNeverReportsMeansUnknownNotSuccess() {
        port.splitInto = { listOf("a", "b") }
        port.results = mapOf(0 to SmsPartResult.SENT)
        val started = System.nanoTime()
        assertEquals(Failure.SMS_UNKNOWN.name, failure { send(extra = mapOf("timeout" to 400L)) })
        // The step's own limit (400 ms) is kept inside: the answer comes before it.
        assertTrue((System.nanoTime() - started) / 1_000_000 < 400)
        assertEquals("the listener is closed", 1, port.closed)
    }

    @Test
    fun noResultAtAllWithinTheWaitIsUnknown() {
        port.results = emptyMap()
        assertEquals(Failure.SMS_UNKNOWN.name, failure { send(extra = mapOf("timeout" to 250L)) })
    }

    @Test
    fun eachSystemResultHasItsOwnFixedFailure() {
        mapOf(
            SmsPartResult.RADIO_OFF to Failure.SMS_RADIO_OFF,
            SmsPartResult.NO_SERVICE to Failure.SMS_NO_SERVICE,
            SmsPartResult.REFUSED to Failure.SMS_REFUSED,
            SmsPartResult.FAILED to Failure.SMS_FAILED,
        ).forEach { (result, expected) ->
            port.results = mapOf(0 to result)
            assertEquals(expected.name, failure { send() })
        }
    }

    @Test
    fun oneFailedPartFailsTheStepEvenWhenTheOthersWentOut() {
        port.splitInto = { listOf("a", "b") }
        port.results = mapOf(0 to SmsPartResult.SENT, 1 to SmsPartResult.NO_SERVICE)
        assertEquals(Failure.SMS_NO_SERVICE.name, failure { send() })
    }

    @Test
    fun withoutThePermissionNothingIsSent() {
        port.granted = false
        assertEquals(Failure.SMS_NO_PERMISSION.name, failure { send() })
        assertTrue(port.sent.isEmpty())
    }

    @Test
    fun aPermissionTakenAwayDuringTheSendIsTheSameFailure() {
        port.sendThrows = SecurityException("secret detail 010-1234-5678")
        assertEquals(Failure.SMS_NO_PERMISSION.name, failure { send() })
    }

    @Test
    fun aDeviceThatCannotSendFailsWithAFixedText() {
        port.sendThrows = IllegalStateException("no telephony 010-1234-5678")
        assertEquals(Failure.SMS_FAILED.name, failure { send() })
    }

    @Test
    fun theNumberIsChecked() {
        listOf("", "abc", "010-12ab-5678", "++8210", "12", "1234567890123456", "+", "010 1234 5678 9012 3456").forEach {
            assertEquals(it, Failure.SMS_NUMBER_INVALID.name, failure { send(to = it) })
        }
        listOf("1588", "01012345678", "+821012345678", "(02) 123-4567", "010.1234.5678").forEach {
            assertTrue(it, normalizeSmsNumber(it) != null)
        }
        assertNull(normalizeSmsNumber("tel:010"))
        assertTrue(port.sent.isEmpty())
    }

    @Test
    fun anEmptyTextAndATooLongTextAreRefused() {
        assertEquals(Failure.SMS_TEXT_EMPTY.name, failure { send(text = "") })
        port.splitInto = { List(MAX_SMS_PARTS + 1) { "x" } }
        assertEquals(Failure.SMS_TOO_LONG.name, failure { send() })
        assertTrue(port.sent.isEmpty())
    }

    @Test
    fun neitherTheNumberNorTheTextIsEverInAnOutputOrAnError() {
        val secrets = listOf("010-1234-5678", "821012345678", "비밀 본문")
        val texts = mutableListOf(send().toString())
        for (result in SmsPartResult.entries.filter { it != SmsPartResult.SENT }) {
            port.results = mapOf(0 to result)
            texts += failure { send() }
        }
        port.results = emptyMap()
        texts += failure { send(extra = mapOf("timeout" to 250L)) }
        port.granted = false
        texts += failure { send() }
        texts += failure { send(to = "010-1234-5678x") }
        secrets.forEach { secret -> texts.forEach { assertFalse("$secret in $it", secret in it) } }
    }

    @Test
    fun aCancelledStepStopsListeningForResults() = runBlocking {
        port.results = emptyMap()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { actions.send(mapOf("to" to "01012345678", "text" to "x")) }
        // The step is waiting for results now (undispatched start ran it up to the wait).
        assertEquals(1, port.sent.size)
        job.cancel()
        job.join()
        assertEquals(1, port.closed)
    }
}
