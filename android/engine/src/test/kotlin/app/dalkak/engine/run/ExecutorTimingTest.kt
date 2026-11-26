package app.dalkak.engine.run

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.RetryPolicy
import app.dalkak.engine.model.Step
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.model.Trigger
import app.dalkak.engine.spi.ActionHandler
import app.dalkak.engine.spi.Clock
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ExecutorTimingTest {
    private val event = RunContext(TriggerEvent("manual"))

    private fun document(
        steps: List<Step>,
        onError: List<Step> = emptyList(),
    ) = MacroDoc(
        metadata = MacroMetadata("timing-test", "Timing test", "1.0.0"),
        triggers = listOf(Trigger("manual")),
        steps = steps,
        onError = onError,
    )

    private fun notification(options: StepOptions = StepOptions()) = Step.Action(
        "notify",
        mapOf("title" to "Test", "text" to "Message"),
        options,
    )

    private fun TestScope.clock() = object : Clock {
        override fun now(): Instant = Instant.ofEpochMilli(testScheduler.currentTime)
        override fun monotonicMillis(): Long = testScheduler.currentTime
    }

    @Test
    fun retryMaximumCountsAdditionalAttempts() = runTest {
        var calls = 0
        val executor = Executor(
            ActionHandler { _, _ ->
                calls++
                if (calls < 3) error("temporary")
                emptyMap()
            },
            clock = clock(),
        )
        val record = executor.run(document(listOf(notification(StepOptions(retry = RetryPolicy(2))))), event)

        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(3, calls)
        assertEquals(3, record.steps.single().attempts)
        assertEquals(listOf("temporary", "temporary"), record.steps.single().attemptErrors)
    }

    @Test
    fun invalidRetryPoliciesFailBeforeHandlerDispatch() = runTest {
        var calls = 0
        val executor = Executor(ActionHandler { _, _ -> calls++; emptyMap() }, clock = clock())
        for ((retry, field) in listOf(
            RetryPolicy(11) to "retry.max",
            RetryPolicy(0, "3600001ms") to "retry.backoff",
        )) {
            val record = executor.run(document(listOf(notification(StepOptions(retry = retry)))), event)
            assertEquals(RunStatus.FAILED, record.status)
            assertContains(record.errorMessage.orEmpty(), field)
            assertEquals(0, calls)
        }
    }

    @Test
    fun backoffUsesVirtualTimeBetweenAttempts() = runTest {
        var calls = 0
        val executor = Executor(
            ActionHandler { _, _ ->
                calls++
                if (calls == 1) error("temporary")
                emptyMap()
            },
            clock = clock(),
        )
        val pending = backgroundScope.async {
            executor.run(document(listOf(notification(StepOptions(retry = RetryPolicy(1, "2s"))))), event)
        }

        runCurrent()
        assertEquals(1, calls)
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(1, calls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, calls)
        assertEquals(2_000L, pending.await().steps.single().elapsedMillis)
    }

    @Test
    fun timeoutAppliesToEachAttemptAndTriggersRetry() = runTest {
        var calls = 0
        val executor = Executor(
            ActionHandler { _, _ ->
                calls++
                delay(10_000)
                emptyMap()
            },
            clock = clock(),
        )
        val record = executor.run(
            document(listOf(notification(StepOptions(timeout = "1s", retry = RetryPolicy(1, "500ms"))))),
            event,
        )

        assertEquals(RunStatus.FAILED, record.status)
        assertEquals(StepStatus.FAILED, record.steps.single().status)
        assertEquals(2, calls)
        assertEquals(2, record.steps.single().attempts)
        assertEquals(2_500L, record.steps.single().elapsedMillis)
        assertTrue(record.steps.single().errorMessage.orEmpty().contains("timed out"))
    }

    @Test
    fun httpTransportGetsThePerAttemptTimeoutInMilliseconds() = runTest {
        val timeouts = mutableListOf<Any?>()
        val executor = Executor(ActionHandler { _, parameters ->
            timeouts.add(parameters["timeout"])
            if (timeouts.size == 1) error("temporary")
            emptyMap()
        }, clock = clock(), summarizeActionInput = { _, parameters, options ->
            parameters + ("requestedTimeout" to options.timeout)
        })
        val parameters = mapOf("url" to "https://example.invalid/")
        val record = executor.run(document(listOf(
            Step.Action("http.request", parameters, StepOptions(timeout = "2s", retry = RetryPolicy(1))),
            Step.Action("http.request", parameters),
        )), event)

        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(listOf<Any?>(2_000L, 2_000L, null), timeouts)
        assertEquals(listOf("2s", null), record.steps.map { it.input["requestedTimeout"] })
        assertTrue(record.steps.none { "timeout" in it.input })
    }

    @Test
    fun lateHandlerReturnFailsAndKeepsPreviousSaveAsValue() = runTest {
        var elapsed = 0L
        var calls = 0
        val clock = object : Clock {
            override fun now() = Instant.EPOCH.plusMillis(elapsed)
            override fun monotonicMillis() = elapsed
        }
        val executor = Executor(ActionHandler { _, _ ->
            if (++calls == 1) mapOf("value" to "previous")
            else {
                elapsed += 1_001
                mapOf("value" to "too late")
            }
        }, clock = clock)
        val record = executor.run(document(listOf(
            notification(StepOptions(saveAs = "result")),
            notification(StepOptions(timeout = "1s", saveAs = "result", continueOnError = true)),
            Step.Action("log", mapOf("message" to "{{result.value}}")),
        )), event)

        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(listOf(StepStatus.SUCCESS, StepStatus.FAILED, StepStatus.SUCCESS), record.steps.map { it.status })
        assertContains(record.steps[1].errorMessage.orEmpty(), "timed out")
        assertEquals(emptyMap(), record.steps[1].output)
        assertEquals("previous", record.steps.last().output["message"])
    }

    @Test
    fun waitUsesVirtualTimeAndProducesElapsedDuration() = runTest {
        val executor = Executor(clock = clock())
        val record = executor.run(document(listOf(Step.Action("wait", mapOf("for" to "5m")))), event)

        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(300_000L, record.steps.single().elapsedMillis)
        assertEquals(Instant.ofEpochMilli(300_000), record.endedAt)
    }

    @Test
    fun continueOnErrorRecordsFailureAndExecutesNextStep() = runTest {
        val executor = Executor(ActionHandler { _, _ -> error("device unavailable") }, clock = clock())
        val record = executor.run(
            document(
                listOf(
                    notification(StepOptions(continueOnError = true)),
                    Step.Action("log", mapOf("message" to "continued")),
                ),
            ),
            event,
        )

        assertEquals(RunStatus.SUCCESS, record.status)
        assertEquals(listOf(StepStatus.FAILED, StepStatus.SUCCESS), record.steps.map { it.status })
        assertEquals("continued", record.steps[1].output["message"])
    }

    @Test
    fun finalFailureExecutesOnErrorWithTheOriginalMessage() = runTest {
        val executor = Executor(ActionHandler { _, _ -> error("device unavailable") }, clock = clock())
        val record = executor.run(
            document(
                listOf(notification()),
                onError = listOf(Step.Action("log", mapOf("message" to "{{error.message}}"))),
            ),
            event,
        )

        assertEquals(RunStatus.FAILED, record.status)
        assertEquals("device unavailable", record.errorMessage)
        assertEquals("device unavailable", record.steps.last().output["message"])
        assertEquals("on_error[0]", record.steps.last().path)
    }

    @Test
    fun cancellationDuringWaitCompletesCancelledRecord() = runTest {
        val executor = Executor(clock = clock())
        var completed: RunRecord? = null
        val pending = backgroundScope.launch {
            executor.run(document(listOf(Step.Action("wait", mapOf("for" to "1h")))), event) { completed = it }
        }

        runCurrent()
        pending.cancel()
        runCurrent()

        val record = assertNotNull(completed)
        assertEquals(RunStatus.CANCELLED, record.status)
        assertEquals(StepStatus.CANCELLED, record.steps.single().status)
        assertEquals(1, record.steps.single().attempts)
    }

    @Test
    fun cancellationDuringBackoffDoesNotStartAnotherAttempt() = runTest {
        var calls = 0
        val executor = Executor(
            ActionHandler { _, _ ->
                calls++
                error("offline")
            },
            clock = clock(),
        )
        var completed: RunRecord? = null
        val pending = backgroundScope.launch {
            executor.run(
                document(listOf(notification(StepOptions(retry = RetryPolicy(3, "1h"))))),
                event,
            ) { completed = it }
        }

        runCurrent()
        pending.cancel()
        runCurrent()

        val record = assertNotNull(completed)
        assertEquals(RunStatus.CANCELLED, record.status)
        assertEquals(StepStatus.CANCELLED, record.steps.single().status)
        assertEquals(1, calls)
        assertEquals(1, record.steps.single().attempts)
    }
}
