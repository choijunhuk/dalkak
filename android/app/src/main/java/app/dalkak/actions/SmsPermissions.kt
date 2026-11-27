package app.dalkak.actions

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.validate.MacroValidator

/** The names only (a string compared with the engine's list); nothing here asks for a permission. The `play` manifest does not declare them. */
object SmsPermissions {
    const val RECEIVE = "android.permission.RECEIVE_SMS"
    const val SEND = "android.permission.SEND_SMS"
    val ALL = setOf(RECEIVE, SEND)

    /** The text message permissions [doc] needs, derived by the engine from the triggers and steps it has. */
    fun neededBy(doc: MacroDoc): Set<String> = MacroValidator.permissions(doc) intersect ALL

    /** The macro has an `sms.*` trigger or step: it may send messages or read the ones it receives. */
    fun usesSms(doc: MacroDoc): Boolean = neededBy(doc).isNotEmpty()
}
