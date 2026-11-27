package app.dalkak

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.w3c.dom.Element

class AppManifestTest {
    private val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/AndroidManifest.xml"))

    private fun name(element: Element) = element.getAttribute("android:name")

    @Test
    fun appDeclaresOnlyTheReasonedPermissions() {
        val permissions = manifest.getElementsByTagName("uses-permission")
        // Every addition needs a reason in docs/DEVLOG.md. A permission nobody asked for must fail this test.
        assertEquals(
            setOf(
                "android.permission.INTERNET",
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
                "android.permission.RECEIVE_BOOT_COMPLETED",
                "android.permission.SCHEDULE_EXACT_ALARM",
                "android.permission.WAKE_LOCK",
                "android.permission.SYSTEM_ALERT_WINDOW",
                "android.permission.ACCESS_NOTIFICATION_POLICY",
                "android.permission.ACCESS_NETWORK_STATE",
                "android.permission.VIBRATE",
            ),
            (0 until permissions.length).map { name(permissions.item(it) as Element) }.toSet(),
        )
    }

    @Test
    fun packageVisibilityIsTheLauncherQueryAndTheTtsServiceQueryAndNeverAllPackages() {
        val queries = manifest.getElementsByTagName("queries").item(0) as Element
        val intents = queries.getElementsByTagName("intent")
        assertEquals(2, intents.length)
        fun names(intent: Element, tag: String) = (0 until intent.getElementsByTagName(tag).length).map { name(intent.getElementsByTagName(tag).item(it) as Element) }
        val launcher = intents.item(0) as Element
        assertEquals(listOf("android.intent.action.MAIN"), names(launcher, "action"))
        assertEquals(listOf("android.intent.category.LAUNCHER"), names(launcher, "category"))
        val speech = intents.item(1) as Element
        assertEquals(listOf("android.intent.action.TTS_SERVICE"), names(speech, "action"))
        assertEquals(emptyList<String>(), names(speech, "category"))
        assertEquals(0, queries.getElementsByTagName("package").length)
        assertEquals(0, queries.getElementsByTagName("provider").length)
    }

    @Test
    fun onlyTheLauncherTheTileAndThePickerAreExportedAndTheTileIsProtected() {
        val application = manifest.getElementsByTagName("application").item(0) as Element
        assertEquals(".DalkakApplication", name(application))
        val components = listOf("activity", "service", "receiver", "provider", "activity-alias")
            .flatMap { tag -> (0 until manifest.getElementsByTagName(tag).length).map { manifest.getElementsByTagName(tag).item(it) as Element } }
        assertEquals(
            setOf(
                ".MainActivity", ".service.BackgroundService", ".triggers.DalkakNotificationListener",
                ".triggers.AlarmReceiver", ".triggers.BootReceiver",
                ".launchers.LauncherWidgetProvider", ".launchers.LauncherTapReceiver",
                ".launchers.LauncherTileService", ".launchers.LauncherPickerActivity",
            ),
            components.map(::name).toSet(),
        )
        // The intent filter alone must not export a component: every one says exported explicitly.
        val exported = components.filter { it.getAttribute("android:exported") == "true" }.map(::name)
        assertEquals(setOf(".MainActivity", ".launchers.LauncherTileService", ".launchers.LauncherPickerActivity"), exported.toSet())
        components.forEach { assertEquals(name(it), true, it.hasAttribute("android:exported")) }
    }

