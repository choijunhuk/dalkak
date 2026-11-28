package app.dalkak.actions

import app.dalkak.engine.spi.ActionFailure
import java.net.URI
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Why a device action failed. The text of each is in strings.xml ([FailureText]). A message never carries a
 * parameter value (the clipboard text, the spoken text, a URL, a macro id): those may be secrets.
 */
enum class Failure {
    APP_NOT_INSTALLED, URL_INVALID, OPEN_FAILED, OPEN_BLOCKED,
    CLIPBOARD_FAILED,
    FLASH_NONE, FLASH_IN_USE, FLASH_DISABLED, FLASH_FAILED,
    VOLUME_FIXED, VOLUME_DND, VOLUME_FAILED, DEVICE_REFUSED,
    RINGER_POLICY, RINGER_NO_VIBRATOR, RINGER_FAILED,
    TTS_INIT, TTS_LANGUAGE, TTS_FAILED,
    MACRO_ID_INVALID, MACRO_NOT_FOUND, MACRO_DELETING, MACRO_UNREADABLE, MACRO_WRITE_FAILED,
    WIFI_UNREADABLE, WIFI_SSID_UNSUPPORTED,
    VIBRATE_NONE, VIBRATE_DURATION_INVALID,
    SMS_NUMBER_INVALID, SMS_TEXT_EMPTY, SMS_TOO_LONG, SMS_NO_PERMISSION, SMS_RADIO_OFF, SMS_NO_SERVICE, SMS_REFUSED, SMS_FAILED, SMS_UNKNOWN,
    SMS_PARTIAL, SMS_RATE_LIMITED,
}

fun interface FailureText {
    fun of(failure: Failure): String

    /** A fixed text with two counts in it ([first] of [second]; never a number, text or name of the user's). The default is only for tests that name failures. */
    fun counted(failure: Failure, first: Int, second: Int): String = "${of(failure)}:$first/$second"
}

internal fun FailureText.fail(failure: Failure): Nothing = throw ActionFailure(of(failure))

// ---- ports: every platform call sits behind one of these, so JVM tests can swap it ----------------------

sealed interface ScreenTarget {
    data class App(val packageName: String) : ScreenTarget
    data class Url(val url: String) : ScreenTarget
    data class Panel(val panel: String) : ScreenTarget
}

interface ScreenPort {
    fun isAppLaunchable(packageName: String): Boolean

    /** Android 10 and later stop apps from opening a screen out of the background. */
    fun backgroundStartsRestricted(): Boolean
    fun appVisible(): Boolean
    fun canDrawOverApps(): Boolean
    fun canNotify(): Boolean

    /** Throws [OpenRefused] when the system has no screen for the target or refuses to start it. */
    fun open(target: ScreenTarget)
    fun notifyToOpen(target: ScreenTarget)
}

class OpenRefused : RuntimeException()

fun interface ClipboardPort {
    /** [sensitive]: the clip is marked so the system keeps its preview out of sight. Throws [SecurityException] when refused. */
    fun set(text: String, sensitive: Boolean)
}

enum class TorchResult { DONE, NO_FLASH, IN_USE, DISABLED, FAILED }

fun interface TorchPort {
    fun set(enabled: Boolean): TorchResult
}

interface VolumePort {
    /** The steps of the stream, or null when the device has fixed volume. */
    fun range(stream: String): IntRange?

    /** Throws [SecurityException] when Do Not Disturb forbids the change. */
    fun set(stream: String, step: Int)

    /** The step the stream has now. Android drops some writes without a word, so the handler reads it back. */
    fun read(stream: String): Int
}

interface RingerPort {
    fun policyAccessGranted(): Boolean
    fun hasVibrator(): Boolean

    /** The device has fixed volume: the ringer mode cannot be changed. */
    fun volumeFixed(): Boolean

    /** [mode] is normal, vibrate or silent. Throws [SecurityException] when the system forbids the change. */
    fun set(mode: String)

    /** The mode the ringer has now (normal, vibrate or silent), read back after [set]. */
    fun mode(): String
}

class SpeechFailure(val failure: Failure) : RuntimeException()

fun interface SpeechPort {
    /** Returns when the speech has ended. Stops speaking when the caller is cancelled. Throws [SpeechFailure]. */
    suspend fun speak(text: String)
}

