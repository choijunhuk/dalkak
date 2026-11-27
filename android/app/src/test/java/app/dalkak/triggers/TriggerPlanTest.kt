package app.dalkak.triggers

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TriggerPlanTest {
    private val seoul = ZoneId.of("Asia/Seoul")
    private fun at(zone: ZoneId, text: String): Instant = ZonedDateTime.parse(text).withZoneSameInstant(zone).toInstant()

    private fun macro(id: String, vararg triggers: Trigger, enabled: Boolean = true) =
        MacroDoc(MacroMetadata(id, id, "1.0.0", enabled = enabled), triggers = triggers.toList())

    // ---- time.at ----

    @Test
    fun nextAtIsTodayWhenStillAhead() {
        val now = ZonedDateTime.of(2026, 11, 27, 7, 0, 0, 0, seoul).toInstant()
        assertEquals(ZonedDateTime.of(2026, 11, 27, 8, 30, 0, 0, seoul).toInstant(), TriggerTime.nextAt(now, seoul, 8, 30))
    }

    @Test
    fun nextAtIsStrictlyAfterNowSoAFiredAlarmMovesToTomorrow() {
        val due = ZonedDateTime.of(2026, 11, 27, 8, 30, 0, 0, seoul).toInstant()
        assertEquals(ZonedDateTime.of(2026, 11, 28, 8, 30, 0, 0, seoul).toInstant(), TriggerTime.nextAt(due, seoul, 8, 30))
        assertEquals(ZonedDateTime.of(2026, 11, 28, 8, 30, 0, 0, seoul).toInstant(), TriggerTime.nextAt(due.plusMillis(40), seoul, 8, 30))
    }

    @Test
    fun nextAtCrossesMidnightIntoTheNextDay() {
        val now = ZonedDateTime.of(2026, 11, 27, 23, 59, 30, 0, seoul).toInstant()
        assertEquals(ZonedDateTime.of(2026, 11, 28, 0, 0, 0, 0, seoul).toInstant(), TriggerTime.nextAt(now, seoul, 0, 0))
        assertEquals(ZonedDateTime.of(2026, 11, 28, 0, 10, 0, 0, seoul).toInstant(), TriggerTime.nextAt(now, seoul, 0, 10))
        // The month and year change too.
        val newYear = ZonedDateTime.of(2026, 12, 31, 23, 59, 59, 0, seoul).toInstant()
        assertEquals(ZonedDateTime.of(2027, 1, 1, 0, 0, 0, 0, seoul).toInstant(), TriggerTime.nextAt(newYear, seoul, 0, 0))
    }

    @Test
    fun aTimeZoneChangeMovesTheNextRunToTheNewWallClock() {
        val now = ZonedDateTime.of(2026, 11, 27, 7, 0, 0, 0, seoul).toInstant()
        val inSeoul = TriggerTime.nextAt(now, seoul, 8, 0)
        val newYork = ZoneId.of("America/New_York")
        // 07:00 in Seoul is 17:00 the previous day in New York, so 08:00 is the next morning there.
        val inNewYork = TriggerTime.nextAt(now, newYork, 8, 0)
        assertEquals(ZonedDateTime.of(2026, 11, 27, 8, 0, 0, 0, newYork).toInstant(), inNewYork)
        assertTrue(inNewYork.isAfter(inSeoul))
    }

    @Test
    fun nextAtFollowsSpringForwardAndFallBack() {
        val ny = ZoneId.of("America/New_York")
        // 2026-03-08: 02:00 does not exist. The run lands at 03:00 (the first valid wall time after the gap), not 03:30.
        val beforeGap = ZonedDateTime.of(2026, 3, 8, 0, 30, 0, 0, ny).toInstant()
        assertEquals(ZonedDateTime.of(2026, 3, 8, 3, 0, 0, 0, ny).toInstant(), TriggerTime.nextAt(beforeGap, ny, 2, 30))
        assertEquals(ZonedDateTime.of(2026, 3, 8, 3, 0, 0, 0, ny).toInstant(), TriggerTime.nextAt(beforeGap, ny, 2, 0))
        // Once that run has happened the next one is the next day's 02:30.
        val afterRun = ZonedDateTime.of(2026, 3, 8, 3, 0, 0, 0, ny).toInstant()
        assertEquals(ZonedDateTime.of(2026, 3, 9, 2, 30, 0, 0, ny).toInstant(), TriggerTime.nextAt(afterRun, ny, 2, 30))
        // 2026-11-01: 01:30 happens twice. The run is once per wall-clock day, at the first one.
        val firstOne = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, ny).toInstant()
        assertEquals(ZonedDateTime.of(2026, 11, 2, 1, 30, 0, 0, ny).toInstant(), TriggerTime.nextAt(firstOne, ny, 1, 30))
        val evening = ZonedDateTime.of(2026, 10, 31, 22, 0, 0, 0, ny).toInstant()
        assertEquals(firstOne, TriggerTime.nextAt(evening, ny, 1, 30))
    }

    // ---- time.every and restarts ----

    @Test
    fun everyKeepsASavedTimeThatIsStillAheadAndWithinOneInterval() {
        val interval = 20 * 60_000L
        assertEquals(1_500_000L, TriggerTime.nextEvery(1_500_000L, 1_000_000L, interval))
        // In the past, or further than one interval away: start over from now.
        assertEquals(1_000_000L + interval, TriggerTime.nextEvery(900_000L, 1_000_000L, interval))
        assertEquals(1_000_000L + interval, TriggerTime.nextEvery(1_000_000L + interval + 1, 1_000_000L, interval))
        assertEquals(1_000_000L + interval, TriggerTime.nextEvery(null, 1_000_000L, interval))
    }

    @Test
    fun anAlarmIsLostOnlyAfterItsGraceAndTheGraceDependsOnExactness() {
        val due = 10_000_000L
        val exact = TriggerTime.EXACT_GRACE_MILLIS
        val inexact = TriggerTime.INEXACT_GRACE_MILLIS
        assertFalse(TriggerTime.overdue(due, due + exact, exact = true))
        assertTrue(TriggerTime.overdue(due, due + exact + 1, exact = true))
        // An inexact alarm may be an hour late (Android 12+) plus the Doze throttle; at 11 minutes it is not lost.
        assertFalse(TriggerTime.overdue(due, due + exact + 1, exact = false))
        assertFalse(TriggerTime.overdue(due, due + inexact, exact = false))
        assertTrue(TriggerTime.overdue(due, due + inexact + 1, exact = false))
        assertFalse(TriggerTime.overdue(due, due - 1, exact = true))
    }

    @Test
    fun theRevisionChangesWithTheTriggerDefinitionOnly() {
        val a = Registration("m", "1.0.0", 0, TriggerSpec.At(8, 30))
        assertEquals(a.revision, Registration("m", "9.9.9", 0, TriggerSpec.At(8, 30)).revision)
        assertTrue(a.revision != Registration("m", "1.0.0", 0, TriggerSpec.At(8, 31)).revision)
        assertTrue(a.revision != Registration("m", "1.0.0", 1, TriggerSpec.At(8, 30)).revision)
        assertTrue(a.revision != Registration("n", "1.0.0", 0, TriggerSpec.At(8, 30)).revision)
    }

    // ---- battery.level ----

    @Test
    fun batteryFiresOnceWhenTheLevelArrivesAtOrJumpsOverTheThreshold() {
        val t = 20
        assertTrue(BatteryCrossing.crossed(21, 20, t))
        assertTrue(BatteryCrossing.crossed(19, 20, t))
        assertTrue(BatteryCrossing.crossed(22, 18, t))
        assertTrue(BatteryCrossing.crossed(18, 22, t))
        // Same side, or no change: nothing.
        assertFalse(BatteryCrossing.crossed(30, 25, t))
        assertFalse(BatteryCrossing.crossed(15, 10, t))
        assertFalse(BatteryCrossing.crossed(20, 20, t))
        // Leaving the threshold is not arriving at it.
        assertFalse(BatteryCrossing.crossed(20, 19, t))
        assertFalse(BatteryCrossing.crossed(20, 21, t))
        // The first reading only sets the baseline.
        assertFalse(BatteryCrossing.crossed(null, 20, t))
    }

    @Test
    fun aLevelThatStaysBelowTheThresholdFiresOnlyOnTheWayDown() {
        val readings = listOf(25, 22, 20, 19, 18, 18, 17)
        val fired = readings.zipWithNext().count { (a, b) -> BatteryCrossing.crossed(a, b, 20) }
        assertEquals(1, fired)
    }

    @Test
    fun crossingBackAndForthFiresEachTime() {
        val readings = listOf(25, 19, 21, 18, 22)
        val fired = readings.zipWithNext().count { (a, b) -> BatteryCrossing.crossed(a, b, 20) }
        assertEquals(4, fired)
    }

    // ---- intent.received ----

    @Test
    fun onlyPlainNonSystemActionsAreAllowed() {
        assertTrue(isAllowedIntentAction("app.dalkak.test.RUN"))
        assertTrue(isAllowedIntentAction("my_action"))
        assertFalse(isAllowedIntentAction("android.intent.action.BOOT_COMPLETED"))
        assertFalse(isAllowedIntentAction("com.android.settings.X"))
        assertFalse(isAllowedIntentAction("Android.intent.action.X"))
        assertFalse(isAllowedIntentAction(""))
        assertFalse(isAllowedIntentAction("has space"))
        assertFalse(isAllowedIntentAction("{{trigger.x}}"))
        assertFalse(isAllowedIntentAction("a".repeat(MAX_ACTION_LENGTH + 1)))
        assertTrue(isAllowedIntentAction("a".repeat(MAX_ACTION_LENGTH)))
    }

    @Test
    fun extrasKeepOnlySimpleValuesUnderSimpleNames() {
        val result = sanitizeExtras(
            linkedMapOf(
                "text" to "{{vars.token}} and \${x}",
                "count" to 3,
                "ratio" to 1.5f,
                "flag" to true,
                "bad key" to "x",
                "1abc" to "x",
                "nested" to mapOf("a" to 1),
                "list" to listOf(1),
                "nan" to Double.NaN,
                "none" to null,
            ),
        )
        // Template and expression syntax in a value stays text; nothing here evaluates it.
        assertEquals(mapOf("text" to "{{vars.token}} and \${x}", "count" to 3L, "ratio" to 1.5, "flag" to true), result)
    }

    @Test
    fun extrasAreLimitedInCountAndLength() {
        val many = (1..50).associate { "k$it" to it }
        assertEquals(MAX_EXTRAS, sanitizeExtras(many).size)
        val long = sanitizeExtras(mapOf("t" to "x".repeat(MAX_EXTRA_TEXT + 100)))["t"] as String
        assertEquals(MAX_EXTRA_TEXT, long.length)
        // A cut never leaves half of a surrogate pair.
        val pair = "😀"
        val cut = sanitizeExtras(mapOf("t" to "a".repeat(MAX_EXTRA_TEXT - 1) + pair))["t"] as String
        assertEquals(MAX_EXTRA_TEXT - 1, cut.length)
    }

    @Test
    fun rateLimiterAllowsAWindowThenRefusesOnceLoudly() {
        val limiter = RateLimiter(max = 3, windowMillis = 1_000L)
        assertEquals(RateLimiter.Decision.ALLOWED, limiter.check("a", 0))
        assertEquals(RateLimiter.Decision.ALLOWED, limiter.check("a", 10))
        assertEquals(RateLimiter.Decision.ALLOWED, limiter.check("a", 20))
        assertEquals(RateLimiter.Decision.REFUSED_FIRST, limiter.check("a", 30))
        assertEquals(RateLimiter.Decision.REFUSED, limiter.check("a", 40))
        // Another key is separate.
        assertEquals(RateLimiter.Decision.ALLOWED, limiter.check("b", 40))
        // After the window the first events fall out and it allows again, and the next refusal is loud again.
        assertEquals(RateLimiter.Decision.ALLOWED, limiter.check("a", 1_025))
        assertEquals(RateLimiter.Decision.ALLOWED, limiter.check("a", 1_030))
        assertEquals(RateLimiter.Decision.ALLOWED, limiter.check("a", 1_040))
        assertEquals(RateLimiter.Decision.REFUSED_FIRST, limiter.check("a", 1_050))
    }

    // ---- the plan ----

    @Test
    fun theTableIsTheListOfRunnableTriggers() {
        assertEquals(
            setOf(
                "manual", "time.at", "time.every", "battery.level", "power.connected", "power.disconnected", "boot.completed", "intent.received",
                "wifi.connected", "wifi.disconnected", "notification.received",
            ) + if (app.dalkak.BuildConfig.IS_FULL) setOf("sms.received") else emptySet(),
            ANDROID_TRIGGER_IDS,
        )
        // Every id in the table is a trigger the registry knows.
        ANDROID_TRIGGER_IDS.forEach { assertTrue(it, Registry.find(it, Kind.TRIGGER) != null) }
    }

    // ---- wifi.connected / wifi.disconnected / notification.received ----

    @Test
    fun wifiTriggersAreRegisteredWithoutANameAndRefusedWithOne() {
        val plan = planTriggers(
            listOf(
                macro("up", Trigger("wifi.connected")),
                macro("down", Trigger("wifi.disconnected", mapOf("ssid" to ""))),
                macro("named", Trigger("wifi.connected", mapOf("ssid" to "Home"))),
                macro("namedDown", Trigger("wifi.disconnected", mapOf("ssid" to "{{vars.n}}"))),
            ),
        )
        assertEquals(
            listOf(Registration("up", "1.0.0", 0, TriggerSpec.WifiConnected), Registration("down", "1.0.0", 0, TriggerSpec.WifiDisconnected)),
            plan.registrations,
        )
        // Not silently ignored: the macro would run for every Wi-Fi while the user asked for one.
        assertEquals(
            listOf(
                PlanProblem("named", 0, "wifi.connected", ProblemKind.SSID_NOT_SUPPORTED),
                PlanProblem("namedDown", 0, "wifi.disconnected", ProblemKind.SSID_NOT_SUPPORTED),
            ),
            plan.problems,
        )
        assertTrue(plan.usesWifi)
        assertTrue(plan.needsService)
    }

    @Test
    fun notificationTriggersNeedNoServiceAndTakeTheirFiltersAsText() {
        val plan = planTriggers(
            listOf(
                macro("any", Trigger("notification.received")),
                macro("both", Trigger("notification.received", mapOf("app" to " com.bank ", "text_contains" to "입금"))),
                macro("template", Trigger("notification.received", mapOf("text_contains" to "{{vars.word}}"))),
                macro("number", Trigger("notification.received", mapOf("app" to 5))),
            ),
        )
        assertEquals(
            listOf(TriggerSpec.NotificationReceived("", ""), TriggerSpec.NotificationReceived("com.bank", "입금")),
            plan.registrations.map { it.spec },
        )
        assertEquals(listOf("template", "number"), plan.problems.map { it.macroId })
        assertTrue(plan.problems.all { it.kind == ProblemKind.UNRESOLVED_VALUE })
        assertTrue(plan.usesNotification)
        // The system binds the listener: neither the foreground service nor its notice is needed for them.
        assertFalse(plan.needsService)
        assertEquals(0, plan.waitingMacroCount)
    }

    @Test
    fun wifiAndNotificationValuesAreTheDocumentedFields() {
        val now = Instant.parse("2026-11-28T01:02:03Z")
        assertEquals(mapOf("fired_at" to now.toString()), TriggerEvents.wifi(TriggerSpec.WifiConnected, now).values)
        assertEquals("wifi.disconnected", TriggerEvents.wifi(TriggerSpec.WifiDisconnected, now).typeId)
        val event = TriggerEvents.notification(
            NotificationInfo("k", "com.bank", "입금", "10,000원", Instant.parse("2026-11-28T01:02:00Z").toEpochMilli()), now,
        )
        assertEquals("notification.received", event.typeId)
        assertEquals(
            mapOf(
                "package" to "com.bank", "title" to "입금", "text" to "10,000원",
                "posted_at" to "2026-11-28T01:02:00Z", "fired_at" to now.toString(),
            ),
            event.values,
        )
    }

    @Test
    fun notificationContentInTriggerValuesIsClippedWithoutSplittingACharacter() {
        val long = "가".repeat(MAX_EXTRA_TEXT - 1) + "😀" + "tail"
        val event = TriggerEvents.notification(NotificationInfo("k", "p", long, long, 0L), Instant.EPOCH)
        val text = event.values.getValue("text") as String
        assertEquals(MAX_EXTRA_TEXT - 1, text.length)
        assertEquals(text, event.values["title"])
        // The record keeps 8192 characters; the value stays under that.
        assertTrue(text.length < 8_192)
    }

    @Test
    fun planRegistersEnabledMacrosOnly() {
        val plan = planTriggers(
            listOf(
                macro("on", Trigger("time.at", mapOf("at" to "08:30")), Trigger("manual")),
                macro("off", Trigger("time.at", mapOf("at" to "09:00")), enabled = false),
                macro("manual-only", Trigger("manual")),
            ),
        )
        assertEquals(listOf(Registration("on", "1.0.0", 0, TriggerSpec.At(8, 30))), plan.registrations)
        assertEquals("on#0", plan.registrations.single().key)
        assertTrue(plan.needsService)
        assertEquals(1, plan.waitingMacroCount)
        assertTrue(plan.usesExactTime)
    }

    @Test
    fun manualOnlyAndBootOnlyMacrosDoNotNeedTheService() {
        assertFalse(planTriggers(listOf(macro("m", Trigger("manual")))).needsService)
        val boot = planTriggers(listOf(macro("b", Trigger("boot.completed"))))
        assertEquals(1, boot.registrations.size)
        assertFalse(boot.needsService)
        assertEquals(0, boot.waitingMacroCount)
        assertTrue(planTriggers(listOf(macro("p", Trigger("power.connected")))).needsService)
    }

    @Test
    fun everyBelowTheFloorIsRaisedAndReported() {
        val plan = planTriggers(
            listOf(macro("fast", Trigger("time.every", mapOf("interval" to "30s"))), macro("slow", Trigger("time.every", mapOf("interval" to "2h")))),
        )
        val fast = plan.registrations.first { it.macroId == "fast" }.spec as TriggerSpec.Every
        assertEquals(MIN_EVERY_MILLIS, fast.intervalMillis)
        assertEquals(30_000L, fast.requestedMillis)
        assertEquals(7_200_000L, (plan.registrations.first { it.macroId == "slow" }.spec as TriggerSpec.Every).intervalMillis)
        assertEquals(listOf(PlanProblem("fast", 0, "time.every", ProblemKind.INTERVAL_RAISED)), plan.problems)
    }

    @Test
    fun valuesThatCannotBeResolvedAreReportedNotDropped() {
        val plan = planTriggers(
            listOf(
                macro("a", Trigger("time.at", mapOf("at" to "{{vars.when}}"))),
                macro("b", Trigger("time.at", mapOf("at" to "25:00"))),
                macro("c", Trigger("battery.level", mapOf("percent" to "{{vars.p}}"))),
                macro("d", Trigger("battery.level", mapOf("percent" to 101))),
                macro("e", Trigger("time.every", mapOf("interval" to "soon"))),
                macro("f", Trigger("intent.received", mapOf("action" to "{{vars.a}}"))),
                macro("g", Trigger("intent.received", mapOf("action" to "android.intent.action.BATTERY_LOW"))),
            ),
        )
        assertTrue(plan.registrations.isEmpty())
        assertEquals(
            listOf("a", "b", "c", "d", "e", "f", "g"),
            plan.problems.map { it.macroId },
        )
        assertEquals(ProblemKind.ACTION_NOT_ALLOWED, plan.problems.last().kind)
        assertTrue(plan.problems.dropLast(1).all { it.kind == ProblemKind.UNRESOLVED_VALUE })
    }

    @Test
    fun everyTriggerOfAMacroIsRegisteredUnderItsOwnIndex() {
        val plan = planTriggers(
            listOf(macro("m", Trigger("power.connected"), Trigger("battery.level", mapOf("percent" to 15)), Trigger("intent.received", mapOf("action" to "x.y")))),
        )
        assertEquals(listOf("m#0", "m#1", "m#2"), plan.registrations.map { it.key })
        assertTrue(plan.usesIntent)
        assertEquals(1, plan.waitingMacroCount)
    }

    @Test
    fun triggerValuesCarryTheDocumentedFields() {
        val now = Instant.parse("2026-11-27T01:02:03Z")
        assertEquals(mapOf("at" to "08:05", "fired_at" to now.toString()), TriggerEvents.at(TriggerSpec.At(8, 5), now).values)
        assertEquals(
            mapOf("percent" to 19L, "threshold" to 20L, "fired_at" to now.toString()),
            TriggerEvents.battery(TriggerSpec.BatteryLevel(20), 19, now).values,
        )
        val intent = TriggerEvents.intent("a.b", mapOf("x" to "{{vars.t}}"), now)
        assertEquals("intent.received", intent.typeId)
        assertEquals(mapOf("action" to "a.b", "extras" to mapOf("x" to "{{vars.t}}"), "fired_at" to now.toString()), intent.values)
        assertNull(TriggerEvents.boot(now).values["extras"])
    }
}
