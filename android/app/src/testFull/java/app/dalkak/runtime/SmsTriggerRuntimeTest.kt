package app.dalkak.runtime

import app.dalkak.engine.spi.ActionHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import app.dalkak.triggers.LedgerJson
import app.dalkak.store.RunKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** sms.received in the full build (`testFullDebugUnitTest`); the play build's side is in `src/testPlay`. */
class SmsTriggerRuntimeTest : TriggerRuntimeHarness() {
    @Test
    fun aMatchingMessageStartsTheMacroWithItsValuesAndAnotherSenderDoesNot() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val process = Device().process(handler = ActionHandler { _, parameters -> seen += parameters.getValue("title") as String; emptyMap() })
        process.macros.save(yaml("otp", "[{ sms.received: { from: '010-1234-5678' } }]", title = "{{trigger.text}}|{{trigger.from}}|{{trigger.received_at}}"))
        process.start()
        runBlocking {
            assertEquals(1, process.triggers.onSms(sms()))
            assertEquals(0, process.triggers.onSms(sms(from = "+821099998888")))
        }
        process.idle()
        assertEquals(listOf("인증번호 123456|+821012345678|2026-11-27T07:00:00Z"), seen.toList())
        assertEquals("sms.received", process.records("otp").single().triggerType)
    }

    @Test
    fun aLongMessageIsClippedToTheRecordLimit() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val process = Device().process(handler = ActionHandler { _, parameters -> seen += parameters.getValue("title") as String; emptyMap() })
        process.macros.save(yaml("any", "[{ sms.received: {} }]", title = "{{trigger.text}}"))
        process.start()
        runBlocking { process.triggers.onSms(sms(text = "가".repeat(6000))) }
        process.idle()
        assertEquals(4096, seen.single().length)
    }

    @Test
    fun oneMessageStartsEveryMatchingMacroInOneLedgerWrite() {
        val device = Device()
        val process = device.process()
        listOf("a", "b", "c").forEach { process.macros.save(yaml(it, "[{ sms.received: {} }, { sms.received: { from: '1012345678' } }]")) }
        process.macros.save(yaml("other", "[{ sms.received: { from: '01099998888' } }]"))
        process.start()
        val written = Collections.synchronizedList(mutableListOf<String>())
        device.ledgerFile.afterWrite = { written += it }
        // Two triggers of one macro match: still one run each, and one transition for all three.
        assertEquals(3, runBlocking { process.triggers.onSms(sms()) })
        assertEquals(3, LedgerJson.decode(written.first()).firings.values.count { it.typeId == "sms.received" })
        process.idle()
        assertEquals(1, process.records("a").size)
        assertTrue(process.records("other").isEmpty())
    }

    @Test
    fun aMacroRunsTwentyTimesAMinuteFromMessagesWithOneNoteForTheRest() {
        val clock = FakeClock(morning)
        val ran = AtomicInteger()
        val process = Device(clock).process(maxPending = 100, handler = countingHandler(ran))
        process.macros.save(yaml("chat", "[{ sms.received: {} }]"))
        process.start()
        repeat(35) { n -> runBlocking { process.triggers.onSms(sms(text = "m$n")) } }
        process.idle()
        assertEquals(TriggerRuntime.NOTIFICATION_LIMIT, ran.get())
        val dropped = process.records("chat").filter { it.kind == RunKind.DROPPED }
        assertEquals(1, dropped.size)
        assertEquals("sms.received", dropped.single().triggerType)
        clock.elapsed += 61_000L
        assertEquals(1, runBlocking { process.triggers.onSms(sms(text = "later")) })
    }

    @Test
    fun aMessageThatArrivesBeforeTheRuntimeIsReadyWaitsAndThenRuns() {
        val ran = AtomicInteger()
        val process = Device().process(handler = countingHandler(ran))
        process.macros.save(yaml("early", "[{ sms.received: {} }]"))
        val done = CompletableDeferred<Unit>()
        // Not started: there is no plan yet. The receiver's broadcast stays open until the message is taken.
        process.triggers.receiveSms(listOf(sms())) { done.complete(Unit) }
        runBlocking { delay(100) }
        assertFalse(done.isCompleted)
        process.start()
        runBlocking { withTimeout(10_000) { done.await() } }
        process.idle()
        assertEquals(1, ran.get())
    }

    @Test
    fun theSmsQueueIsBoundedAndARefusedBroadcastIsEndedAtOnce() {
        val process = Device().process()
        process.macros.save(yaml("q", "[{ sms.received: {} }]"))
        val ended = AtomicInteger()
        // Not started: the first ones wait, the rest are refused and end at once.
        repeat(TriggerRuntime.SMS_QUEUE_LIMIT + 5) { process.triggers.receiveSms(listOf(sms())) { ended.incrementAndGet() } }
        assertEquals(5, ended.get())
        // The user is told about the messages thrown away.
        assertEquals(5, process.notices.intakeDropped.get())
    }

    @Test
    fun aQueueThatNeverFillsRaisesNoNotice() {
        val process = Device().process()
        process.macros.save(yaml("q", "[{ sms.received: {} }]"))
        repeat(TriggerRuntime.SMS_QUEUE_LIMIT) { process.triggers.receiveSms(listOf(sms())) { } }
        assertEquals(0, process.notices.intakeDropped.get())
    }
}
