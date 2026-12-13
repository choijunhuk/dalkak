package app.dalkak.runtime

import app.dalkak.engine.run.Executor
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.service.ServiceSupervisor
import app.dalkak.store.JsonRunStore
import app.dalkak.store.MacroStore
import app.dalkak.store.RunKind
import app.dalkak.triggers.FiringLedger
import app.dalkak.triggers.LedgerJson
import app.dalkak.triggers.LedgerState
import app.dalkak.triggers.SmsInfo
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/**
 * The assembly of start, ledger, alarms, queue and service, with the device replaced by fakes.
 * "A restart" is a new [Process] on the same [Device]: nothing in memory survives, the files do.
 * Shared by [TriggerRuntimeTest] and the build-specific tests under `src/testFull` and `src/testPlay`.
 */
abstract class TriggerRuntimeHarness {
    @get:Rule val temporary = TemporaryFolder()
    protected val utc: ZoneId = ZoneId.of("UTC")

    /** What survives a process: the folder, the ledger file, the boot counter. */
    protected inner class Device(val clock: FakeClock = FakeClock(morning)) {
        val dir: File = temporary.newFolder()
        val ledgerFile = MemoryLedgerFile()
        @Volatile var bootCount: Int? = 1

        fun process(
            handler: ActionHandler = ActionHandler { _, _ -> emptyMap() },
            maxPending: Int = 10,
            waitMillis: Long = 9_000L,
            intentEnabled: () -> Boolean = { true },
            listingKnown: () -> Boolean = { true },
        ) = Process(this, handler, maxPending, waitMillis, intentEnabled, listingKnown)

        /** Writes the ledger a process that died left: [firings] were its own (another session). */
        fun leave(state: LedgerState) {
            ledgerFile.text = LedgerJson.encode(state)
        }
    }

    protected inner class Process(
        val device: Device,
        val handler: ActionHandler,
        maxPending: Int,
        waitMillis: Long,
        intentEnabled: () -> Boolean,
        listingKnown: () -> Boolean,
    ) {
        val clock = device.clock
        val macros = MacroStore(File(device.dir, "macros"))
        val source = FlakyMacros(macros)
        val ledger = FiringLedger(device.ledgerFile) { clock.wallMillis }
        val runs = FlakyRunStore(JsonRunStore(File(device.dir, "runs"), protect = {
            val state = ledger.current() ?: throw IOException("unknown")
            ({ id: String -> id in state.firings || state.slots.values.any { it.firingId == id } })
        }))
        val alarms = FakeAlarms()
        val service = FakeService()
        val notices = FakeNotices()
        val wake = FakeWake()
        val serviceRunning = MutableStateFlow(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** What the pipeline reported for each saved record: the record, its kind and the source its firing carried. */
        val savedWithSource: MutableList<Triple<RunRecord, RunKind, String?>> = Collections.synchronizedList(mutableListOf())
        val pipeline = RunPipeline(
            scope = scope, macros = source, runs = runs, ledger = ledger,
            executorFor = { lookup -> Executor(handler, macroLookup = lookup) },
            messages = TestMessages, hashOf = { "hash" }, clock = { clock.now() }, maxPending = maxPending, wake = wake,
            retryPause = { delay(20) },
            onRecordSaved = { record, kind, source -> savedWithSource += Triple(record, kind, source) },
        )
        val triggers = TriggerRuntime(
            scope, source, pipeline, ledger, alarms, ServiceSupervisor(service, notices, serviceRunning), notices, TestMessages, clock,
            docs = { macros.listAll().macros.map { it.document } },
            unreadableIds = { macros.listAll().broken.map { it.id }.toSet() },
            listingKnown = listingKnown, bootCount = { device.bootCount }, intentEnabled = intentEnabled, zone = { utc }, waitMillis = waitMillis,
            ownPackage = OWN_PACKAGE,
        )

        /** The same steps as `MacroRuntime.start`. */
        fun start() = runBlocking {
            triggers.recoverStale(macros.idsOnDisk())
            triggers.releaseStart()
        }

        fun records(id: String) = runs.history(id, 0, 300).records
        fun state() = checkNotNull(ledger.current())
        fun slot() = state().slots.values.single()
        fun firings() = state().firings

        fun waitUntil(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) = runBlocking {
            try {
                withTimeout(timeoutMs) { while (!condition()) delay(10) }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("timed out waiting for $what")
            }
        }

        fun idle() {
            waitUntil("no runs in flight") { pipeline.activeRuns() == 0 }
            waitUntil("the ledger is settled") { ledger.current()?.firings.orEmpty().values.none { it.session != "dead" } }
        }
    }

    protected fun yaml(id: String, whenClause: String, title: String = "t") = """
        dalkak: 1
        id: $id
        name: $id
        version: 1.0.0
        when: $whenClause
        do:
          - notify: { title: '$title', text: x }
    """.trimIndent()

    protected val OWN_PACKAGE = "app.dalkak"
    protected val morning = Instant.parse("2026-11-27T07:00:00Z").toEpochMilli()

    protected fun countingHandler(ran: AtomicInteger) = ActionHandler { _, _ -> ran.incrementAndGet(); emptyMap() }

    protected fun sms(from: String = "+821012345678", text: String = "인증번호 123456") = SmsInfo(from, text, morning)
}
