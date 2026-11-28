package app.dalkak.ui.screens

import android.content.res.Resources
import androidx.annotation.StringRes
import app.dalkak.R
import app.dalkak.market.MarketException
import app.dalkak.market.MarketLink
import app.dalkak.market.MarketUpdater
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
    MarketException.OTP_INVALID -> R.string.market_error_otp
    MarketException.EMAIL_IN_USE -> R.string.market_error_email_in_use
    MarketException.EMAIL_INVALID -> R.string.market_error_email_invalid
    MarketException.CAPTCHA_FAILED -> R.string.market_error_captcha
    "ANONYMOUS_NOT_ALLOWED" -> R.string.market_error_need_email
    "REPORT_NOT_ALLOWED" -> R.string.market_error_report_not_allowed
    "ALREADY_REPORTED" -> R.string.market_error_already_reported
    "VERSION_NOT_INCREASED" -> R.string.market_error_version_not_increased
    "FORKED_FROM_NOT_INSTALLED", "FORKED_FROM_IMMUTABLE" -> R.string.market_error_forked
    "FORKED_FROM_BLOCKED" -> R.string.market_error_forked_blocked
    "FORBIDDEN" -> R.string.market_error_forbidden
    "ID_MISMATCH", "VERSION_MISMATCH", "INVALID_DOCUMENT", "CHECK_FAILED" -> R.string.market_error_publish_check
    MarketUpdater.CHANGED -> R.string.market_error_changed
    MarketUpdater.NOT_UPDATABLE -> R.string.market_error_not_updatable
    else -> R.string.market_error_unknown
}

/** Runs a market call from a screen: null when it worked, else the fixed code of the failure. Nothing the server wrote is kept. */
internal suspend fun marketFailure(block: suspend () -> Unit): String? = try {
    block()
    null
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (failure: MarketException) {
    failure.code
} catch (_: Exception) {
    MarketException.UNKNOWN
}

/** Upload words: a blocked or withdrawn macro is the user's own here, not one to install. */
@StringRes
internal fun publishErrorText(code: String?): Int = when (code) {
    "MACRO_BLOCKED" -> R.string.market_error_publish_blocked
    "MACRO_WITHDRAWN" -> R.string.market_error_publish_withdrawn
    else -> marketErrorText(code)
}

/** One reason a macro cannot be shared, in words; [path] says where. An unknown code (a newer server) shows its fixed name. */
internal fun issueText(resources: Resources, code: String, path: String, detail: String? = null): String {
    val text = when (code) {
        "TOO_LARGE" -> resources.getString(R.string.market_issue_too_large)
        "SECRET_DEFAULT" -> resources.getString(R.string.market_issue_secret_default)
        "CREDENTIAL_HEADER" -> resources.getString(R.string.market_issue_credential_header)
        "CREDENTIAL_QUERY" -> resources.getString(R.string.market_issue_credential_query)
        "USES_CALL" -> resources.getString(R.string.market_issue_uses_call)
        "USES_WEBHOOK" -> resources.getString(R.string.market_issue_uses_webhook)
        "UNKNOWN_TYPE" -> resources.getString(R.string.market_issue_unknown_type, detail ?: "")
        "URL_NOT_HTTP" -> resources.getString(R.string.market_issue_url_not_http)
        "HOST_HEADER" -> resources.getString(R.string.market_issue_host_header)
        "HEADERS_NOT_LITERAL" -> resources.getString(R.string.market_issue_headers_not_literal)
        "SECRET_LITERAL_SET" -> resources.getString(R.string.market_issue_secret_literal_set)
        "PRIVATE_ADDRESS" -> resources.getString(R.string.market_issue_private_address)
        "USES_MACRO_CONTROL" -> resources.getString(R.string.market_issue_uses_macro_control)
        else -> resources.getString(R.string.market_issue_other, code)
    }
    return if (path.isEmpty()) text else text + " (" + resources.getString(R.string.market_issue_where, path) + ")"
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
        link.updateRequired -> resources.getString(R.string.market_state_update_required)
        link.reregister -> resources.getString(R.string.market_state_reregister)
        link.withdrawn ->resources.getString(R.string.market_state_withdrawn)
        link.updateAvailable -> resources.getString(R.string.market_state_update, link.publishedVersion)
        link.registrationPending -> resources.getString(R.string.market_state_pending)
        else -> null
    }
    val origin = resources.getString(R.string.market_origin, link.slug)
    return if (state == null) origin else "$origin · $state"
}
