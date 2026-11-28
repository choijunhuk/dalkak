package app.dalkak.ui.screens

import android.content.res.Resources
import androidx.annotation.StringRes
import app.dalkak.R
import app.dalkak.market.MarketException
import app.dalkak.market.MarketLink
import app.dalkak.market.RefusalReason

/** The words for the fixed codes the market client gives (the server's `{"error": ...}` and the client's own). Nothing from the server's text is shown. */
@StringRes
internal fun marketErrorText(code: String?): Int = when (code) {
    MarketException.NETWORK -> R.string.market_error_network
    MarketException.NOT_CONFIGURED -> R.string.market_error_not_configured
    MarketException.RATE_LIMITED -> R.string.market_error_rate_limited
    MarketException.SIGNUP_FAILED, MarketException.UNAUTHENTICATED -> R.string.market_error_account
    "NOT_FOUND", "NOT_INSTALLABLE", "MACRO_WITHDRAWN", "MACRO_BLOCKED" -> R.string.market_error_gone
    "VERSION_NOT_CURRENT" -> R.string.market_error_version_moved
    "SERVER", "INTERNAL" -> R.string.market_error_server
    MarketException.BAD_RESPONSE, "BAD_REQUEST", "BODY_TOO_LARGE" -> R.string.market_error_bad_response
    "SAVE_FAILED" -> R.string.market_error_save_failed
    "REWRITE_MISMATCH" -> R.string.market_refused_mismatch
    else -> R.string.market_error_unknown
}

@StringRes
internal fun riskText(risk: String): Int = when (risk) {
    "high" -> R.string.market_risk_high
    "medium" -> R.string.market_risk_medium
    else -> R.string.market_risk_low
}

@StringRes
internal fun refusalText(reason: RefusalReason): Int = when (reason) {
    RefusalReason.APP_TOO_OLD -> R.string.market_refused_app_old
    RefusalReason.NEEDS_FULL_BUILD -> R.string.market_refused_full_build
    RefusalReason.HASH_MISMATCH -> R.string.market_refused_hash
    RefusalReason.NOT_PARSEABLE, RefusalReason.INVALID -> R.string.market_refused_unreadable
    RefusalReason.CHECK_FAILED -> R.string.market_refused_check
    RefusalReason.FACTS_MISMATCH, RefusalReason.REWRITE_MISMATCH -> R.string.market_refused_mismatch
}

/** A permission as the install screen words it; an unknown one shows its short name. */
internal fun permissionText(resources: Resources, permission: String): String = when (permission) {
    "android.permission.INTERNET" -> R.string.perm_internet
    "android.permission.POST_NOTIFICATIONS" -> R.string.perm_notifications
    "android.permission.RECEIVE_SMS" -> R.string.perm_sms_receive
    "android.permission.SEND_SMS" -> R.string.perm_sms_send
    "android.permission.VIBRATE" -> R.string.perm_vibrate
    "android.permission.ACCESS_WIFI_STATE" -> R.string.perm_wifi
    "android.permission.MODIFY_AUDIO_SETTINGS" -> R.string.perm_audio
    "android.permission.SCHEDULE_EXACT_ALARM" -> R.string.perm_exact_alarm
    "android.permission.RECEIVE_BOOT_COMPLETED" -> R.string.perm_boot
    "android.permission.CAMERA" -> R.string.perm_camera
    "android.permission.ACCESS_FINE_LOCATION" -> R.string.perm_location
    else -> null
}?.let(resources::getString) ?: permission.substringAfterLast('.')

/** The line a macro card and the editor show for a macro that came from the market: its origin and what the market last said. */
internal fun marketLinkLine(resources: Resources, link: MarketLink): String {
    val state = when {
        link.blocked -> link.blockReason?.let { resources.getString(R.string.market_state_blocked_reason, it) } ?: resources.getString(R.string.market_state_blocked)
        link.serverStatus == "not_found" -> resources.getString(R.string.market_state_not_found)
        link.reregister -> resources.getString(R.string.market_state_reregister)
        link.withdrawn ->resources.getString(R.string.market_state_withdrawn)
        link.updateAvailable -> resources.getString(R.string.market_state_update, link.publishedVersion)
        link.registrationPending -> resources.getString(R.string.market_state_pending)
        else -> null
    }
    val origin = resources.getString(R.string.market_origin, link.slug)
    return if (state == null) origin else "$origin · $state"
}
