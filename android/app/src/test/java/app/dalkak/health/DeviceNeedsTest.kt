package app.dalkak.health

import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceNeedsTest {
    private fun doc(steps: String, onError: String = "") = (MacroParser().parse(
        "dalkak: 1\nid: sample\nname: S\nversion: 1.0.0\nwhen: [{manual: {}}]\ndo:\n$steps" +
            if (onError.isEmpty()) "" else "on_error:\n$onError",
    ) as ParseResult.Success).document

    @Test
    fun screenActionsAreFoundAtAnyDepthAndInOnError() {
        assertTrue(DeviceNeeds.of(listOf(doc("  - url.open: {url: 'https://example.com'}\n"))).opensScreens)
        assertTrue(DeviceNeeds.of(listOf(doc("  - repeat: {times: 2, do: [{app.open: {package: com.example}}]}\n"))).opensScreens)
        assertTrue(
            DeviceNeeds.of(listOf(doc("  - log: {message: hi}\n", "  - settings.open_panel: {panel: wifi}\n"))).opensScreens,
        )
        assertEquals(
            DeviceNeeds(opensScreens = false, mayBeSilent = false),
            DeviceNeeds.of(listOf(doc("  - log: {message: hi}\n"), doc("  - notify: {title: a, text: b}\n"))),
        )
    }

    @Test
    fun onlyASilentOrUnknownRingerModeNeedsDoNotDisturbAccess() {
        assertTrue(DeviceNeeds.of(listOf(doc("  - ringer.set: {mode: silent}\n"))).mayBeSilent)
        assertTrue(DeviceNeeds.of(listOf(doc("  - ringer.set: {mode: '{{trigger.mode}}'}\n"))).mayBeSilent)
        assertFalse(DeviceNeeds.of(listOf(doc("  - ringer.set: {mode: vibrate}\n"))).mayBeSilent)
        assertFalse(DeviceNeeds.of(listOf(doc("  - ringer.set: {mode: normal}\n"))).mayBeSilent)
    }

    @Test
    fun theStatusCheckShowsTheTwoItemsOnlyWhenTheMacrosNeedThem() {
        val quiet = HealthInput(
            needsService = false, usesExactTime = false, usesIntentTrigger = false, usesNotifications = false,
            serviceRunning = false, batteryOptimizationIgnored = false, canScheduleExactAlarms = false,
            notificationsAllowed = false, intentTriggersEnabled = false,
            systemIssuesLast24h = 0, problemTriggers = 0, unreadableFiles = 0,
            overlayAllowed = false, policyAccessAllowed = false,
        )
        // Permissions are off in this input, but no macro uses them: nothing is said.
        assertEquals(listOf(HealthItemId.INTERRUPTED_RUNS), HealthCheck.evaluate(quiet).items.map { it.id })

        val report = HealthCheck.evaluate(quiet.copy(opensScreens = true, usesSilentRinger = true))
        assertEquals(HealthLevel.ATTENTION, report.level)
        val overlay = report.items.single { it.id == HealthItemId.OVERLAY_PERMISSION }
        assertEquals(HealthAction.OPEN_OVERLAY_SETTINGS, overlay.action)
        assertEquals(HealthLevel.ATTENTION, overlay.level)
        val policy = report.items.single { it.id == HealthItemId.POLICY_ACCESS }
        assertEquals(HealthAction.OPEN_POLICY_SETTINGS, policy.action)

        val allowed = HealthCheck.evaluate(quiet.copy(opensScreens = true, usesSilentRinger = true, overlayAllowed = true, policyAccessAllowed = true))
        assertEquals(HealthLevel.OK, allowed.level)
        assertTrue(allowed.items.filter { it.id in setOf(HealthItemId.OVERLAY_PERMISSION, HealthItemId.POLICY_ACCESS) }.all { it.action == null })
    }
}