/** The platform speech engine, as little of it as [speakWith] needs. */
interface SpeechEngine {
    /** Starts the speech. [onEnd] gets null when it ended or was stopped, a failure when it failed. False when the engine refuses. */
    fun speak(text: String, onEnd: (Failure?) -> Unit): Boolean
    fun stop()
    fun shutdown()
}

// The engine starts in a second or two; ten seconds is a dead one. A speech gets 30 s plus 300 ms for each character
// (about 3 characters a second, slower than the slowest voice) so a long text is never cut, while an engine that
// stops answering without a callback cannot hold the queue for good.
const val SPEECH_INIT_LIMIT_MILLIS = 10_000L
fun speechLimitMillis(text: String) = 30_000L + 300L * text.length

/**
 * [open] creates the engine and calls its argument once: null when the engine is ready, a failure when not.
 * The engine is shut down on every path: end, failure, time limit, cancellation.
 */
suspend fun speakWith(
    text: String,
    open: (onReady: (Failure?) -> Unit) -> SpeechEngine,
    initLimit: Long = SPEECH_INIT_LIMIT_MILLIS,
    speakLimit: Long = speechLimitMillis(text),
) {
    var engine: SpeechEngine? = null
    try {
        val ready = CompletableDeferred<Failure?>()
        engine = open { ready.complete(it) }
        val readiness = withTimeoutOrNull(initLimit) { ready.await() }
        if (!ready.isCompleted) throw SpeechFailure(Failure.TTS_INIT)
        readiness?.let { throw SpeechFailure(it) }
        val ended = CompletableDeferred<Failure?>()
        if (!engine.speak(text) { ended.complete(it) }) throw SpeechFailure(Failure.TTS_FAILED)
        val outcome = withTimeoutOrNull(speakLimit) { ended.await() }
        if (!ended.isCompleted) throw SpeechFailure(Failure.TTS_FAILED)
        outcome?.let { throw SpeechFailure(it) }
    } finally {
        engine?.stop()
        engine?.shutdown()
    }
}

enum class MacroSwitchResult { DONE, NOT_FOUND, DELETING, UNREADABLE, WRITE_FAILED }

/** What the macro actions need from the runtime; the handlers do not depend on `MacroRuntime` itself. */
fun interface MacroSwitch {
    suspend fun setEnabled(id: String, enabled: Boolean): MacroSwitchResult
}

fun interface NetworkPort {
    /** True when the active network is Wi-Fi, false when it is not, null when it cannot be read. */
    fun wifiActive(): Boolean?
}

// ---- handlers ------------------------------------------------------------------------------------------

