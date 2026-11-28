package app.dalkak.triggers

import app.dalkak.BuildConfig
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.run.TriggerEvent
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * Everything here is pure: no Android classes. The platform side (alarms, receivers, the service)
 * only asks these functions what to do, so the decisions can be tested on the JVM.
 */

/** A `when` entry the app knows how to wait for. */
sealed interface TriggerSpec {
    val typeId: String

    data class At(val hour: Int, val minute: Int) : TriggerSpec {
        override val typeId get() = "time.at"
    }

    /** [intervalMillis] is what the app uses; [requestedMillis] is what the macro asked for. */
    data class Every(val intervalMillis: Long, val requestedMillis: Long) : TriggerSpec {
        override val typeId get() = "time.every"
    }

    data class BatteryLevel(val percent: Int) : TriggerSpec {
        override val typeId get() = "battery.level"
    }

    data object PowerConnected : TriggerSpec {
        override val typeId get() = "power.connected"
    }

    data object PowerDisconnected : TriggerSpec {
        override val typeId get() = "power.disconnected"
    }

    data object Boot : TriggerSpec {
        override val typeId get() = "boot.completed"
    }

    data class IntentReceived(val action: String) : TriggerSpec {
        override val typeId get() = "intent.received"
    }

    data object WifiConnected : TriggerSpec {
        override val typeId get() = "wifi.connected"
    }

    data object WifiDisconnected : TriggerSpec {
        override val typeId get() = "wifi.disconnected"
    }

    /** [app] is a package name ("" = every app); [textContains] is looked for in title and text ("" = no filter). */
    data class NotificationReceived(val app: String, val textContains: String) : TriggerSpec {
        override val typeId get() = "notification.received"
    }

    /** `full` build only. [from] is the sender filter ("" = every sender); see [SmsRules.matches]. */
    data class SmsReceived(val from: String) : TriggerSpec {
        override val typeId get() = "sms.received"
    }
}

/**
 * Boot runs once per start and waits for nothing. A notification macro is waited for by the system's
 * listener binding (which keeps the process alive and starts it), so neither needs the foreground service.
 */
val TriggerSpec.needsService: Boolean
    get() = this !is TriggerSpec.Boot && this !is TriggerSpec.NotificationReceived && this !is TriggerSpec.SmsReceived

data class Registration(
    val macroId: String,
    val macroVersion: String,
    val index: Int,
    val spec: TriggerSpec,
    /** The macro's generation in the ledger when the plan this registration belongs to was published. */
    val generation: Long = 0L,
) {
    val key: String get() = "$macroId#$index"

    /**
     * A value that changes when the trigger's definition changes (kind, parameters, position). An alarm
     * that arrives carrying another value than the plan's was set for a trigger that no longer exists.
     */
    val revision: String
        get() = MessageDigest.getInstance("SHA-256").digest("$macroId#$index:$spec".toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }
}

enum class ProblemKind {
    /** The value is a template or not a valid value; it cannot be resolved before the event happens. */
    UNRESOLVED_VALUE,

    /** `time.every` asked for less than [MIN_EVERY_MILLIS]; the app registers the minimum. */
    INTERVAL_RAISED,

    /** `intent.received` with an action the app refuses to listen for. */
    ACTION_NOT_ALLOWED,

    /** `wifi.connected` / `wifi.disconnected` with an `ssid`: reading the name needs location access, which the app does not ask for. */
    SSID_NOT_SUPPORTED,
}

data class PlanProblem(val macroId: String, val index: Int, val typeId: String, val kind: ProblemKind)

data class TriggerPlan(val registrations: List<Registration>, val problems: List<PlanProblem>) {
    val needsService: Boolean get() = registrations.any { it.spec.needsService }

    /** Enabled macros the foreground service is waiting for. */
    val waitingMacroCount: Int
        get() = registrations.filter { it.spec.needsService }.map { it.macroId }.toSet().size

    val usesExactTime: Boolean get() = registrations.any { it.spec is TriggerSpec.At }
    val usesIntent: Boolean get() = registrations.any { it.spec is TriggerSpec.IntentReceived }
    val usesWifi: Boolean get() = registrations.any { it.spec == TriggerSpec.WifiConnected || it.spec == TriggerSpec.WifiDisconnected }
    val usesNotification: Boolean get() = registrations.any { it.spec is TriggerSpec.NotificationReceived }
    val usesSms: Boolean get() = registrations.any { it.spec is TriggerSpec.SmsReceived }

    fun matching(predicate: (TriggerSpec) -> Boolean): List<Registration> = registrations.filter { predicate(it.spec) }
}

const val MIN_EVERY_MILLIS = 15L * 60_000L
const val MAX_ACTION_LENGTH = 128

