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

/** Conditions [AndroidConditions] checks. The editor marks every other condition "아직 실행되지 않아요". */
val ANDROID_CONDITION_IDS: Set<String> = setOf("battery.above", "battery.below", "power.is_charging", "time.between", "day.of_week")

class AndroidConditions(private val context: Context) : ConditionProbe {
    override suspend fun matches(typeId: String, parameters: Map<String, Any?>): Boolean = when (typeId) {
        "battery.above" -> batteryPercent() > (parameters.getValue("percent") as Number).toInt()
        "battery.below" -> batteryPercent() < (parameters.getValue("percent") as Number).toInt()
        "power.is_charging" -> batteryState().getIntExtra(BatteryManager.EXTRA_STATUS, -1) in
            setOf(BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL)
        "time.between" -> {
            val start = LocalTime.parse(parameters.getValue("start") as String)
            val end = LocalTime.parse(parameters.getValue("end") as String)
            val now = LocalTime.now()
            when {
                start == end -> true
                start < end -> now >= start && now < end
                else -> now >= start || now < end
            }
        }
        "day.of_week" -> LocalDate.now().dayOfWeek.name.lowercase(Locale.ROOT) in
            (parameters.getValue("days") as List<*>).map { it.toString().lowercase(Locale.ROOT) }
        else -> throw ActionFailure(context.getString(R.string.condition_unavailable, typeId))
    }

    private fun batteryPercent(): Int {
        val state = batteryState()
        val level = state.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = state.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) throw ActionFailure(context.getString(R.string.battery_state_unavailable))
        return level * 100 / scale
    }

    private fun batteryState(): Intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        ?: throw ActionFailure(context.getString(R.string.battery_state_unavailable))
}
