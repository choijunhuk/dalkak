package app.dalkak.triggers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiWatcherTest {
    private class FakePort(var connected: Set<Long> = emptySet()) : WifiNetworkPort {
        var listener: WifiNetworkPort.Listener? = null
        var closed = false
        /** What happens right after the state is read (the device keeps changing while the watcher starts). */
        var afterCurrent: () -> Unit = {}

        /** What Android reports as soon as the callback is registered. */
        var onRegister: (WifiNetworkPort.Listener) -> Unit = {}
        override fun current() = connected.also { afterCurrent() }
        override fun watch(listener: WifiNetworkPort.Listener): AutoCloseable {
            this.listener = listener
            onRegister(listener)
            return AutoCloseable { closed = true; this.listener = null }
        }
    }

    /** Time that moves only when the test says so. */
    private class FakeDelay : WifiDelay {
        private class Job(val due: Long, val task: () -> Unit, var cancelled: Boolean = false)

        var now = 0L
        private val jobs = mutableListOf<Job>()
        val waiting get() = jobs.count { !it.cancelled }

        override fun after(millis: Long, task: () -> Unit): AutoCloseable {
            val job = Job(now + millis, task)
            jobs += job
            return AutoCloseable { job.cancelled = true }
        }

        fun advance(millis: Long) {
            now += millis
            jobs.filter { !it.cancelled && it.due <= now }.also { jobs.removeAll(it) }.forEach { it.task() }
        }
    }

    private val events = mutableListOf<WifiEvent>()
    private val delay = FakeDelay()

    private fun watcher(port: FakePort) = WifiWatcher(port, delay, graceMillis = 5_000L) { events += it }.also { it.start() }

    @Test
    fun theStateAtStartIsTheBaselineAndTheFirstReportsOfItAreNotAConnection() {
        val port = FakePort(connected = setOf(7L))
        watcher(port)
        // Android reports the network that was already there right after registering.
        port.listener!!.available(7L)
        delay.advance(60_000L)
        assertEquals(emptyList<WifiEvent>(), events)
    }

    @Test
    fun aConnectionAfterTheStartIsAnEventAtOnce() {
        val port = FakePort()
        watcher(port)
        port.listener!!.available(1L)
        assertEquals(listOf(WifiEvent.CONNECTED), events)
        // A second report of the same state (another network, a repeated report) is not another event.
        port.listener!!.available(1L)
        port.listener!!.available(2L)
        assertEquals(listOf(WifiEvent.CONNECTED), events)
    }

    @Test
    fun aDisconnectionIsAnEventOnlyAfterTheGracePeriod() {
        val port = FakePort(connected = setOf(1L))
        watcher(port)
        port.listener!!.lost(1L)
        delay.advance(4_999L)
        assertEquals(emptyList<WifiEvent>(), events)
        delay.advance(1L)
        assertEquals(listOf(WifiEvent.DISCONNECTED), events)
        // And it is a change of state: connecting again is the next event.
        port.listener!!.available(1L)
        assertEquals(listOf(WifiEvent.DISCONNECTED, WifiEvent.CONNECTED), events)
    }

    @Test
    fun aShortDropAndReconnectMakesNoEventAtAll() {
        val port = FakePort(connected = setOf(1L))
        watcher(port)
        port.listener!!.lost(1L)
        delay.advance(2_000L)
        port.listener!!.available(2L)
        assertEquals(0, delay.waiting)
        delay.advance(60_000L)
        assertEquals(emptyList<WifiEvent>(), events)
        // The new network is the connection now: losing it is a real disconnection.
        port.listener!!.lost(2L)
        delay.advance(5_000L)
        assertEquals(listOf(WifiEvent.DISCONNECTED), events)
    }

    @Test
    fun losingOneOfTwoNetworksIsNotADisconnection() {
        val port = FakePort(connected = setOf(1L, 2L))
        watcher(port)
        port.listener!!.lost(1L)
        assertEquals(0, delay.waiting)
        delay.advance(60_000L)
        assertEquals(emptyList<WifiEvent>(), events)
        port.listener!!.lost(2L)
        delay.advance(5_000L)
        assertEquals(listOf(WifiEvent.DISCONNECTED), events)
    }

    @Test
    fun startingWithoutWifiAndLosingANetworkNeverSeenMakesNoEvent() {
        val port = FakePort()
        watcher(port)
        port.listener!!.lost(9L)
        delay.advance(60_000L)
        assertEquals(emptyList<WifiEvent>(), events)
    }

    @Test
    fun aDropBetweenReadingTheBaselineAndRegisteringDoesNotBlockLaterEvents() {
        val port = FakePort(connected = setOf(1L))
        // The network goes away right after the state is read; Android tells a registered callback.
        port.afterCurrent = { port.connected = emptySet(); port.listener?.lost(1L) }
        watcher(port)
        delay.advance(5_000L)
        assertEquals(listOf(WifiEvent.DISCONNECTED), events)
        port.listener!!.available(2L)
        port.listener!!.lost(2L)
        delay.advance(5_000L)
        assertEquals(listOf(WifiEvent.DISCONNECTED, WifiEvent.CONNECTED, WifiEvent.DISCONNECTED), events)
    }

    @Test
    fun reportsMadeWhileRegisteringWaitForTheBaselineAndAreNoConnection() {
        val port = FakePort(connected = setOf(5L))
        port.onRegister = { it.available(5L) }
        watcher(port)
        assertEquals(emptyList<WifiEvent>(), events)
    }

    @Test
    fun eventsAreHandedOnWithoutHoldingTheWatchersLock() {
        val port = FakePort(connected = setOf(1L))
        val held = mutableListOf<Boolean>()
        lateinit var watching: WifiWatcher
        watching = WifiWatcher(port, delay, graceMillis = 5_000L) { held += Thread.holdsLock(watching) }
        watching.start()
        port.listener!!.lost(1L)
        delay.advance(5_000L)
        port.listener!!.available(2L)
        assertEquals(listOf(false, false), held)
    }

    @Test
    fun closingStopsTheReportsAndCancelsAWaitingDisconnection() {
        val port = FakePort(connected = setOf(1L))
        val watching = watcher(port)
        port.listener!!.lost(1L)
        assertEquals(1, delay.waiting)
        watching.close()
        assertTrue(port.closed)
        assertEquals(0, delay.waiting)
        delay.advance(60_000L)
        assertEquals(emptyList<WifiEvent>(), events)
    }
}
