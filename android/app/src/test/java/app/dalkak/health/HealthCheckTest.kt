package app.dalkak.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthCheckTest {
    private val quiet = HealthInput(
        needsService = false, usesExactTime = false, usesIntentTrigger = false, usesNotifications = false,
        serviceRunning = false, batteryOptimizationIgnored = false, canScheduleExactAlarms = false,
        notificationsAllowed = false, intentTriggersEnabled = false,
        systemIssuesLast24h = 0, problemTriggers = 0, unreadableFiles = 0,
    )

    private fun ids(report: HealthReport) = report.items.map { it.id }

    @Test
    fun aNotificationMacroWithNotificationAccessOffAsksForTheSystemSettingAndNeedsNoService() {
        val off = HealthCheck.evaluate(quiet.copy(usesNotificationTrigger = true, notificationAccessAllowed = false))
        val item = off.items.single { it.id == HealthItemId.NOTIFICATION_ACCESS }
        assertEquals(HealthLevel.ATTENTION, item.level)
        assertEquals(HealthAction.OPEN_NOTIFICATION_ACCESS_SETTINGS, item.action)
        assertEquals(HealthLevel.ATTENTION, off.level)
        // The listener is bound by the system: the service and its items are not asked about.
        assertFalse(HealthItemId.SERVICE in ids(off))

        val on = HealthCheck.evaluate(quiet.copy(usesNotificationTrigger = true, notificationAccessAllowed = true))
        assertNull(on.items.single { it.id == HealthItemId.NOTIFICATION_ACCESS }.action)
        assertEquals(HealthLevel.OK, on.level)
        // Nothing is said when no macro waits for notifications.
        assertFalse(HealthItemId.NOTIFICATION_ACCESS in ids(HealthCheck.evaluate(quiet.copy(notificationAccessAllowed = false))))
    }

    @Test
    fun wifiTriggersThatNameANetworkAreReportedWithTheirReasonAndAMacroToOpen() {
        val report = HealthCheck.evaluate(quiet.copy(unsupportedSsidTriggers = 2, firstUnsupportedSsidMacroId = "home"))
        val item = report.items.single { it.id == HealthItemId.WIFI_NAME_UNSUPPORTED }
        assertEquals(2, item.count)
        assertEquals(HealthAction.OPEN_EDITOR, item.action)
        assertEquals("home", item.target)
        assertFalse(HealthItemId.WIFI_NAME_UNSUPPORTED in ids(HealthCheck.evaluate(quiet)))
    }

    @Test
    fun withoutBackgroundTriggersNothingIsSaidAboutTheService() {
        val report = HealthCheck.evaluate(quiet)
        assertEquals(HealthLevel.OK, report.level)
        assertEquals(false, report.usesBackground)
        // The device facts are all "bad" in the input and still not shown: no macro uses them.
        assertEquals(listOf(HealthItemId.INTERRUPTED_RUNS), ids(report))
    }

    @Test
    fun aRunningServiceWithEverythingGrantedIsOk() {
        val report = HealthCheck.evaluate(
            quiet.copy(
                needsService = true, usesExactTime = true, usesIntentTrigger = true, serviceRunning = true,
                batteryOptimizationIgnored = true, canScheduleExactAlarms = true, notificationsAllowed = true, intentTriggersEnabled = true,
            ),
        )
        assertEquals(HealthLevel.OK, report.level)
        assertTrue(report.usesBackground)
        assertEquals(
            listOf(
                HealthItemId.SERVICE, HealthItemId.BATTERY_OPTIMIZATION, HealthItemId.EXACT_ALARM,
                HealthItemId.NOTIFICATIONS, HealthItemId.INTENT_SETTING, HealthItemId.INTERRUPTED_RUNS,
            ),
            ids(report),
        )
        // Items that are fine have no button.
        assertTrue(report.items.all { it.action == null })
    }

    @Test
    fun aStoppedServiceIsStoppedAndOffersARestart() {
        val report = HealthCheck.evaluate(quiet.copy(needsService = true, serviceRunning = false, batteryOptimizationIgnored = true, notificationsAllowed = true))
        assertEquals(HealthLevel.STOPPED, report.level)
        assertEquals(HealthAction.RESTART_SERVICE, report.items.first { it.id == HealthItemId.SERVICE }.action)
    }

    @Test
    fun missingPermissionsAreAttentionWithTheirOwnButton() {
        val report = HealthCheck.evaluate(
            quiet.copy(needsService = true, usesExactTime = true, usesIntentTrigger = true, serviceRunning = true),
        )
        assertEquals(HealthLevel.ATTENTION, report.level)
        fun action(id: HealthItemId) = report.items.first { it.id == id }.action
        assertEquals(HealthAction.OPEN_BATTERY_SETTINGS, action(HealthItemId.BATTERY_OPTIMIZATION))
        assertEquals(HealthAction.OPEN_EXACT_ALARM_SETTINGS, action(HealthItemId.EXACT_ALARM))
        assertEquals(HealthAction.REQUEST_NOTIFICATIONS, action(HealthItemId.NOTIFICATIONS))
        assertEquals(HealthAction.OPEN_DEVELOPER_SETTINGS, action(HealthItemId.INTENT_SETTING))
        assertNull(action(HealthItemId.SERVICE))
    }

    @Test
    fun exactAlarmRowOnlyAppearsForTimeAtMacros() {
        assertTrue(HealthItemId.EXACT_ALARM !in ids(HealthCheck.evaluate(quiet.copy(needsService = true, serviceRunning = true))))
        assertTrue(HealthItemId.INTENT_SETTING !in ids(HealthCheck.evaluate(quiet.copy(needsService = true, serviceRunning = true))))
    }

    @Test
    fun notificationRowAppearsForMacrosThatNotifyEvenWithoutAService() {
        val report = HealthCheck.evaluate(quiet.copy(usesNotifications = true, notificationsAllowed = false))
        assertEquals(HealthLevel.ATTENTION, report.level)
        assertTrue(HealthItemId.NOTIFICATIONS in ids(report))
        assertTrue(HealthItemId.SERVICE !in ids(report))
    }

    @Test
    fun interruptedRunsInTheLastDayAreAttentionAndOpenThatMacro() {
        val report = HealthCheck.evaluate(quiet.copy(systemIssuesLast24h = 3, latestIssueMacroId = "deposit"))
        assertEquals(HealthLevel.ATTENTION, report.level)
        val item = report.items.single()
        assertEquals(3, item.count)
        assertEquals(HealthAction.OPEN_RUNS, item.action)
        assertEquals("deposit", item.target)
    }

    @Test
    fun unreadableFilesAndUnregisteredTriggersAreAttention() {
        val report = HealthCheck.evaluate(quiet.copy(unreadableFiles = 2, problemTriggers = 1))
        assertEquals(HealthLevel.ATTENTION, report.level)
        assertEquals(2, report.items.first { it.id == HealthItemId.UNREADABLE_FILES }.count)
        assertEquals(1, report.items.first { it.id == HealthItemId.TRIGGER_PROBLEMS }.count)
    }

    @Test
    fun stoppedBeatsAttention() {
        val report = HealthCheck.evaluate(quiet.copy(needsService = true, serviceRunning = false, systemIssuesLast24h = 1))
        assertEquals(HealthLevel.STOPPED, report.level)
    }

    @Test
    fun aScheduleThatCouldNotBeSavedAndDamagedLedgerFilesAreAttention() {
        val report = HealthCheck.evaluate(quiet.copy(scheduleSaveFailed = true, ledgerDamage = 2))
        assertEquals(HealthLevel.ATTENTION, report.level)
        assertTrue(report.items.any { it.id == HealthItemId.SCHEDULE_SAVE_FAILED })
        assertEquals(2, report.items.first { it.id == HealthItemId.LEDGER_DAMAGE }.count)
    }

    @Test
    fun aLastingProblemIsToldAtMostOnceADayAcrossStarts() {
        val saved = HashMap<String, Long>()
        var now = 1_000_000_000L
        fun gate() = app.dalkak.runtime.DailyGate({ saved[it] ?: 0L }, { key, time -> saved[key] = time }, { now })
        assertTrue(gate().allow("ledger_unreadable"))
        // A new process (a new gate) the same day: not again. Another problem is its own.
        assertFalse(gate().allow("ledger_unreadable"))
        assertTrue(gate().allow("schedule_save_failed"))
        now += 23L * 3_600_000L
        assertFalse(gate().allow("ledger_unreadable"))
        now += 2L * 3_600_000L
        assertTrue(gate().allow("ledger_unreadable"))
        // A clock set back does not silence it for good.
        now -= 30L * 24 * 3_600_000L
        assertTrue(gate().allow("ledger_unreadable"))
    }
}
