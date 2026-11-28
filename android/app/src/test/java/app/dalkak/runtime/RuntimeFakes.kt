package app.dalkak.runtime

import app.dalkak.store.BrokenReason
import app.dalkak.triggers.AlarmSlot
import app.dalkak.triggers.LedgerFile
import app.dalkak.triggers.LedgerReadException
import java.io.IOException
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** The device, replaced for the JVM: shared by the runtime tests. */

object TestMessages : RunMessages {
    override fun interrupted(wasRunning: Boolean) = if (wasRunning) "interrupted while running" else "interrupted before start"
    override fun notStarted(reason: BrokenReason?, detail: String?) = "not started: $reason"
    override fun queueFull(limit: Int) = "queue full at $limit"
    override fun tooOften() = "too often"
    override fun missedWhileOff() = "missed"
    override fun notStartedJournal() = "no journal"
    override fun notStartedTriggerChanged() = "trigger changed"
    override fun notStartedArrived() = "arrived only"
    override fun unexpectedFailure() = "unexpected"
    override fun detailLost() = "(no steps)"
    override fun notStartedBootUnreadable() = "boot unreadable"
}

class FakeClock(@Volatile var wallMillis: Long, @Volatile var elapsed: Long = 0L) : Clock {
    override fun now(): Instant = Instant.ofEpochMilli(wallMillis)
    override fun elapsedMillis(): Long = elapsed
}

/** Like AlarmManager: one alarm per key (a new one replaces it), retry alarms beside them, one-shot. */
class FakeAlarms : AlarmPort {
    val sets: MutableList<AlarmSlot> = Collections.synchronizedList(mutableListOf())
    val retries: MutableList<AlarmSlot> = Collections.synchronizedList(mutableListOf())
    val cancels: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** What is set now: the regular alarm of each key. */
    val pending: MutableMap<String, AlarmSlot> = Collections.synchronizedMap(LinkedHashMap())
    val pendingRetries: MutableMap<String, AlarmSlot> = Collections.synchronizedMap(LinkedHashMap())

    @Volatile var exact = true

    /** Runs at the start of every set (a test can hold one here). */
    @Volatile var beforeSet: (AlarmSlot, Boolean) -> Unit = { _, _ -> }

    override fun set(slot: AlarmSlot, retry: Boolean) {
        beforeSet(slot, retry)
        if (refuseSet) throw SecurityException("alarm refused")
        if (retry) {
            retries += slot
            pendingRetries[slot.key] = slot
        } else {
            sets += slot
            pending[slot.key] = slot
        }
    }

    /** Fails every set while true, as AlarmManager can. */
    @Volatile var refuseSet = false

    override fun cancel(key: String) {
        cancels += key
        pending.remove(key)
        pendingRetries.remove(key)
    }

    override fun canScheduleExact() = exact
}

class FakeService : ServicePort {
    val starts = AtomicInteger()
    val stops = AtomicInteger()
    @Volatile var refuse = false
    override fun start() {
        starts.incrementAndGet()
        if (refuse) throw IllegalStateException("not allowed")
    }

    override fun stop() {
        stops.incrementAndGet()
    }

    override fun refresh() = Unit
}

class FakeNotices : Notices {
    val lost = AtomicInteger()
    val serviceFailed = AtomicInteger()
    val scheduleFailed = AtomicInteger()
    val ledgerDamaged = AtomicInteger()
    val ledgerUnreadable = AtomicInteger()
    val intakeDropped = AtomicInteger()
    override fun intakeDropped() {
        intakeDropped.incrementAndGet()
    }

    override fun runRecordLost() {
        lost.incrementAndGet()
    }

    override fun serviceStartFailed() {
        serviceFailed.incrementAndGet()
    }

    override fun scheduleSaveFailed() {
        scheduleFailed.incrementAndGet()
    }

    override fun ledgerUnreadable() {
        ledgerUnreadable.incrementAndGet()
    }

    override fun ledgerDamaged() {
        ledgerDamaged.incrementAndGet()
    }
}

class FakeWake : WakePort {
    val acquired = AtomicInteger()
    val released = AtomicInteger()
    override fun acquire() {
        acquired.incrementAndGet()
    }

    override fun release() {
        released.incrementAndGet()
    }
}

/** The ledger's one file, in memory. Reads and writes can be made to fail; [failWriteWhen] picks writes by their content. */
class MemoryLedgerFile(@Volatile var text: String? = null) : LedgerFile {
    @Volatile var failRead = false
    @Volatile var failWrite = false
    @Volatile var failPutAside = false
    @Volatile var failWriteWhen: (String) -> Boolean = { false }

    /** Runs before each write, outside any check (a test can hold a write here). */
    @Volatile var beforeWrite: (String) -> Unit = {}
    @Volatile var aside: String? = null
    val writes = AtomicInteger()

    override fun read(): String? {
        if (failRead) throw LedgerReadException("injected read failure")
        return text
    }

    override fun write(text: String) {
        beforeWrite(text)
        if (failWrite || failWriteWhen(text)) throw IOException("injected write failure")
        writes.incrementAndGet()
        this.text = text
        afterWrite(text)
    }

    /** Runs after each write that succeeded. */
    @Volatile var afterWrite: (String) -> Unit = {}

    override fun putAside() {
        if (failPutAside) throw IOException("injected move failure")
        aside = text
        text = null
    }
}
