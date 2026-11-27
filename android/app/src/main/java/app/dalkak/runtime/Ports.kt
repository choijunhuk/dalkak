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

    /** The alarm schedule could not be written (disk full): alarms may not run as planned. */
    fun scheduleSaveFailed()

    /** A damaged ledger file was put aside; firings that waited in it have no record. */
    fun ledgerDamaged()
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

/** Calls [task] every [periodMillis] until the returned handle is closed. */
fun interface Renewer {
    fun every(periodMillis: Long, task: Runnable): AutoCloseable

    companion object {
        /** One daemon timer thread, created on first use. */
        val Timer = object : Renewer {
            private val timer by lazy { java.util.Timer("dalkak-wake", true) }

            override fun every(periodMillis: Long, task: Runnable): AutoCloseable {
                val job = object : java.util.TimerTask() {
                    override fun run() = task.run()
                }
                timer.schedule(job, periodMillis, periodMillis)
                return AutoCloseable { job.cancel() }
            }
        }
    }
}

/**
 * Counts holders so the lock is held while any run is in flight and let go when the last one ends.
 * The raw lock is taken for [timeoutMillis] at a time and taken again every half of it while holders
 * remain, so a long run keeps the CPU awake. After [ceilingMillis] of one unbroken hold the renewal
 * stops (the lock then runs out by itself): a run stuck forever must not hold the CPU forever.
 */
class CountedWake(
    private val lock: RawWakeLock,
    private val timeoutMillis: Long,
    private val ceilingMillis: Long = 6L * 3_600_000L,
    private val renewer: Renewer = Renewer.Timer,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : WakePort {
    private var holders = 0
    private var heldSince = 0L
    private var renewal: AutoCloseable? = null

    @Synchronized
    override fun acquire() {
        holders++
        if (holders == 1) {
            heldSince = elapsedMillis()
            renewal = renewer.every(timeoutMillis / 2) { renew() }
        }
        lock.acquire(timeoutMillis)
    }

    @Synchronized
    override fun release() {
        if (holders == 0) return
        holders--
        if (holders == 0) {
            renewal?.close()
            renewal = null
            lock.release()
        }
    }

    @Synchronized
    private fun renew() {
        if (holders == 0) return
        if (elapsedMillis() - heldSince > ceilingMillis) {
            renewal?.close()
            renewal = null
            java.util.logging.Logger.getLogger(CountedWake::class.java.name).warning("실행이 너무 오래 이어져 CPU 잠금 갱신을 멈춥니다.")
            return
        }
        lock.acquire(timeoutMillis)
    }
}
