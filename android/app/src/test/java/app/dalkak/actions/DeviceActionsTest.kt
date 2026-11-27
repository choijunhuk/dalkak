package app.dalkak.actions

import app.dalkak.BuildConfig
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import app.dalkak.engine.run.BuiltIns
import app.dalkak.engine.spi.ActionFailure
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private const val SECRET = "S3CRET-token-9f2b"

private class FakeScreen : ScreenPort {
    var launchable = true
    var restricted = true
    var visible = false
    var overlay = false
    var notify = false
    var openRefused = false
    var notifyRefused = false
    val opened = mutableListOf<ScreenTarget>()
    val notified = mutableListOf<ScreenTarget>()

    override fun isAppLaunchable(packageName: String) = launchable
    override fun backgroundStartsRestricted() = restricted
    override fun appVisible() = visible
    override fun canDrawOverApps() = overlay
    override fun canNotify() = notify
    override fun open(target: ScreenTarget) {
        if (openRefused) throw OpenRefused()
        opened += target
    }

    override fun notifyToOpen(target: ScreenTarget) {
        if (notifyRefused) throw SecurityException()
        notified += target
    }
}

private class FakeClipboard : ClipboardPort {
    var failure: RuntimeException? = null
    val clips = mutableListOf<Pair<String, Boolean>>()
    override fun set(text: String, sensitive: Boolean) {
        failure?.let { throw it }
        clips += text to sensitive
    }
}

private class FakeVolume : VolumePort {
    var range: IntRange? = 0..15
    var failure: RuntimeException? = null
    val calls = mutableListOf<Pair<String, Int>>()
    val steps = mutableMapOf<String, Int>()
    // The system drops the write without a word.
    var ignoresWrites = false
    override fun range(stream: String) = range
    override fun set(stream: String, step: Int) {
        failure?.let { throw it }
        calls += stream to step
        if (!ignoresWrites) steps[stream] = step
    }

    override fun read(stream: String) = steps[stream] ?: -1
}

private class FakeRinger : RingerPort {
    var policy = false
    var vibrator = true
    var failure: RuntimeException? = null
    val modes = mutableListOf<String>()
    var fixed = false
    var current = "normal"
    // Do Not Disturb or the device keeps the old mode without an error.
    var ignoresWrites = false
    override fun policyAccessGranted() = policy
    override fun hasVibrator() = vibrator
    override fun volumeFixed() = fixed
    override fun set(mode: String) {
        failure?.let { throw it }
        modes += mode
        if (!ignoresWrites) current = mode
    }

    override fun mode() = current
}

private class FakeMacros : MacroSwitch {
    var result = MacroSwitchResult.DONE
    val calls = mutableListOf<Pair<String, Boolean>>()
    override suspend fun setEnabled(id: String, enabled: Boolean): MacroSwitchResult {
        calls += id to enabled
        return result
    }
}

class DeviceActionsTest {
    private val screen = FakeScreen()
    private val clipboard = FakeClipboard()
    private var torch = TorchResult.DONE
    private val torchCalls = mutableListOf<Boolean>()
    private val volume = FakeVolume()
    private val ringer = FakeRinger()
    private val macros = FakeMacros()
    private var speech = SpeechPort { }
    private val spoken = mutableListOf<String>()

    // The failure text is the failure's own name: a test can tell which one it got, and a parameter can never be in it.
    private val actions = DeviceActions(
        { it.name }, screen, clipboard, { torchCalls += it; torch }, volume, ringer,
        { spoken += it; speech.speak(it) }, macros,
    )

    private fun failure(block: suspend () -> Unit): String = runBlocking {
        try {
            block()
            fail("an ActionFailure was expected")
            ""
        } catch (failure: ActionFailure) {
            failure.message.orEmpty()
        }
    }

    // ---- screen-opening actions: open at once, notification instead, neither ----------------------------

    @Test
    fun aVisibleAppOpensTheScreenAtOnce() = runBlocking {
        screen.visible = true
        assertEquals(mapOf("opened" to "screen"), actions.appOpen(mapOf("package" to "com.example.app")))
        assertEquals(listOf<ScreenTarget>(ScreenTarget.App("com.example.app")), screen.opened)
        assertTrue(screen.notified.isEmpty())
    }

    @Test
    fun displayOverOtherAppsOpensTheScreenFromTheBackground() = runBlocking {
        screen.overlay = true
        assertEquals(mapOf("opened" to "screen"), actions.urlOpen(mapOf("url" to "https://example.com/a?b=1")))
        assertEquals(listOf<ScreenTarget>(ScreenTarget.Url("https://example.com/a?b=1")), screen.opened)
    }