private sealed interface Bound {
    data class Ok(val spec: TriggerSpec, val raised: Boolean = false) : Bound
    data class Bad(val kind: ProblemKind) : Bound
}

private val CLOCK = Regex("([01][0-9]|2[0-3]):([0-5][0-9])")
private val DURATION = Regex("([0-9]{1,9})(ms|s|m|h)")
private val ACTION = Regex("[A-Za-z][A-Za-z0-9_.]*")

/** The one place that says which triggers the app waits for. [ANDROID_TRIGGER_IDS] is its key set. */
private val BINDINGS: Map<String, (Map<String, Any?>) -> Bound> = mapOf<String, (Map<String, Any?>) -> Bound>(
    "time.at" to { parameters ->
        val match = (parameters["at"] as? String)?.let(CLOCK::matchEntire)
        if (match == null) Bound.Bad(ProblemKind.UNRESOLVED_VALUE)
        else Bound.Ok(TriggerSpec.At(match.groupValues[1].toInt(), match.groupValues[2].toInt()))
    },
    "time.every" to { parameters ->
        val match = (parameters["interval"] as? String)?.let(DURATION::matchEntire)
        val requested = match?.let {
            val amount = it.groupValues[1].toLong()
            when (it.groupValues[2]) {
                "ms" -> amount
                "s" -> amount * 1_000L
                "m" -> amount * 60_000L
                else -> amount * 3_600_000L
            }
        }
        when {
            requested == null || requested <= 0L -> Bound.Bad(ProblemKind.UNRESOLVED_VALUE)
            else -> Bound.Ok(TriggerSpec.Every(maxOf(requested, MIN_EVERY_MILLIS), requested), requested < MIN_EVERY_MILLIS)
        }
    },
    "battery.level" to { parameters ->
        val percent = parameters["percent"]
        if (percent is Number && percent !is Double && percent !is Float && percent.toLong() in 0L..100L) {
            Bound.Ok(TriggerSpec.BatteryLevel(percent.toInt()))
        } else Bound.Bad(ProblemKind.UNRESOLVED_VALUE)
    },
    "power.connected" to { Bound.Ok(TriggerSpec.PowerConnected) },
    "power.disconnected" to { Bound.Ok(TriggerSpec.PowerDisconnected) },
    "boot.completed" to { Bound.Ok(TriggerSpec.Boot) },
    "intent.received" to { parameters ->
        val action = parameters["action"] as? String
        when {
            action == null || "{{" in action -> Bound.Bad(ProblemKind.UNRESOLVED_VALUE)
            !isAllowedIntentAction(action) -> Bound.Bad(ProblemKind.ACTION_NOT_ALLOWED)
            else -> Bound.Ok(TriggerSpec.IntentReceived(action))
        }
    },
    "wifi.connected" to { parameters -> wifiBinding(parameters, TriggerSpec.WifiConnected) },
    "wifi.disconnected" to { parameters -> wifiBinding(parameters, TriggerSpec.WifiDisconnected) },
    "notification.received" to { parameters ->
        val app = parameters["app"]
        val contains = parameters["text_contains"]
        // Both filters are text the app compares with a notification that does not exist yet: a template cannot be resolved first.
        fun bad(value: Any?) = value != null && (value !is String || "{{" in value)
        if (bad(app) || bad(contains)) Bound.Bad(ProblemKind.UNRESOLVED_VALUE)
        else Bound.Ok(TriggerSpec.NotificationReceived((app as String?).orEmpty().trim(), (contains as String?).orEmpty()))
    },
) + if (BuildConfig.IS_FULL) {
    // The `play` build does not know this trigger: nothing is registered for it and the editor says it cannot run.
    mapOf<String, (Map<String, Any?>) -> Bound>(
        "sms.received" to { parameters ->
            val from = parameters["from"]
            // The sender is compared with a message that does not exist yet: a template cannot be resolved first.
            if (from != null && (from !is String || "{{" in from)) Bound.Bad(ProblemKind.UNRESOLVED_VALUE)
            else Bound.Ok(TriggerSpec.SmsReceived((from as String?).orEmpty().trim()))
        },
    )
} else emptyMap()

/** The same rule as the `wifi.is_connected` condition: a name is "not supported yet" instead of silently ignored. */
private fun wifiBinding(parameters: Map<String, Any?>, spec: TriggerSpec): Bound =
    if ((parameters["ssid"] as? String).orEmpty().isNotEmpty() || parameters["ssid"].let { it != null && it !is String }) {
        Bound.Bad(ProblemKind.SSID_NOT_SUPPORTED)
    } else Bound.Ok(spec)

/** Triggers the app runs. The editor marks every other trigger "아직 실행되지 않아요". */
val ANDROID_TRIGGER_IDS: Set<String> = BINDINGS.keys + "manual"

