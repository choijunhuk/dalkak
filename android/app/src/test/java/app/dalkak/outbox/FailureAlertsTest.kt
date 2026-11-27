package app.dalkak.outbox

import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.store.RunKind
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FailureAlertsTest {
    private class Posted(val tag: String, val title: String, val text: String, val macroId: String, val runId: String)

    private val posted = mutableListOf<Posted>()
    private var enabled = true
    private val daily = mutableSetOf<String>()

    private val away = mutableSetOf<String>()

    private val alerts = FailureAlerts(
        startedAway = { it in away },
        enabled = { enabled },
        poster = object : AlertPoster {
            override fun post(tag: String, title: String, text: String, macroId: String, runId: String) {
                posted += Posted(tag, title, text, macroId, runId)
            }
        },
        text = object : AlertText {
            override fun runFailed(macroName: String, consecutive: Int) = "$macroName failed x$consecutive"
            override fun runFailedBody(reason: String?) = reason ?: "see records"
            override fun dropped(macroName: String) = "$macroName dropped"
            override fun droppedBody() = "too many"
            override fun deliveryFailed(macroName: String) = "$macroName not delivered"
            override fun deliveryFailedBody(method: String, host: String, reason: FailReason?) = "$method $host $reason"
        },
        nameOf = { "Name of $it" },
        dailyAllowed = { daily.add(it) },
    )

    private fun record(
        macro: String = "deposit", id: String = "run-1", trigger: String = "notification.received",
        status: RunStatus = RunStatus.FAILED, dryRun: Boolean = false, error: String? = "server said no",
    ) = RunRecord(id, macro, "1.0.0", trigger, Instant.EPOCH, Instant.EPOCH, status, emptyList(), dryRun, error)

    @Test
    fun aBackgroundFailureNotifiesWithTheRunItOpens() {
        alerts.runRecorded(record(), RunKind.NORMAL)
        val one = posted.single()
        assertEquals("run:deposit", one.tag)
        assertEquals("deposit", one.macroId)
        assertEquals("run-1", one.runId)
        assertEquals("Name of deposit failed x1", one.title)
        assertEquals("server said no", one.text)
    }

    @Test
    fun interruptedMissedAndNotStartedRunsNotifyToo() {
        listOf(RunKind.INTERRUPTED, RunKind.MISSED, RunKind.NOT_STARTED).forEachIndexed { index, kind ->
            alerts.runRecorded(record(id = "run-$index", macro = "m$index"), kind)
        }
        assertEquals(3, posted.size)
    }

    @Test
    fun manualRunsDryRunsSuccessesAndSkipsDoNotNotify() {
        alerts.runRecorded(record(trigger = "manual"), RunKind.NORMAL)
        alerts.runRecorded(record(dryRun = true), RunKind.NORMAL)
        alerts.runRecorded(record(status = RunStatus.SUCCESS), RunKind.NORMAL)
        alerts.runRecorded(record(status = RunStatus.SKIPPED), RunKind.NORMAL)
        alerts.runRecorded(record(status = RunStatus.CANCELLED), RunKind.NORMAL)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun aManualRunStartedFromTheWidgetOrTheTileNotifiesWhenItFailsAndANormalManualRunStillDoesNot() {
        away += "from-widget"
        alerts.runRecorded(record(id = "from-widget", trigger = "manual"), RunKind.NORMAL)
        alerts.runRecorded(record(id = "from-screen", trigger = "manual"), RunKind.NORMAL)
        assertEquals(listOf("from-widget"), posted.map { it.runId })
        // A success of such a run ends the count like any other.
        alerts.runRecorded(record(id = "ok", trigger = "manual", status = RunStatus.SUCCESS).also { away += "ok" }, RunKind.NORMAL)
        alerts.runRecorded(record(id = "again", trigger = "manual").also { away += "again" }, RunKind.NORMAL)
        assertEquals("Name of deposit failed x1", posted.last().title)
    }

    @Test
    fun aWidgetRunThatWasDroppedForAFullQueueNotifiesOnceADay() {
        away += setOf("d1", "d2")
        alerts.runRecorded(record(id = "d1", trigger = "manual"), RunKind.DROPPED)
        alerts.runRecorded(record(id = "d2", trigger = "manual"), RunKind.DROPPED)
        assertEquals(listOf("dropped:deposit"), posted.map { it.tag })
    }

    @Test
    fun failuresInARowOfOneMacroShareOneNotificationAndASuccessStartsTheCountAgain() {
        alerts.runRecorded(record(id = "a"), RunKind.NORMAL)
        alerts.runRecorded(record(id = "b"), RunKind.NORMAL)
        alerts.runRecorded(record(id = "other", macro = "other"), RunKind.NORMAL)
        assertEquals(listOf("run:deposit", "run:deposit", "run:other"), posted.map { it.tag })
        assertEquals("Name of deposit failed x2", posted[1].title)
        assertEquals("b", posted[1].runId)
        alerts.runRecorded(record(id = "c", status = RunStatus.SUCCESS), RunKind.NORMAL)
        alerts.runRecorded(record(id = "d"), RunKind.NORMAL)
        assertEquals("Name of deposit failed x1", posted.last().title)
    }

    @Test
    fun aMacroThatIsTurnedOffByTheSwitchNeverNotifies() {
        enabled = false
        alerts.runRecorded(record(), RunKind.NORMAL)
        alerts.runRecorded(record(), RunKind.DROPPED)
        alerts.deliveryFailed(failedDelivery())
        assertTrue(posted.isEmpty())
        // The count went on while the switch was off.
        enabled = true
        alerts.runRecorded(record(id = "x"), RunKind.NORMAL)
        assertEquals("Name of deposit failed x2", posted.single().title)
    }

    @Test
    fun aDroppedRunNotifiesOncePerMacroPerDay() {
        alerts.runRecorded(record(id = "a"), RunKind.DROPPED)
        alerts.runRecorded(record(id = "b"), RunKind.DROPPED)
        alerts.runRecorded(record(id = "c", macro = "other"), RunKind.DROPPED)
        assertEquals(listOf("dropped:deposit", "dropped:other"), posted.map { it.tag })
        // A drop is not a failure of the macro's own runs: it does not raise the count.
        alerts.runRecorded(record(id = "d"), RunKind.NORMAL)
        assertEquals("Name of deposit failed x1", posted.last().title)
    }

    private fun failedDelivery() = DeliveryResult(
        "d1", "deposit", "run-1", "do[0]", "POST", "example.com", DeliveryState.FAILED, null, FailReason.EXPIRED, 12, 0L, 7L,
    )

    @Test
    fun aDeliveryThatCouldNotBeMadeNotifiesWithMethodAndHostOnly() {
        alerts.deliveryFailed(failedDelivery())
        val one = posted.single()
        assertEquals("delivery:deposit", one.tag)
        assertEquals("run-1", one.runId)
        assertEquals("POST example.com EXPIRED", one.text)
    }
}
