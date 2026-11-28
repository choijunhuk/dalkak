package app.dalkak.market

import org.json.JSONObject

/**
 * The email side of the market account (market design section 3). The anonymous account gets an email address:
 * `PUT /auth/v1/user {email}` mails a 6 digit code, `POST /auth/v1/verify {type: "email_change", email, token}` confirms
 * it and answers with a new session. The user id does not change, so installs and links stay valid.
 * The captcha token has its place in each request body and stays empty until M4a-4.
 */
class MarketAccount(private val client: MarketClient) {
    /** The confirmed email, or null while the account is anonymous. */
    val email: String? get() = client.linkedEmail()

    /** Asks the auth server to mail a code to [address]. Throws [MarketException]. */
    fun requestCode(address: String, captchaToken: String? = null) {
        val clean = address.trim()
        if (!EMAIL.matches(clean)) throw MarketException(MarketException.EMAIL_INVALID)
        client.put("/auth/v1/user", withCaptcha(JSONObject().put("email", clean), captchaToken))
    }

    /** Confirms the code from the mail. The new session is stored; the account is then linked. Throws [MarketException]. */
    fun confirm(address: String, code: String, captchaToken: String? = null) {
        val clean = address.trim()
        val token = code.trim()
        if (!EMAIL.matches(clean)) throw MarketException(MarketException.EMAIL_INVALID)
        if (!CODE.matches(token)) throw MarketException(MarketException.OTP_INVALID)
        client.postForSession(
            "/auth/v1/verify",
            withCaptcha(JSONObject().put("type", "email_change").put("email", clean).put("token", token), captchaToken),
        )
    }

    /**
     * Deletes the account on the server, then drops the session. The links stay: the next sync meets a new anonymous
     * account and registers the installs again (market design section 6). Throws [MarketException]; nothing is
     * dropped when the server did not answer well.
     */
    fun delete() {
        // The account the device has, nothing else: a token that cannot be renewed fails the deletion (no new account is made to delete).
        client.postWithExistingAccount("/functions/v1/delete_account", JSONObject())
        client.forgetSession()
    }

    private fun withCaptcha(body: JSONObject, token: String?): JSONObject {
        if (!token.isNullOrBlank()) body.put("gotrue_meta_security", JSONObject().put("captcha_token", token))
        return body
    }

    private companion object {
        val EMAIL = Regex("[^\\s@]{1,64}@[^\\s@]{1,190}\\.[^\\s@.]{2,}")
        val CODE = Regex("[0-9]{6}")
    }
}