class DeviceActions(
    private val text: FailureText,
    private val screen: ScreenPort,
    private val clipboard: ClipboardPort,
    private val torch: TorchPort,
    private val volume: VolumePort,
    private val ringer: RingerPort,
    private val speech: SpeechPort,
    private val macros: MacroSwitch,
) {
    suspend fun appOpen(parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        val name = parameters.getValue("package") as String
        if (!screen.isAppLaunchable(name)) text.fail(Failure.APP_NOT_INSTALLED)
        return openScreen(ScreenTarget.App(name))
    }

    suspend fun urlOpen(parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        val url = parameters.getValue("url") as String
        val scheme = try {
            val uri = URI(url)
            uri.scheme?.lowercase()?.takeIf { it in setOf("http", "https") && !uri.host.isNullOrEmpty() }
        } catch (_: Exception) {
            null
        } ?: text.fail(Failure.URL_INVALID)
        // The system matches the scheme in lower case only; HTTPS://... would not open.
        return openScreen(ScreenTarget.Url(scheme + url.substring(scheme.length)))
    }

    suspend fun settingsOpenPanel(parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        return openScreen(ScreenTarget.Panel(parameters["panel"] as? String ?: "wifi"))
    }

    /**
     * Opens the screen at once when the system lets a background app do that, or tells the user with a
     * notification that opens it. Output `opened` says which one happened.
     */
    private fun openScreen(target: ScreenTarget): Map<String, Any?> {
        val allowed = !screen.backgroundStartsRestricted() || screen.appVisible() || screen.canDrawOverApps()
        if (allowed) {
            try {
                screen.open(target)
            } catch (_: OpenRefused) {
                text.fail(Failure.OPEN_FAILED)
            }
            return mapOf("opened" to "screen")
        }
        if (!screen.canNotify()) text.fail(Failure.OPEN_BLOCKED)
        try {
            screen.notifyToOpen(target)
        } catch (_: SecurityException) {
            text.fail(Failure.OPEN_BLOCKED)
        }
        return mapOf("opened" to "notification")
    }

    suspend fun clipboardSet(parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        try {
            clipboard.set(parameters.getValue("text") as String, sensitive = true)
        } catch (_: SecurityException) {
            text.fail(Failure.CLIPBOARD_FAILED)
        } catch (_: IllegalStateException) {
            text.fail(Failure.CLIPBOARD_FAILED)
        }
        return emptyMap()
    }

    suspend fun flashlightSet(parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        when (torch.set(parameters.getValue("enabled") as Boolean)) {
            TorchResult.DONE -> Unit
            TorchResult.NO_FLASH -> text.fail(Failure.FLASH_NONE)
            TorchResult.IN_USE -> text.fail(Failure.FLASH_IN_USE)
            TorchResult.DISABLED -> text.fail(Failure.FLASH_DISABLED)
            TorchResult.FAILED -> text.fail(Failure.FLASH_FAILED)
        }
        return emptyMap()
    }

    suspend fun volumeSet(parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        val stream = parameters["stream"] as? String ?: "music"
        val percent = (parameters.getValue("level") as Number).toInt().coerceIn(0, 100)
        val range = volume.range(stream) ?: text.fail(Failure.VOLUME_FIXED)
        val step = (range.first + (range.last - range.first) * percent / 100.0).roundToInt().coerceIn(range)
        try {
            volume.set(stream, step)
        } catch (_: SecurityException) {
            text.fail(Failure.VOLUME_DND)
        } catch (_: RuntimeException) {
            text.fail(Failure.VOLUME_FAILED)
        }
        // A write the system ignores (a stream an app may not set) raises nothing.
        if (volume.read(stream) != step) text.fail(Failure.DEVICE_REFUSED)
        return emptyMap()
    }

    suspend fun ringerSet(parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        val mode = parameters.getValue("mode") as String
        if (ringer.volumeFixed()) text.fail(Failure.VOLUME_FIXED)
        if (mode == "silent" && !ringer.policyAccessGranted()) text.fail(Failure.RINGER_POLICY)
        if (mode == "vibrate" && !ringer.hasVibrator()) text.fail(Failure.RINGER_NO_VIBRATOR)
        try {
            ringer.set(mode)
        } catch (_: SecurityException) {
            // Leaving silent while Do Not Disturb is on also needs the access.
            text.fail(Failure.RINGER_POLICY)
        } catch (_: RuntimeException) {
            text.fail(Failure.RINGER_FAILED)
        }
        if (ringer.mode() != mode) text.fail(Failure.DEVICE_REFUSED)
        return emptyMap()
    }

    suspend fun ttsSpeak(parameters: Map<String, Any?>): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        try {
            speech.speak(parameters.getValue("text") as String)
        } catch (failure: SpeechFailure) {
            text.fail(failure.failure)
        }
        return emptyMap()
    }

    suspend fun macroSwitch(parameters: Map<String, Any?>, enabled: Boolean): Map<String, Any?> {
        currentCoroutineContext().ensureActive()
        val id = parameters.getValue("macro") as String
        if (!MACRO_ID.matches(id)) text.fail(Failure.MACRO_ID_INVALID)
        when (macros.setEnabled(id, enabled)) {
            MacroSwitchResult.DONE -> Unit
            MacroSwitchResult.NOT_FOUND -> text.fail(Failure.MACRO_NOT_FOUND)
            MacroSwitchResult.DELETING -> text.fail(Failure.MACRO_DELETING)
            MacroSwitchResult.UNREADABLE -> text.fail(Failure.MACRO_UNREADABLE)
            MacroSwitchResult.WRITE_FAILED -> text.fail(Failure.MACRO_WRITE_FAILED)
        }
        return emptyMap()
    }

    private companion object {
        val MACRO_ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    }
}

/** `wifi.is_connected`. The Wi-Fi name is not read: that needs the location permission, which is out of scope. */
class WifiCondition(private val text: FailureText, private val network: NetworkPort) {
    fun matches(parameters: Map<String, Any?>): Boolean {
        if ((parameters["ssid"] as? String).orEmpty().isNotEmpty()) text.fail(Failure.WIFI_SSID_UNSUPPORTED)
        return network.wifiActive() ?: text.fail(Failure.WIFI_UNREADABLE)
    }
}
