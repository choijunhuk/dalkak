package app.dalkak.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthDeliveryTest {
    private fun input(
        undelivered: Int = 0, hours: Long = 0, queued: Int = 0, macro: String? = null,
    ) = HealthInput(
        needsService = false, usesExactTime = false, usesIntentTrigger = false, usesNotifications = false,
        serviceRunning = true, batteryOptimizationIgnored = true, canScheduleExactAlarms = true, notificationsAllowed = true,
        intentTriggersEnabled = true, systemIssuesLast24h = 0, problemTriggers = 0, unreadableFiles = 0,
        undelivered = undelivered, oldestUndeliveredHours = hours, oldestUndeliveredMacroId = macro, queuedDeliveries = queued,
    )

    @Test
    fun requestsThatCouldNotBeDeliveredNeedAttentionAndSayHowOldTheOldestIs() {
        val report = HealthCheck.evaluate(input(undelivered = 3, hours = 26, macro = "deposit"))
        val item = report.items.single { it.id == HealthItemId.UNDELIVERED }
        assertEquals(HealthLevel.ATTENTION, item.level)
        assertEquals(3, item.count)
        assertEquals(26L, item.detail)
        assertEquals(HealthAction.OPEN_RUNS, item.action)
        assertEquals("deposit", item.target)
        assertEquals(HealthLevel.ATTENTION, report.level)
    }

    @Test
    fun waitingRequestsAreOnlyInformation() {
        val report = HealthCheck.evaluate(input(queued = 2))
        val item = report.items.single { it.id == HealthItemId.DELIVERY_QUEUED }
        assertEquals(HealthLevel.OK, item.level)
        assertEquals(2, item.count)
        assertNull(item.action)
        assertEquals(HealthLevel.OK, report.level)
    }

    @Test
    fun nothingIsShownWhenTheQueueIsEmpty() {
        val ids = HealthCheck.evaluate(input()).items.map { it.id }
        assertTrue(HealthItemId.UNDELIVERED !in ids && HealthItemId.DELIVERY_QUEUED !in ids)
    }
}
