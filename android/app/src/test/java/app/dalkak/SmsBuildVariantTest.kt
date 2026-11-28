package app.dalkak

import app.dalkak.actions.ANDROID_ACTION_IDS
import app.dalkak.actions.SmsPermissions
import app.dalkak.engine.registry.BuildVariant
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import app.dalkak.health.DeviceNeeds
import app.dalkak.health.HealthCheck
import app.dalkak.health.HealthInput
import app.dalkak.health.HealthItemId
import app.dalkak.health.HealthLevel
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** What the two builds differ in. Each of these runs in both `testPlayDebugUnitTest` and `testFullDebugUnitTest`. */
class SmsBuildVariantTest {
    private fun manifest(path: String) = File(path).takeIf { it.exists() }?.let { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
    private fun names(document: org.w3c.dom.Document, tag: String) =
        (0 until document.getElementsByTagName(tag).length).map { (document.getElementsByTagName(tag).item(it) as Element).getAttribute("android:name") }

    @Test
    fun theSharedManifestHasNoTextMessagePermissionOrComponent() {
        val main = manifest("src/main/AndroidManifest.xml")!!
        assertTrue("android.permission.VIBRATE" in names(main, "uses-permission"))
        assertTrue(names(main, "uses-permission").none { "SMS" in it })
        assertTrue(names(main, "receiver").none { "Sms" in it })
        assertFalse("BROADCAST_SMS" in File("src/main/AndroidManifest.xml").readText())
    }

    @Test
    fun onlyTheFullManifestDeclaresTheTwoPermissionsAndTheProtectedReceiver() {
        val full = manifest("src/full/AndroidManifest.xml")!!
        assertEquals(setOf("android.permission.RECEIVE_SMS", "android.permission.SEND_SMS"), names(full, "uses-permission").toSet())
        val receivers = full.getElementsByTagName("receiver")
        assertEquals(1, receivers.length)
        val receiver = receivers.item(0) as Element
        assertEquals(".triggers.SmsReceiver", receiver.getAttribute("android:name"))
        // Exported because the system sends the broadcast; BROADCAST_SMS keeps every other sender out.
        assertEquals("true", receiver.getAttribute("android:exported"))
        assertEquals("android.permission.BROADCAST_SMS", receiver.getAttribute("android:permission"))
        assertEquals(listOf("android.provider.Telephony.SMS_RECEIVED"), names(full, "action"))
        // Nothing else of the play build's manifest folder exists.
        assertNull(manifest("src/play/AndroidManifest.xml"))
    }

    @Test
    fun theMergedManifestOfThisBuildMatchesItsVariant() {
        // The check task has run before the unit tests (build.gradle.kts); here the generated file is read again.
        val variant = if (BuildConfig.IS_FULL) "full" else "play"
        val merged = File("build/intermediates/merged_manifests/${variant}Debug/process${variant.replaceFirstChar { it.uppercase() }}DebugManifest/AndroidManifest.xml")
        assertTrue("merged manifest not generated: ${merged.path}", merged.exists())
        val document = manifest(merged.path)!!
        val permissions = names(document, "uses-permission").toSet()
        val receivers = names(document, "receiver")
        if (BuildConfig.IS_FULL) {
            assertTrue(SmsPermissions.ALL.all { it in permissions })
            assertTrue("app.dalkak.triggers.SmsReceiver" in receivers)
        } else {
            assertTrue(permissions.none { "SMS" in it })
            assertTrue(receivers.none { "Sms" in it })
        }
    }

    @Test
    fun thePlayBuildHasNoSmsClassAndTheFullBuildHasThem() {
        fun exists(name: String) = try { Class.forName(name); true } catch (_: ClassNotFoundException) { false }
        assertEquals(BuildConfig.IS_FULL, exists("app.dalkak.triggers.SmsReceiver"))
        assertEquals(BuildConfig.IS_FULL, exists("app.dalkak.actions.AndroidSmsPort"))
        assertTrue(exists("app.dalkak.actions.SmsPlatform"))
    }

    @Test
    fun smsIsRegisteredAsFullOnlyAndRunsOnlyInTheFullBuild() {
        val definitions = listOf("sms.received", "sms.send").map { id -> Registry.definitions.single { it.id == id } }
        definitions.forEach { assertEquals(setOf(BuildVariant.FULL), it.variants) }
        assertEquals(BuildConfig.IS_FULL, "sms.send" in ANDROID_ACTION_IDS)
        assertTrue("vibrate" in ANDROID_ACTION_IDS)
    }

    private fun doc(whenClause: String, steps: String) = (MacroParser().parse(
        "dalkak: 1\nid: s\nname: s\nversion: 1.0.0\nwhen: $whenClause\ndo:\n$steps",
    ) as ParseResult.Success).document

    @Test
    fun theNeededPermissionsComeFromTheTriggersAndStepsOfTheMacro() {
        val both = doc("[{ sms.received: {} }]", "  - sms.send: {to: '01012345678', text: hi}\n")
        assertEquals(SmsPermissions.ALL, SmsPermissions.neededBy(both))
        val receiveOnly = doc("[{ sms.received: {} }]", "  - log: {message: x}\n")
        assertEquals(setOf(SmsPermissions.RECEIVE), SmsPermissions.neededBy(receiveOnly))
        val none = doc("[{ manual: {} }]", "  - vibrate: {for: 1s}\n")
        assertTrue(SmsPermissions.neededBy(none).isEmpty())
        assertFalse(SmsPermissions.usesSms(none))
        assertTrue(DeviceNeeds.of(listOf(both)).sendsSms)
        assertFalse(DeviceNeeds.of(listOf(receiveOnly)).sendsSms)
    }

    @Test
    fun theStatusCheckShowsAMissingTextMessagePermissionOnlyForTheMacroThatUsesIt() {
        val base = HealthInput(
            needsService = false, usesExactTime = false, usesIntentTrigger = false, usesNotifications = false, serviceRunning = true,
            batteryOptimizationIgnored = true, canScheduleExactAlarms = true, notificationsAllowed = true, intentTriggersEnabled = true,
            systemIssuesLast24h = 0, problemTriggers = 0, unreadableFiles = 0,
        )
        fun ids(input: HealthInput) = HealthCheck.evaluate(input).items.map { it.id }
        assertFalse(ids(base).any { it == HealthItemId.SMS_RECEIVE_PERMISSION || it == HealthItemId.SMS_SEND_PERMISSION })
        val missing = HealthCheck.evaluate(base.copy(usesSmsReceive = true, smsReceiveAllowed = false, usesSmsSend = true, smsSendAllowed = false))
        assertEquals(HealthLevel.ATTENTION, missing.level)
        assertEquals(
            listOf(HealthItemId.SMS_RECEIVE_PERMISSION, HealthItemId.SMS_SEND_PERMISSION),
            missing.items.filter { it.action != null }.map { it.id },
        )
        val granted = HealthCheck.evaluate(base.copy(usesSmsReceive = true, usesSmsSend = true))
        assertEquals(HealthLevel.OK, granted.level)
        assertTrue(granted.items.none { it.action != null })
    }
}
