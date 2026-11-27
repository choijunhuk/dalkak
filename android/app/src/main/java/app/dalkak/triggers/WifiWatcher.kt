package app.dalkak.triggers

enum class WifiEvent { CONNECTED, DISCONNECTED }

/** What the watcher needs from the device. Ids identify Wi-Fi networks (the platform's network handle). */
interface WifiNetworkPort {
    /** The Wi-Fi networks that are connected right now. */
    fun current(): Set<Long>

    /** Reports every Wi-Fi network that comes or goes (and, at once, the ones already there) until the result is closed. */
    fun watch(listener: Listener): AutoCloseable

    interface Listener {
        fun available(id: Long)
        fun lost(id: Long)
    }
}

/** Runs [task] once after [millis], on the same thread as the network reports. The result cancels it. */
fun interface WifiDelay {
    fun after(millis: Long, task: () -> Unit): AutoCloseable
}

/**
 * Turns the Wi-Fi reports into changes of one state: connected (some Wi-Fi network is up) or not.
 *
 * - The state at [start] is the baseline. The reports Android makes right after registering, for networks that
 *   were already connected, are not a connection. Only a change of state is an event.
 * - Connecting is an event at once. Disconnecting waits [graceMillis]: a short drop and reconnect (roaming
 *   between access points, a router that restarts the radio) is neither a disconnect nor a connect, so it
 *   makes no event. Without that, one blink would run both macros.
 *
 * Reports and the delayed task come on one thread; [start] and [close] come from another, hence the lock.
 */
class WifiWatcher(
    private val port: WifiNetworkPort,
    private val delay: WifiDelay,
    private val graceMillis: Long = GRACE_MILLIS,
    private val onEvent: (WifiEvent) -> Unit,
) : WifiNetworkPort.Listener {
    private val networks = HashSet<Long>()

    /** The state the last event announced (or the baseline). */
    private var announced = false
    private var pending: AutoCloseable? = null
    private var registration: AutoCloseable? = null

    /** True from the registration until the baseline is set: reports that come in that time wait in [early]. */
    private var starting = false
    private val early = ArrayList<Pair<Long, Boolean>>()

    fun start() {
        val event = synchronized(this) {
            // Registered first, so a change after the baseline is read cannot fall between the two (a network that
            // went away in that gap would stay in the set for good, as Android never reports it lost). What
            // Android reports at once for networks already there waits until the baseline is set, and the baseline
            // is the state read after registering: those reports are then no connection.
            starting = true
            registration = port.watch(this)
            networks.clear()
            networks += port.current()
            announced = networks.isNotEmpty()
            starting = false
            early.map { (id, up) -> if (up) connect(id) else { drop(id); null } }.also { early.clear() }.filterNotNull().lastOrNull()
        }
        event?.let(onEvent)
    }

    // The event is handed on after the lock is let go: the macro start behind it writes the ledger to disk, and
    // close() (the service's teardown, on the main thread) must not wait for that.
    override fun available(id: Long) {
        val event = synchronized(this) { if (starting) { early += id to true; null } else connect(id) }
        event?.let(onEvent)
    }

    override fun lost(id: Long) {
        synchronized(this) {
            if (starting) {
                early += id to false
            } else {
                drop(id)
            }
        }
    }

    private fun connect(id: Long): WifiEvent? {
        networks += id
        pending?.close()
        pending = null
        if (announced) return null
        announced = true
        return WifiEvent.CONNECTED
    }

    private fun drop(id: Long) {
        networks -= id
        if (networks.isEmpty() && announced && pending == null) pending = delay.after(graceMillis, ::settle)
    }

    private fun settle() {
        val event = synchronized(this) {
            pending = null
            // Checked again: a network that came back in the meantime cancelled this, but a task already running cannot be cancelled.
            if (networks.isEmpty() && announced) {
                announced = false
                WifiEvent.DISCONNECTED
            } else {
                null
            }
        }
        event?.let(onEvent)
    }

    @Synchronized
    fun close() {
        registration?.close()
        registration = null
        pending?.close()
        pending = null
    }

    companion object {
        const val GRACE_MILLIS = 5_000L
    }
}