    @Test
    fun beforeAndroid10TheScreenOpensAtOnceWithoutAnyPermission() = runBlocking {
        screen.restricted = false
        assertEquals(mapOf("opened" to "screen"), actions.settingsOpenPanel(mapOf("panel" to "nfc")))
        assertEquals(listOf<ScreenTarget>(ScreenTarget.Panel("nfc")), screen.opened)
    }

    @Test
    fun fromTheBackgroundWithoutOverlayANotificationOpensTheScreenAndTheStepSucceeds() = runBlocking {
        screen.notify = true
        assertEquals(mapOf("opened" to "notification"), actions.appOpen(mapOf("package" to "com.example.app")))
        assertEquals(mapOf("opened" to "notification"), actions.urlOpen(mapOf("url" to "http://example.com")))
        assertEquals(mapOf("opened" to "notification"), actions.settingsOpenPanel(mapOf("panel" to "wifi")))
        assertTrue(screen.opened.isEmpty())
        assertEquals(
            listOf(ScreenTarget.App("com.example.app"), ScreenTarget.Url("http://example.com"), ScreenTarget.Panel("wifi")),
            screen.notified,
        )
    }

    @Test
    fun withNeitherOverlayNorNotificationsTheStepFailsAndSaysTwoWaysOut() {
        listOf<suspend () -> Unit>(
            { actions.appOpen(mapOf("package" to "com.example.app")) },
            { actions.urlOpen(mapOf("url" to "https://example.com")) },
            { actions.settingsOpenPanel(mapOf("panel" to "wifi")) },
        ).forEach { assertEquals(Failure.OPEN_BLOCKED.name, failure(it)) }
        assertTrue(screen.opened.isEmpty() && screen.notified.isEmpty())
        // The real text names both ways out.
        val text = stringsXml().substringAfter("name=\"fail_open_blocked\">").substringBefore("</string>")
        assertTrue(text.contains("다른 앱 위에 표시") && text.contains("알림"))
    }

    @Test
    fun aNotificationThatTheSystemRefusesIsTheBlockedFailure() {
        screen.notify = true
        screen.notifyRefused = true
        assertEquals(Failure.OPEN_BLOCKED.name, failure { actions.urlOpen(mapOf("url" to "https://example.com")) })
    }

    @Test
    fun anAppThatIsNotInstalledFailsWithoutOpeningAnything() {
        screen.visible = true
        screen.launchable = false
        assertEquals(Failure.APP_NOT_INSTALLED.name, failure { actions.appOpen(mapOf("package" to "com.missing")) })
        assertTrue(screen.opened.isEmpty() && screen.notified.isEmpty())
    }

    @Test
    fun aScreenTheSystemRefusesToStartFails() {
        screen.visible = true
        screen.openRefused = true
        assertEquals(Failure.OPEN_FAILED.name, failure { actions.settingsOpenPanel(mapOf("panel" to "volume")) })
    }

    @Test
    fun onlyHttpAndHttpsAddressesWithAHostOpen() {
        screen.visible = true
        listOf("ftp://example.com/a", "javascript:alert(1)", "file:///etc/hosts", "intent://x#Intent;end", "https://", "not a url", "")
            .forEach { assertEquals(it, Failure.URL_INVALID.name, failure { actions.urlOpen(mapOf("url" to it)) }) }
        assertTrue(screen.opened.isEmpty())
        runBlocking { actions.urlOpen(mapOf("url" to "HTTPS://Example.com")) }
        assertEquals(1, screen.opened.size)
    }

    // The system matches the scheme in lower case: the opened and the notified address both carry it that way.
    @Test
    fun anUpperCaseSchemeIsLoweredForTheOpenAndForTheNotification() = runBlocking {
        screen.visible = true
        actions.urlOpen(mapOf("url" to "HTTPS://Example.com/Path?Q=A"))
        screen.visible = false
        screen.notify = true
        actions.urlOpen(mapOf("url" to "HtTp://Example.com"))
        assertEquals(listOf<ScreenTarget>(ScreenTarget.Url("https://Example.com/Path?Q=A")), screen.opened)
        assertEquals(listOf<ScreenTarget>(ScreenTarget.Url("http://Example.com")), screen.notified)
    }

