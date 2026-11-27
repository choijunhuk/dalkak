package app.dalkak.actions

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import app.dalkak.R
import app.dalkak.engine.spi.ActionFailure
import app.dalkak.engine.spi.ConditionProbe
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

private typealias AndroidCondition = suspend AndroidConditions.(Map<String, Any?>) -> Boolean

private fun condition(check: AndroidCondition): AndroidCondition = check

/** The one place that says which conditions the app checks and how. [AndroidConditions] checks exactly these. */
private val CONDITIONS: Map<String, AndroidCondition> = mapOf(
    "battery.above" to condition { batteryPercent() > (it.getValue("percent") as Number).toInt() },
    "battery.below" to condition { batteryPercent() < (it.getValue("percent") as Number).toInt() },
    "power.is_charging" to condition {
        batteryState().getIntExtra(BatteryManager.EXTRA_STATUS, -1) in
            setOf(BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL)
    },
    "time.between" to condition {
        val start = LocalTime.parse(it.getValue("start") as String)
        val end = LocalTime.parse(it.getValue("end") as String)
        val now = LocalTime.now()
        when {
            start == end -> true
            start < end -> now >= start && now < end
            else -> now >= start || now < end
        }
    },
    "wifi.is_connected" to condition { wifi.matches(it) },
    "day.of_week" to condition {
        LocalDate.now().dayOfWeek.name.lowercase(Locale.ROOT) in (it.getValue("days") as List<*>).map { day -> day.toString().lowercase(Locale.ROOT) }
    },
)

/** Conditions [AndroidConditions] checks. The editor marks every other condition "아직 실행되지 않아요". */
val ANDROID_CONDITION_IDS: Set<String> = CONDITIONS.keys

class AndroidConditions(private val context: Context) : ConditionProbe {
    internal val wifi = WifiCondition(AndroidFailureText(context), AndroidNetworkPort(context))

    override suspend fun matches(typeId: String, parameters: Map<String, Any?>): Boolean =
        CONDITIONS[typeId]?.invoke(this, parameters) ?: throw ActionFailure(context.getString(R.string.condition_unavailable, typeId))

    internal fun batteryPercent(): Int {
        val state = batteryState()
        val level = state.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = state.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) throw ActionFailure(context.getString(R.string.battery_state_unavailable))
        return level * 100 / scale
    }

    internal fun batteryState(): Intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        ?: throw ActionFailure(context.getString(R.string.battery_state_unavailable))
}