    @Test
    fun theTileIsProtectedByTheSystemBindPermissionAndTheWidgetPartsAreNotExported() {
        val services = manifest.getElementsByTagName("service")
        val tile = (0 until services.length).map { services.item(it) as Element }.first { name(it) == ".launchers.LauncherTileService" }
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", tile.getAttribute("android:permission"))
        assertEquals(listOf("android.service.quicksettings.action.QS_TILE"), actionsOf(tile))
        val receivers = manifest.getElementsByTagName("receiver")
        fun receiver(name: String) = (0 until receivers.length).map { receivers.item(it) as Element }.first { name(it) == name }
        val provider = receiver(".launchers.LauncherWidgetProvider")
        assertEquals("false", provider.getAttribute("android:exported"))
        assertEquals(listOf("android.appwidget.action.APPWIDGET_UPDATE"), actionsOf(provider))
        // The press receiver takes explicit intents only.
        val tap = receiver(".launchers.LauncherTapReceiver")
        assertEquals("false", tap.getAttribute("android:exported"))
        assertEquals(0, tap.getElementsByTagName("intent-filter").length)
    }

    @Test
    fun thePickerAnswersOnlyTheWidgetConfigureAndTheTilePreferencesActions() {
        val activities = manifest.getElementsByTagName("activity")
        val picker = (0 until activities.length).map { activities.item(it) as Element }.first { name(it) == ".launchers.LauncherPickerActivity" }
        assertEquals(
            setOf("android.appwidget.action.APPWIDGET_CONFIGURE", "android.service.quicksettings.action.QS_TILE_PREFERENCES"),
            actionsOf(picker).toSet(),
        )
    }

    private fun actionsOf(element: Element) =
        (0 until element.getElementsByTagName("action").length).map { name(element.getElementsByTagName("action").item(it) as Element) }

    @Test
    fun theServiceIsASpecialUseForegroundServiceWithItsReason() {
        val service = manifest.getElementsByTagName("service").item(0) as Element
        assertEquals("specialUse", service.getAttribute("android:foregroundServiceType"))
        val property = service.getElementsByTagName("property").item(0) as Element
        assertEquals("android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE", property.getAttribute("android:name"))
        assertEquals(false, property.getAttribute("android:value").isBlank())
    }

    @Test
    fun theNotificationListenerIsProtectedByTheBindPermissionAndNotExported() {
        val services = manifest.getElementsByTagName("service")
        val listener = (0 until services.length).map { services.item(it) as Element }.first { name(it) == ".triggers.DalkakNotificationListener" }
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", listener.getAttribute("android:permission"))
        assertEquals("false", listener.getAttribute("android:exported"))
        val actions = listener.getElementsByTagName("action")
        assertEquals(
            listOf("android.service.notification.NotificationListenerService"),
            (0 until actions.length).map { name(actions.item(it) as Element) },
        )
        // Neither Wi-Fi state nor location is asked for: the Wi-Fi triggers read no network name.
        val permissions = manifest.getElementsByTagName("uses-permission")
        val declared = (0 until permissions.length).map { name(permissions.item(it) as Element) }
        assertEquals(false, "android.permission.ACCESS_WIFI_STATE" in declared)
        assertEquals(false, declared.any { "LOCATION" in it })
    }

    @Test
    fun theBootReceiverListensOnlyForBootReplacementClockChangesAndTheExactAlarmSetting() {
        val receivers = manifest.getElementsByTagName("receiver")
        val boot = (0 until receivers.length).map { receivers.item(it) as Element }.first { name(it) == ".triggers.BootReceiver" }
        val actions = boot.getElementsByTagName("action")
        assertEquals(
            setOf(
                "android.intent.action.BOOT_COMPLETED",
                "android.intent.action.MY_PACKAGE_REPLACED",
                "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
                "android.intent.action.TIME_SET",
                "android.intent.action.TIMEZONE_CHANGED",
            ),
            (0 until actions.length).map { name(actions.item(it) as Element) }.toSet(),
        )
        // The alarm receiver takes explicit intents only.
        val alarm = (0 until receivers.length).map { receivers.item(it) as Element }.first { name(it) == ".triggers.AlarmReceiver" }
        assertEquals(0, alarm.getElementsByTagName("intent-filter").length)
        assertNull(alarm.getAttribute("android:permission").takeIf { it.isNotEmpty() })
    }
}