    // The port's canNotify is false for a channel turned off (IMPORTANCE_NONE) though the app's notifications are on;
    // the handler then takes the blocked failure instead of a notice nobody sees.
    @Test
    fun aTurnedOffNoticeChannelIsTheSameAsNoNoticeAtAll() {
        screen.notify = false
        assertEquals(Failure.OPEN_BLOCKED.name, failure { actions.urlOpen(mapOf("url" to "https://example.com")) })
        assertTrue(screen.notified.isEmpty())
    }

    @Test
    fun theSettingsPanelDefaultsToWifi() = runBlocking {
        screen.visible = true
        actions.settingsOpenPanel(emptyMap())
        assertEquals(listOf<ScreenTarget>(ScreenTarget.Panel("wifi")), screen.opened)
    }

    // ---- clipboard.set ---------------------------------------------------------------------------------------

    @Test
    fun theClipboardGetsTheTextMarkedSensitive() = runBlocking {
        assertEquals(emptyMap<String, Any?>(), actions.clipboardSet(mapOf("text" to SECRET)))
        assertEquals(listOf(SECRET to true), clipboard.clips)
    }

    @Test
    fun aClipboardTheSystemRefusesFailsWithoutTheText() {
        clipboard.failure = SecurityException(SECRET)
        val message = failure { actions.clipboardSet(mapOf("text" to SECRET)) }
        assertEquals(Failure.CLIPBOARD_FAILED.name, message)
        assertFalse(message.contains(SECRET))
        clipboard.failure = IllegalStateException(SECRET)
        assertEquals(Failure.CLIPBOARD_FAILED.name, failure { actions.clipboardSet(mapOf("text" to SECRET)) })
    }

    // ATOMIC starts the block even though the job is cancelled before it runs: that is the "cancelled before the step" case.
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    @Test
    fun aCancelledStepDoesNotTouchTheClipboardOrAnythingElse() = runBlocking {
        val job = launch(start = CoroutineStart.ATOMIC) {
            actions.clipboardSet(mapOf("text" to SECRET))
            actions.flashlightSet(mapOf("enabled" to true))
            actions.volumeSet(mapOf("level" to 10))
            actions.ringerSet(mapOf("mode" to "normal"))
        }
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(clipboard.clips.isEmpty() && torchCalls.isEmpty() && volume.calls.isEmpty() && ringer.modes.isEmpty())
    }

    // ---- flashlight.set --------------------------------------------------------------------------------------

    @Test
    fun theFlashlightGoesOnAndOff() = runBlocking {
        actions.flashlightSet(mapOf("enabled" to true))
        actions.flashlightSet(mapOf("enabled" to false))
        assertEquals(listOf(true, false), torchCalls)
    }

    @Test
    fun everyFlashlightProblemHasItsOwnMessage() {
        mapOf(
            TorchResult.NO_FLASH to Failure.FLASH_NONE, TorchResult.IN_USE to Failure.FLASH_IN_USE,
            TorchResult.DISABLED to Failure.FLASH_DISABLED, TorchResult.FAILED to Failure.FLASH_FAILED,
        ).forEach { (result, expected) ->
            torch = result
            assertEquals(expected.name, failure { actions.flashlightSet(mapOf("enabled" to true)) })
        }
    }

    // ---- volume.set ------------------------------------------------------------------------------------------

    @Test
    fun theLevelIsAPercentageOfTheStreamsRange() = runBlocking {
        actions.volumeSet(mapOf("level" to 0))
        actions.volumeSet(mapOf("level" to 50, "stream" to "ring"))
        actions.volumeSet(mapOf("level" to 100, "stream" to "alarm"))
        // 50% of 0..15 is 7.5, which rounds to 8; the stream defaults to music.
        assertEquals(listOf("music" to 0, "ring" to 8, "alarm" to 15), volume.calls)
    }

    @Test
    fun aStreamThatStartsAboveZeroKeepsItsLowestStep() = runBlocking {
        volume.range = 1..7
        actions.volumeSet(mapOf("level" to 0, "stream" to "voice_call"))
        actions.volumeSet(mapOf("level" to 100, "stream" to "voice_call"))
        assertEquals(listOf("voice_call" to 1, "voice_call" to 7), volume.calls)
    }

    @Test
    fun aDeviceWithFixedVolumeFails() {
        volume.range = null
        assertEquals(Failure.VOLUME_FIXED.name, failure { actions.volumeSet(mapOf("level" to 10)) })
    }