/**
 * The action strings the app will listen for. Anything under a system namespace is refused so a
 * macro cannot be wired to system broadcasts, and the shape is limited to what `am broadcast -a` takes.
 */
fun isAllowedIntentAction(action: String): Boolean {
    if (action.length > MAX_ACTION_LENGTH || !ACTION.matches(action)) return false
    val lower = action.lowercase()
    return !(lower.startsWith("android.") || lower.startsWith("com.android.") || lower.startsWith("com.google.android."))
}

/** Plans the triggers of the enabled macros. Disabled macros wait for nothing. */
fun planTriggers(macros: List<MacroDoc>): TriggerPlan {
    val registrations = mutableListOf<Registration>()
    val problems = mutableListOf<PlanProblem>()
    for (macro in macros) {
        if (!macro.metadata.enabled) continue
        macro.triggers.forEachIndexed { index, trigger ->
            val binding = BINDINGS[trigger.typeId] ?: return@forEachIndexed
            when (val bound = binding(trigger.parameters)) {
                is Bound.Ok -> {
                    registrations += Registration(macro.metadata.id, macro.metadata.version, index, bound.spec)
                    if (bound.raised) problems += PlanProblem(macro.metadata.id, index, trigger.typeId, ProblemKind.INTERVAL_RAISED)
                }
                is Bound.Bad -> problems += PlanProblem(macro.metadata.id, index, trigger.typeId, bound.kind)
            }
        }
    }
    return TriggerPlan(registrations, problems)
}

object TriggerTime {
    /**
     * The first [hour]:[minute] on the wall clock of [zone] that is strictly after [now]. A wall time
     * that does not exist (spring forward) becomes the first valid instant after the gap: 02:30 in a
     * zone that jumps from 02:00 to 03:00 runs at 03:00.
     */
    fun nextAt(now: Instant, zone: ZoneId, hour: Int, minute: Int): Instant {
        val today = now.atZone(zone).toLocalDate()
        val candidate = wallTime(today, zone, hour, minute)
        return if (candidate.isAfter(now)) candidate else wallTime(today.plusDays(1), zone, hour, minute)
    }

    private fun wallTime(day: LocalDate, zone: ZoneId, hour: Int, minute: Int): Instant {
        val local = day.atTime(hour, minute)
        val transition = zone.rules.getTransition(local)
        // A gap has a transition and no valid offset. An overlap has a transition too, and its first offset is used.
        return if (transition != null && transition.isGap) transition.instant else local.atZone(zone).toInstant()
    }

    /**
     * The next time of a repeating trigger. A saved time is kept when it is still ahead and not
     * further away than one interval, so re-registering does not push the next run out. Otherwise it
     * is one interval from [now].
     */
    fun nextEvery(savedDueMillis: Long?, nowMillis: Long, intervalMillis: Long): Long =
        if (savedDueMillis != null && savedDueMillis > nowMillis && savedDueMillis - nowMillis <= intervalMillis) {
            savedDueMillis
        } else nowMillis + intervalMillis

    /**
     * How late an alarm may arrive and still count as on time. An exact alarm is delivered within
     * seconds, but Doze lets an app have one idle-time alarm every 9 minutes, so it gets 10 minutes.
     * An inexact alarm on Android 12 and later is delivered within one hour of its time unless Doze or
     * Battery Saver holds it (developer.android.com/develop/background-work/services/alarms), so it
     * gets that hour and the same 10 minutes.
     */
    const val EXACT_GRACE_MILLIS = 10L * 60_000L
    const val INEXACT_GRACE_MILLIS = 70L * 60_000L

    fun graceMillis(exact: Boolean): Long = if (exact) EXACT_GRACE_MILLIS else INEXACT_GRACE_MILLIS

    /** An alarm due at [dueMillis] that has not arrived by [nowMillis] and is past its grace is lost. */
    fun overdue(dueMillis: Long, nowMillis: Long, exact: Boolean): Boolean = dueMillis + graceMillis(exact) < nowMillis
}

object BatteryCrossing {
    /**
     * True when the level arrives at, or jumps over, [threshold] between two readings, in either
     * direction. Readings on the same side, repeated readings of one level, and the first reading
     * (no [previous]) do not fire, so a level that stays at the threshold fires once.
     */
    fun crossed(previous: Int?, current: Int, threshold: Int): Boolean =
        previous != null && previous != current &&
            ((previous < threshold && current >= threshold) || (previous > threshold && current <= threshold))
}

private val EXTRA_KEY = Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")
const val MAX_EXTRAS = 20
const val MAX_EXTRA_TEXT = 4096

