package app.dalkak

import android.app.Application
import app.dalkak.runtime.MacroRuntime

/**
 * Owns the [MacroRuntime] for the life of the process. Alarms, boot and the foreground service can
 * start the process without an activity, so the runtime cannot belong to a screen.
 */
class DalkakApplication : Application() {
    val runtime: MacroRuntime by lazy { MacroRuntime(this) }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(app.dalkak.actions.AppVisibility)
        runtime.start()
    }
}
