package app.dalkak.engine.run

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.RetryPolicy
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.model.WhenOffline
import app.dalkak.engine.spi.ActionFailure
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.engine.spi.Clock
import app.dalkak.engine.spi.QueueParams
import app.dalkak.engine.validate.IssueCode
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.Severity
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WhenOfflineTest {
    private val parser = MacroParser()

    private fun yaml(step: String) = """
        dalkak: 1
        id: sample
        name: x
        version: 1.0.0
        when: [{ manual: {} }]
        do:
          - $step
    """.trimIndent()

    private fun parse(step: String): MacroDoc = assertIs<ParseResult.Success>(parser.parse(yaml(step))).document

    private fun http(options: StepOptions) =
        MacroDoc(
            MacroMetadata("sample", "x", "1.0.0"), triggers = listOf(Trigger("manual")),
            steps = listOf(Step.Action("http.request", mapOf("url" to "https://example.invalid/"), options)),
        )

    private fun TestScope.clock() = object : Clock {
        override fun now(): Instant = Instant.ofEpochMilli(testScheduler.currentTime)
        override fun monotonicMillis(): Long = testScheduler.currentTime
    }

    @Test
    fun parserAndWriterKeepWhenOfflineThroughARoundTrip() {
        val original = parse("http.request: { url: 'https://e.com', retry: { max: 2, backoff: 5s, when_offline: queue } }")
        val retry = (original.steps.single() as Step.Action).options.retry!!
        assertEquals(WhenOffline.QUEUE, retry.whenOffline)
        val written = MacroWriter().write(original)
        assertTrue(Regex("\"?when_offline\"?: \"?queue\"?").containsMatchIn(written), written)
        val again = assertIs<ParseResult.Success>(parser.parse(written)).document
        assertEquals((again.steps.single() as Step.Action).options, (original.steps.single() as Step.Action).options)
        assertEquals(written, MacroWriter().write(again))
    }

    @Test
    fun unsetAndExplicitFailAreKeptApart() {
        val unset = parse("http.request: { url: 'https://e.com', retry: { max: 1 } }")
        assertNull((unset.steps.single() as Step.Action).options.retry!!.whenOffline)
        val fail = parse("http.request: { url: 'https://e.com', retry: { max: 1, when_offline: fail } }")
        assertEquals(WhenOffline.FAIL, (fail.steps.single() as Step.Action).options.retry!!.whenOffline)
        assertFalse("when_offline" in MacroWriter().write(unset))
    }

    @Test
    fun anUnknownWhenOfflineValueIsAParseError() {
        val result = parser.parse(yaml("http.request: { url: 'https://e.com', retry: { max: 1, when_offline: later } }"))
        val failure = assertIs<ParseResult.Failure>(result)
        assertTrue(failure.errors.any { it.path == "do[0].retry.when_offline" })
    }

    @Test
    fun anotherActionWithWhenOfflineIsAValidationError() {
        val doc = parse("log: { message: hi, retry: { max: 1, when_offline: queue } }")
        val issue = MacroValidator.validate(doc).single { it.code == IssueCode.WHEN_OFFLINE_UNSUPPORTED }
        assertEquals(Severity.ERROR, issue.severity)
        assertEquals("do[0].retry.when_offline", issue.path)
        // Also the default value, written out, is not allowed on another action.
        val explicit = parse("log: { message: hi, retry: { max: 1, when_offline: fail } }")
        assertTrue(MacroValidator.validate(explicit).any { it.code == IssueCode.WHEN_OFFLINE_UNSUPPORTED })
    }

    @Test
    fun queueTogetherWithSaveAsIsAValidationError() {
        val doc = parse("http.request: { url: 'https://e.com', save_as: res, retry: { max: 0, when_offline: queue } }")
        val issue = MacroValidator.validate(doc).single { it.code == IssueCode.QUEUED_SAVE_AS }
        assertEquals(Severity.ERROR, issue.severity)
        assertTrue("응답을 다음 단계에 넘길 수 없어요" in issue.message)
        val fine = parse("http.request: { url: 'https://e.com', save_as: res, retry: { max: 0, when_offline: fail } }")
        assertTrue(MacroValidator.validate(fine).none { it.severity == Severity.ERROR })
        val noSave = parse("http.request: { url: 'https://e.com', retry: { max: 0, when_offline: queue } }")
        assertTrue(MacroValidator.validate(noSave).none { it.severity == Severity.ERROR })
    }

    @Test
    fun theHandlerGetsTheQueueParametersOnlyForAQueueStep() = runTest {
        val seen = mutableListOf<Map<String, Any?>>()
        val executor = Executor(ActionHandler { _, parameters -> seen += parameters; emptyMap() }, clock = clock())
        executor.run(
            MacroDoc(
                MacroMetadata("sample", "x", "1.0.0"), triggers = listOf(Trigger("manual")),
                steps = listOf(
                    Step.Action("http.request", mapOf("url" to "https://a.invalid/"), StepOptions(retry = RetryPolicy(0, whenOffline = WhenOffline.QUEUE))),
                    Step.Action("http.request", mapOf("url" to "https://b.invalid/"), StepOptions(retry = RetryPolicy(1))),
                ),
            ),
            RunContext(TriggerEvent("manual"), runId = "run-1"),
        )
        val queued = seen[0]
        assertEquals("queue", queued[QueueParams.WHEN_OFFLINE])
        assertEquals("run-1", queued[QueueParams.RUN_ID])
        assertEquals("sample", queued[QueueParams.MACRO_ID])
        assertEquals("do[0]", queued[QueueParams.STEP_PATH])
        assertEquals(true, queued[QueueParams.LAST_ATTEMPT])
        assertFalse(seen[1].containsKey(QueueParams.WHEN_OFFLINE))
    }

    @Test
    fun aQueueStepHasOneDeliveryIdOnEveryAttemptAndAnotherOneForEachCallOfTheSamePath() = runTest {
        val ids = mutableListOf<Any?>()
        val executor = Executor(ActionHandler { _, parameters ->
            ids += parameters[QueueParams.DELIVERY_ID]
            // Every first attempt of a call fails once, so each call is attempted twice.
            if (ids.size % 2 == 1) throw ActionFailure("network")
            emptyMap()
        }, clock = clock())
        val queued = Step.Action("http.request", mapOf("url" to "https://a.invalid/"), StepOptions(retry = RetryPolicy(1, "0ms", WhenOffline.QUEUE)))
        val doc = MacroDoc(
            MacroMetadata("sample", "x", "1.0.0"), triggers = listOf(Trigger("manual")),
            steps = listOf(Step.Repeat(times = 2, steps = listOf(queued))),
        )
        assertEquals(RunStatus.SUCCESS, executor.run(doc, RunContext(TriggerEvent("manual"), runId = "run-1")).status)
        assertEquals(4, ids.size)
        assertEquals(ids[0], ids[1], "the attempts of one call share the id")
        assertEquals(ids[2], ids[3])
        assertTrue(ids[0] != ids[2], "the second turn of the loop is another delivery")
        assertTrue(ids.all { Regex("[0-9a-f]{32}").matches(it as String) })
        // The same run again gives the same ids (they come from the run id, the path and the turn).
        val first = ids.toList()
        ids.clear()
        executor.run(doc, RunContext(TriggerEvent("manual"), runId = "run-1"))
        assertEquals(first, ids.toList())
        val sameRun = ids.toList()
        ids.clear()
        executor.run(doc, RunContext(TriggerEvent("manual"), runId = "run-2"))
        assertTrue(ids[0] != sameRun[0], "another run has other ids")
    }

    @Test
    fun lastAttemptIsTrueOnlyAfterTheRetriesAreUsedUp() = runTest {
        val flags = mutableListOf<Any?>()
        val executor = Executor(ActionHandler { _, parameters ->
            flags += parameters[QueueParams.LAST_ATTEMPT]
            if (flags.size < 3) throw ActionFailure("network")
            emptyMap()
        }, clock = clock())
        val record = executor.run(
            http(StepOptions(retry = RetryPolicy(2, whenOffline = WhenOffline.QUEUE))), RunContext(TriggerEvent("manual")),
        )
        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(listOf<Any?>(false, false, true), flags)
    }

    @Test
    fun aHandlerThatQueuesGivesASuccessfulStepWithTheDeliveryOutput() = runTest {
        val executor = Executor(ActionHandler { _, _ -> mapOf("queued" to true, "delivery" to "d-1") }, clock = clock())
        val record = executor.run(
            http(StepOptions(retry = RetryPolicy(3, whenOffline = WhenOffline.QUEUE))), RunContext(TriggerEvent("manual")),
        )
        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(mapOf("queued" to true, "delivery" to "d-1"), record.steps.single().output)
        assertEquals(1, record.steps.single().attempts)
    }

    @Test
    fun theStepTimeoutCoversTheQueueingToo() = runTest {
        val executor = Executor(ActionHandler { _, _ ->
            delay(5_000)
            mapOf("queued" to true, "delivery" to "d-1")
        }, clock = clock())
        val record = executor.run(
            http(StepOptions(timeout = "1s", retry = RetryPolicy(0, whenOffline = WhenOffline.QUEUE))), RunContext(TriggerEvent("manual")),
        )
        assertEquals(RunStatus.FAILED, record.status)
        assertTrue(record.steps.single().errorMessage.orEmpty().contains("timed out"))
    }
}
