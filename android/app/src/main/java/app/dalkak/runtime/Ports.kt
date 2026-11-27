package app.dalkak.runtime

import app.dalkak.triggers.AlarmSlot
import java.time.Instant

/**
 * What the runtime needs from the device. The app passes Android-backed versions; the tests pass
 * fakes, so the assembly (start order, alarms, service, ledger) can be exercised on the JVM.
 */
interface AlarmPort {
    /**
     * Sets (or replaces) the alarm for [slot]. The slot carries everything the alarm intent must hold. A [retry]
     * alarm has an identity of its own: it never replaces the slot's alarm, and [cancel] does not touch it.
     */
    fun set(slot: AlarmSlot, retry: Boolean = false)

    /** Cancels the slot's alarm and its retry alarm. */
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

    /** A damaged ledger was put aside; firings that waited in it have no record. */
    fun ledgerDamaged()

    /** The ledger could not be read: what it holds is unknown, so nothing runs or is settled until it can be read. */
    fun ledgerUnreadable()

    /** A message or notification was thrown away because the intake queue was full (the implementation tells it once a day). */
    fun intakeDropped()
}

/**
 * A notice about a lasting problem (the ledger cannot be read, the schedule cannot be saved) is shown at most
 * once a day for each [key], also across process starts: [last] and [save] keep the time where the ledger is not.
 */
class DailyGate(private val last: (String) -> Long, private val save: (String, Long) -> Unit, private val now: () -> Long) {
    fun allow(key: String): Boolean {
        val time = now()
        val previous = last(key)
        if (previous in (time - DAY_MILLIS + 1)..time) return false
        save(key, time)
        return true
    }

    private companion object {
        const val DAY_MILLIS = 24L * 3_600_000L
    }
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
            private var timer = java.util.Timer("dalkak-wake", true)

            @Synchronized
            override fun every(periodMillis: Long, task: Runnable): AutoCloseable {
                // An exception in a task would end a Timer's thread for good; the task is wrapped so it cannot.
                val job = object : java.util.TimerTask() {
                    override fun run() {
                        try {
                            task.run()
                        } catch (failure: Exception) {
                            java.util.logging.Logger.getLogger(Renewer::class.java.name).warning("갱신 작업이 실패했습니다: ${failure.javaClass.simpleName}")
                        }
                    }
                }
                try {
                    timer.schedule(job, periodMillis, periodMillis)
                } catch (dead: IllegalStateException) {
                    // The thread died anyway (an Error): a new timer replaces it.
                    timer = java.util.Timer("dalkak-wake", true)
                    timer.schedule(job, periodMillis, periodMillis)
                }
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
            // A renewal that cannot be set must not break the run that asked for the lock: the lock then simply runs out.
            renewal = try {
                renewer.every(timeoutMillis / 2) { renew() }
            } catch (failure: RuntimeException) {
                LOGGER.warning("CPU 잠금 갱신을 등록하지 못했습니다: ${failure.javaClass.simpleName}")
                null
            }
        }
        try {
            lock.acquire(timeoutMillis)
        } catch (failure: RuntimeException) {
            LOGGER.warning("CPU 잠금을 잡지 못했습니다: ${failure.javaClass.simpleName}")
        }
    }

    @Synchronized
    override fun release() {
        if (holders == 0) return
        holders--
        if (holders == 0) {
            renewal?.close()
            renewal = null
            try {
                lock.release()
            } catch (failure: RuntimeException) {
                LOGGER.warning("CPU 잠금을 놓지 못했습니다: ${failure.javaClass.simpleName}")
            }
        }
    }

    @Synchronized
    private fun renew() {
        if (holders == 0) return
        if (elapsedMillis() - heldSince > ceilingMillis) {
            renewal?.close()
            renewal = null
            LOGGER.warning("실행이 너무 오래 이어져 CPU 잠금 갱신을 멈춥니다.")
            return
        }
        try {
            lock.acquire(timeoutMillis)
        } catch (failure: RuntimeException) {
            LOGGER.warning("CPU 잠금 갱신에 실패했습니다: ${failure.javaClass.simpleName}")
        }
    }

    private companion object {
        val LOGGER: java.util.logging.Logger = java.util.logging.Logger.getLogger(CountedWake::class.java.name)
    }
}