    @Test
    fun doNotDisturbBlockingTheChangeFailsWithTheReason() {
        volume.failure = SecurityException("Not allowed to change Do Not Disturb state")
        assertEquals(Failure.VOLUME_DND.name, failure { actions.volumeSet(mapOf("level" to 10, "stream" to "ring")) })
        volume.failure = IllegalArgumentException()
        assertEquals(Failure.VOLUME_FAILED.name, failure { actions.volumeSet(mapOf("level" to 10)) })
    }

    @Test
    fun aWriteTheSystemIgnoresFailsInsteadOfSucceeding() {
        volume.ignoresWrites = true
        assertEquals(Failure.DEVICE_REFUSED.name, failure { actions.volumeSet(mapOf("level" to 50, "stream" to "dtmf")) })
    }

    // ---- ringer.set ------------------------------------------------------------------------------------------

    @Test
    fun aRingerModeTheDeviceKeepsOutOfReachFailsInsteadOfSucceeding() {
        ringer.policy = true
        ringer.ignoresWrites = true
        assertEquals(Failure.DEVICE_REFUSED.name, failure { actions.ringerSet(mapOf("mode" to "vibrate")) })
    }

    @Test
    fun aFixedVolumeDeviceFailsTheRingerAtOnce() {
        ringer.fixed = true
        ringer.policy = true
        assertEquals(Failure.VOLUME_FIXED.name, failure { actions.ringerSet(mapOf("mode" to "normal")) })
        assertTrue(ringer.modes.isEmpty())
    }

    @Test
    fun theRingerGoesNormalVibrateAndSilent() = runBlocking {
        ringer.policy = true
        listOf("normal", "vibrate", "silent").forEach { actions.ringerSet(mapOf("mode" to it)) }
        assertEquals(listOf("normal", "vibrate", "silent"), ringer.modes)
    }

    @Test
    fun silentWithoutDoNotDisturbAccessFailsAndChangesNothing() {
        assertEquals(Failure.RINGER_POLICY.name, failure { actions.ringerSet(mapOf("mode" to "silent")) })
        assertTrue(ringer.modes.isEmpty())
        // The other two modes do not need the access.
        runBlocking { actions.ringerSet(mapOf("mode" to "normal")) }
        assertEquals(listOf("normal"), ringer.modes)
    }

    @Test
    fun vibrateOnADeviceWithoutAVibratorFails() {
        ringer.vibrator = false
        assertEquals(Failure.RINGER_NO_VIBRATOR.name, failure { actions.ringerSet(mapOf("mode" to "vibrate")) })
    }

    @Test
    fun aSystemRefusalIsThePolicyFailureAndOtherErrorsAreTheGenericOne() {
        ringer.policy = true
        ringer.failure = SecurityException()
        assertEquals(Failure.RINGER_POLICY.name, failure { actions.ringerSet(mapOf("mode" to "normal")) })
        ringer.failure = IllegalArgumentException()
        assertEquals(Failure.RINGER_FAILED.name, failure { actions.ringerSet(mapOf("mode" to "normal")) })
    }

    // ---- tts.speak -------------------------------------------------------------------------------------------

    @Test
    fun speechWaitsUntilTheSpeakingEnds() = runBlocking {
        val ended = CompletableDeferred<Unit>()
        speech = SpeechPort { ended.await() }
        val step = launch { actions.ttsSpeak(mapOf("text" to "안녕")) }
        // The step is still waiting while the speech goes on.
        kotlinx.coroutines.yield()
        assertTrue(step.isActive)
        ended.complete(Unit)
        step.join()
        assertEquals(listOf("안녕"), spoken)
    }

    @Test
    fun aCancelledStepStopsTheSpeech() = runBlocking {
        var stopped = false
        val started = CompletableDeferred<Unit>()
        speech = SpeechPort {
            try {
                started.complete(Unit)
                suspendCancellableCoroutine<Unit> { }
            } finally {
                stopped = true
            }
        }
        val step = launch { actions.ttsSpeak(mapOf("text" to SECRET)) }
        started.await()
        step.cancelAndJoin()
        assertTrue(stopped)
    }

    @Test
    fun speechProblemsFailWithoutTheText() {
        listOf(Failure.TTS_INIT, Failure.TTS_LANGUAGE, Failure.TTS_FAILED).forEach { reason ->
            speech = SpeechPort { throw SpeechFailure(reason) }
            val message = failure { actions.ttsSpeak(mapOf("text" to SECRET)) }
            assertEquals(reason.name, message)
            assertFalse(message.contains(SECRET))
        }
    }

