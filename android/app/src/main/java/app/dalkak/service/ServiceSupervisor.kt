package app.dalkak.service

import app.dalkak.runtime.Notices
import app.dalkak.runtime.ServicePort
import kotlinx.coroutines.flow.StateFlow

/**
 * Decides when the foreground service is asked for or let go, and says plainly when Android refuses.
 * [running] is the service's own word: it becomes true only after the service is in the foreground
 * and its receivers are registered. Asking for the service never makes it true.
 */
class ServiceSupervisor(
    private val port: ServicePort,
    private val notices: Notices,
    val running: StateFlow<Boolean>,
) {
    private var noticed = false

    /** [needed]: a macro waits for something that needs the service, or a run is going on. */
    @Synchronized
    fun update(needed: Boolean, force: Boolean = false) {
        if (!needed) {
            noticed = false
            port.stop()
            return
        }
        if (running.value) noticed = false
        if (running.value && !force) {
            port.refresh()
            return
        }
        try {
            port.start()
        } catch (failure: RuntimeException) {
            // IllegalStateException (not allowed to start from the background) and SecurityException.
            rejected()
        }
    }

    /** The service was started and Android then refused to put it in the foreground, or the start itself was refused. */
    @Synchronized
    fun rejected() {
        if (noticed) return
        noticed = true
        notices.serviceStartFailed()
    }
}
