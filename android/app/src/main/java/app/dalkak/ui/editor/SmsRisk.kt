package app.dalkak.ui.editor

import android.content.Context
import androidx.core.content.edit
import app.dalkak.BuildConfig

/**
 * The one-time warning before a macro can send or read text messages (design doc section 8: `sms.*` is `high`).
 * It is asked once for the whole app, when the user adds an `sms.*` item in the editor or turns on a macro that
 * has one, and never in the `play` build (which has no such item).
 */
object SmsRisk {
    private const val FILE = "run_ui"
    private const val KEY = "sms_risk_acknowledged"

    fun needsAsking(context: Context, isSmsItem: Boolean): Boolean =
        BuildConfig.IS_FULL && isSmsItem && !context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun acknowledge(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit { putBoolean(KEY, true) }
}
