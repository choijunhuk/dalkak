package app.dalkak.runtime

import app.dalkak.triggers.AlarmSlot
import java.time.Instant

/**
 * What the runtime needs from the device. The app passes Android-backed versions; the tests pass
 * fakes, so the assembly (start order, alarms, service, ledger) can be exercised on the JVM.
 */
interface AlarmPort {
    /** Sets (or replaces) the alarm for [slot]. The slot carries everything the alarm intent must hold. */
    fun set(slot: AlarmSlot)
    fun cancel(key: String)
    fun canScheduleExact(): Boolean
}

interface ServicePort {
    /** Asks Android for the foreground service. Throws when Android refuses. */
    fun start()
    fun stop()
    /** Tells a running service to read the plan again. */
    fun refresh()
}

/** Last-resort messages to the user that do not depend on a screen being open. */
interface Notices {
    fun runRecordLost()
    fun serviceStartFailed()
}

interface Clock {
    fun now(): Instant

    /** Time since the device started, not affected by changes of the wall clock. */
    fun elapsedMillis(): Long
}

/** Keeps the CPU awake while runs are in flight. [acquire] and [release] are paired by the pipeline. */
interface WakePort {
    fun acquire()
    fun release()
}

interface RawWakeLock {
    fun acquire(timeoutMillis: Long)
    fun release()
}

/** Counts holders so the lock is held while any run is in flight and let go when the last one ends. */
class CountedWake(private val lock: RawWakeLock, private val timeoutMillis: Long) : WakePort {
    private var holders = 0

    @Synchronized
    override fun acquire() {
        holders++
        lock.acquire(timeoutMillis)
    }

    @Synchronized
    override fun release() {
        if (holders == 0) return
        holders--
        if (holders == 0) lock.release()
    }
}