/**
 * What a broadcast may put into `trigger.extras`: plain text, numbers and booleans under simple
 * names. Anything else is dropped. The values only travel as data; the engine reads trigger values
 * once and never evaluates them as template or expression syntax.
 */
fun sanitizeExtras(raw: Map<String, Any?>): Map<String, Any?> {
    val result = LinkedHashMap<String, Any?>()
    for ((key, value) in raw) {
        if (result.size >= MAX_EXTRAS) break
        if (!EXTRA_KEY.matches(key)) continue
        when (value) {
            is String -> result[key] = clipText(value)
            is Boolean -> result[key] = value
            is Int, is Short, is Byte, is Long -> result[key] = (value as Number).toLong()
            is Float, is Double -> (value as Number).toDouble().takeIf { it.isFinite() }?.let { result[key] = it }
            else -> Unit
        }
    }
    return result
}

internal fun clipText(text: String): String {
    if (text.length <= MAX_EXTRA_TEXT) return text
    val end = if (Character.isHighSurrogate(text[MAX_EXTRA_TEXT - 1])) MAX_EXTRA_TEXT - 1 else MAX_EXTRA_TEXT
    return text.substring(0, end)
}

/** Allows [max] events per [windowMillis] for each key; the rest are refused. */
class RateLimiter(private val max: Int, private val windowMillis: Long) {
    enum class Decision { ALLOWED, REFUSED_FIRST, REFUSED }

    private val events = HashMap<String, ArrayDeque<Long>>()
    private val refusedKeys = HashSet<String>()

    @Synchronized
    fun check(key: String, nowMillis: Long): Decision {
        val times = events.getOrPut(key) { ArrayDeque() }
        while (times.isNotEmpty() && times.first() <= nowMillis - windowMillis) times.removeFirst()
        if (times.size < max) {
            times.addLast(nowMillis)
            refusedKeys.remove(key)
            return Decision.ALLOWED
        }
        return if (refusedKeys.add(key)) Decision.REFUSED_FIRST else Decision.REFUSED
    }
}

/** The `trigger.*` values each trigger puts into a run. See docs/DEVLOG.md (M3a) for the list. */
object TriggerEvents {
    fun at(spec: TriggerSpec.At, firedAt: Instant) = TriggerEvent(
        "time.at", mapOf("at" to String.format(Locale.ROOT, "%02d:%02d", spec.hour, spec.minute), "fired_at" to firedAt.toString()),
    )

    fun every(spec: TriggerSpec.Every, firedAt: Instant) = TriggerEvent(
        "time.every", mapOf("interval_ms" to spec.intervalMillis, "fired_at" to firedAt.toString()),
    )

    fun battery(spec: TriggerSpec.BatteryLevel, percent: Int, firedAt: Instant) = TriggerEvent(
        "battery.level", mapOf("percent" to percent.toLong(), "threshold" to spec.percent.toLong(), "fired_at" to firedAt.toString()),
    )

    fun power(spec: TriggerSpec, percent: Int?, firedAt: Instant) = TriggerEvent(
        spec.typeId, buildMap {
            if (percent != null) put("percent", percent.toLong())
            put("fired_at", firedAt.toString())
        },
    )

    fun boot(firedAt: Instant) = TriggerEvent("boot.completed", mapOf("fired_at" to firedAt.toString()))

    fun intent(action: String, extras: Map<String, Any?>, firedAt: Instant) = TriggerEvent(
        "intent.received", mapOf("action" to action, "extras" to sanitizeExtras(extras), "fired_at" to firedAt.toString()),
    )

    fun wifi(spec: TriggerSpec, firedAt: Instant) = TriggerEvent(spec.typeId, mapOf("fired_at" to firedAt.toString()))

    /**
     * Title and text are clipped to [MAX_EXTRA_TEXT] (half the 8192 characters a run record keeps, so a record
     * never cuts them). `posted_at` is when the sender posted it, `fired_at` when the app took it.
     */
    /** Sender and text are clipped like a notification's. `received_at` is the time the network gave the message, `fired_at` when the app took it. */
    fun sms(info: SmsInfo, firedAt: Instant) = TriggerEvent(
        "sms.received",
        mapOf(
            "from" to clipText(info.from), "text" to clipText(info.text),
            "received_at" to Instant.ofEpochMilli(info.receivedAtMillis).toString(), "fired_at" to firedAt.toString(),
        ),
    )

    fun notification(info: NotificationInfo, firedAt: Instant) = TriggerEvent(
        "notification.received",
        mapOf(
            "package" to info.packageName, "title" to clipText(info.title), "text" to clipText(info.text),
            "posted_at" to Instant.ofEpochMilli(info.postedAtMillis).toString(), "fired_at" to firedAt.toString(),
        ),
    )
}
