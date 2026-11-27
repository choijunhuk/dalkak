package app.dalkak.triggers

import app.dalkak.BuildConfig
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsTriggersTest {
    private fun info(from: String) = SmsInfo(from, "t", 0L)
    private fun matches(filter: String, from: String) = SmsRules.matches(TriggerSpec.SmsReceived(filter), info(from))

    @Test
    fun theParametersOfOnePhoneMessageAreJoinedInOrderIntoOneMessage() {
        val parts = listOf(SmsPart("+8210", "첫째 ", 100L), SmsPart("+8210", "둘째 ", 101L), SmsPart("+8210", "셋째", 102L))
        assertEquals(listOf(SmsInfo("+8210", "첫째 둘째 셋째", 100L)), SmsRules.combine(parts))
    }

    @Test
    fun partsOfDifferentSendersStayApartAndMissingFieldsAreEmpty() {
        val joined = SmsRules.combine(listOf(SmsPart("a", "1", 1L), SmsPart(null, null, 2L), SmsPart("a", "2", 3L)))
        assertEquals(listOf(SmsInfo("a", "12", 1L), SmsInfo("", "", 2L)), joined)
        assertEquals(emptyList<SmsInfo>(), SmsRules.combine(emptyList()))
    }

    @Test
    fun noFilterTakesEverySender() {
        assertTrue(matches("", "+821012345678"))
        assertTrue(matches("  ", "KB국민"))
    }

    @Test
    fun aNationalNumberFindsTheInternationalFormOfTheSameNumber() {
        assertTrue(matches("010-1234-5678", "+82 10 1234 5678"))
        assertTrue(matches("01012345678", "+821012345678"))
        assertTrue(matches("+821012345678", "010-1234-5678"))
        assertFalse(matches("010-1234-5678", "+821012345679"))
        assertFalse(matches("01012345678", "+821099998888"))
    }

    @Test
    fun aNumberThatOnlyEndsLikeTheFilterIsAnotherNumber() {
        // The old rule (one ends with the other) let the last digits of a number stand for the whole number.
        assertFalse(matches("12345678", "+82 10 1234 5678"))
        assertFalse(matches("+8212345678", "010-1234-5678"))
        assertFalse(matches("010-1234-5678", "+82 10 1234 5678 9"))
        assertFalse(matches("010-1234-5678", "5678"))
        assertFalse(matches("01012345678", "99901012345678"))
        // The national form needs its own leading 0 and the other side its +.
        assertFalse(matches("1012345678", "+821012345678"))
        assertFalse(matches("01012345678", "821012345678"))
        assertFalse(matches("+8210123456", "+821012345678"))
        // The same digits are the same number.
        assertTrue(matches("+82-10-1234-5678", "+82 10 1234 5678"))
        // A country code of 1 or 3 digits is tried too.
        assertTrue(matches("0212-555-0100", "+353 212 555 0100"))
        assertTrue(matches("0212-555-0100", "+1 212-555-0100"))
    }

    @Test
    fun aServiceCodeMustBeTheSameDigitsExactly() {
        assertTrue(matches("1588-1234", "15881234"))
        assertFalse(matches("114", "1114"))
        assertFalse(matches("1588", "+8215881234"))
    }

    @Test
    fun aNameSenderIsComparedAsTextWithoutCase() {
        assertTrue(matches("kb국민", "KB국민"))
        assertFalse(matches("KB", "KB국민"))
        assertFalse(matches("KB", "+821012345678"))
    }

    @Test
    fun aFilterWithoutDigitsOrLettersMatchesNothing() {
        assertFalse(matches("---", "+821012345678"))
        assertFalse(matches("010-1234-5678", ""))
    }

    @Test
    fun theValuesAreTheDocumentedOnesAndClipped() {
        val event = TriggerEvents.sms(SmsInfo("+82", "가".repeat(5000), 1_000L), Instant.parse("2026-11-28T00:00:10Z"))
        assertEquals("sms.received", event.typeId)
        assertEquals(setOf("from", "text", "received_at", "fired_at"), event.values.keys)
        assertEquals("+82", event.values["from"])
        assertEquals(4096, (event.values["text"] as String).length)
        assertEquals("1970-01-01T00:00:01Z", event.values["received_at"])
    }

    private fun plan(whenClause: String) = planTriggers(listOf((MacroParser().parse(
        "dalkak: 1\nid: s\nname: s\nversion: 1.0.0\nwhen: $whenClause\ndo:\n  - log: {message: x}",
    ) as ParseResult.Success).document))

    @Test
    fun theFullPlanHasTheTriggerNeedsNoServiceAndTheBuildDecidesIt() {
        val plan = plan("[{ sms.received: { from: ' 010-1234-5678 ' } }]")
        if (BuildConfig.IS_FULL) {
            assertEquals(listOf(TriggerSpec.SmsReceived("010-1234-5678")), plan.registrations.map { it.spec })
            assertTrue(plan.usesSms)
            // The broadcast starts the process: no foreground service for a macro that only waits for a message.
            assertFalse(plan.needsService)
        } else {
            assertTrue(plan.registrations.isEmpty())
            assertFalse(plan.usesSms)
        }
        assertEquals(BuildConfig.IS_FULL, "sms.received" in ANDROID_TRIGGER_IDS)
    }
}