    @Test
    fun noOutputOrMessageOfASuccessfulOrFailedStepCarriesTheSecretText() = runBlocking {
        val outputs = listOf(
            actions.clipboardSet(mapOf("text" to SECRET)),
            actions.ttsSpeak(mapOf("text" to SECRET)),
        )
        assertTrue(outputs.none { it.toString().contains(SECRET) })
    }

    // ---- macro.enable / macro.disable ------------------------------------------------------------------------

    @Test
    fun theMacroActionsSwitchTheNamedMacro() = runBlocking {
        actions.macroSwitch(mapOf("macro" to "night-mode"), enabled = true)
        actions.macroSwitch(mapOf("macro" to "night-mode"), enabled = false)
        assertEquals(listOf("night-mode" to true, "night-mode" to false), macros.calls)
    }

    @Test
    fun everyMacroProblemHasItsOwnMessage() {
        mapOf(
            MacroSwitchResult.NOT_FOUND to Failure.MACRO_NOT_FOUND, MacroSwitchResult.DELETING to Failure.MACRO_DELETING,
            MacroSwitchResult.UNREADABLE to Failure.MACRO_UNREADABLE, MacroSwitchResult.WRITE_FAILED to Failure.MACRO_WRITE_FAILED,
        ).forEach { (result, expected) ->
            macros.result = result
            val message = failure { actions.macroSwitch(mapOf("macro" to "some-macro"), enabled = false) }
            assertEquals(expected.name, message)
            assertFalse(message.contains("some-macro"))
        }
    }

    @Test
    fun aMalformedMacroIdNeverReachesTheRuntime() {
        listOf("Night", "a_b", "", "-a", "a/../b").forEach {
            assertEquals(it, Failure.MACRO_ID_INVALID.name, failure { actions.macroSwitch(mapOf("macro" to it), enabled = true) })
        }
        assertTrue(macros.calls.isEmpty())
    }

    // ---- wifi.is_connected -----------------------------------------------------------------------------------

    @Test
    fun theWifiConditionFollowsTheActiveNetwork() {
        assertTrue(WifiCondition({ it.name }, { true }).matches(emptyMap()))
        assertFalse(WifiCondition({ it.name }, { false }).matches(emptyMap()))
        assertFalse(WifiCondition({ it.name }, { false }).matches(mapOf("ssid" to "")))
    }

    @Test
    fun anUnreadableNetworkAndASsidAreFailuresNotAnAnswer() {
        val unreadable = try { WifiCondition({ it.name }, { null }).matches(emptyMap()); "" } catch (failure: ActionFailure) { failure.message }
        assertEquals(Failure.WIFI_UNREADABLE.name, unreadable)
        val ssid = try { WifiCondition({ it.name }, { true }).matches(mapOf("ssid" to "Home")); "" } catch (failure: ActionFailure) { failure.message }
        assertEquals(Failure.WIFI_SSID_UNSUPPORTED.name, ssid)
    }

    // ---- the table of what runs ------------------------------------------------------------------------------

    @Test
    fun everyRegistryActionRunsExceptSmsSendInThePlayBuild() {
        // vibrate is in both builds; sms.send only in full (the play build has no handler for it).
        assertEquals(if (BuildConfig.IS_FULL) 14 else 13, ANDROID_ACTION_IDS.size)
        val registry = Registry.definitions.filter { it.kind == Kind.ACTION }.map { it.id }.toSet()
        val missing = registry - ANDROID_ACTION_IDS - BuiltIns.actions
        assertEquals(if (BuildConfig.IS_FULL) emptySet() else setOf("sms.send"), missing)
        assertTrue(ANDROID_ACTION_IDS.all { it in registry })
        assertTrue("wifi.is_connected" in ANDROID_CONDITION_IDS)
    }

    @Test
    fun everyFailureHasAPlainFixedTextInStrings() {
        val xml = stringsXml()
        val names = Failure.entries.map { "fail_" + it.name.lowercase() }
        // Names differ a little from the enum (FLASH_NONE is fail_flash_none): all of them must exist and take no argument.
        names.forEach { name ->
            val text = xml.substringAfter("name=\"$name\">", "").substringBefore("</string>")
            assertTrue("$name is missing or empty", text.isNotBlank())
            assertFalse("$name must not take a value", text.contains("%"))
        }
    }

    private fun stringsXml() = File("src/main/res/values/strings.xml").readText()
}
