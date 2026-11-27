package app.dalkak.actions

import android.content.Context

/** The `play` build has no SMS: no port, no permission, no receiver (see src/full for the other one). */
internal object SmsPlatform {
    @Suppress("UNUSED_PARAMETER")
    fun port(context: Context): SmsPort? = null
}
