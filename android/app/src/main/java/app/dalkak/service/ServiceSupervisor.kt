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

/**
 * The service's decision to take itself down. [ServiceSupervisor.update] asks for a refresh while the
 * status says running and for a start when it does not, so the status is turned off first and the need
 * is looked at again: a run submitted in between either is seen by the second look, or finds the
 * status off and asks for a start (which the service handles even while it is going down).
 */
object ServiceStopGate {
    /** True when the service must stop now. [setRunning] is the service's own status. */
    fun shouldStop(needed: () -> Boolean, setRunning: (Boolean) -> Unit): Boolean {
        if (needed()) return false
        setRunning(false)
        if (needed()) {
            setRunning(true)
            return false
        }
        return true
    }
}
