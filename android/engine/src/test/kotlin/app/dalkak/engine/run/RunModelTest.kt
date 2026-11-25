package app.dalkak.engine.run

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

class RunModelTest {
    @Test
    fun eventAndContextSnapshotCollectionsAtConstructionAndCopy() {
        val nested = mutableListOf<Any?>("before")
        val values = mutableMapOf<String, Any?>("payload" to nested)
        val event = TriggerEvent("manual", values)
        val eventCopy = event.copy(values = values)
        val context = RunContext(event, values)
        val contextCopy = context.copy(variables = values)

        nested.clear()
        values.clear()

        for (snapshot in listOf(event.values, eventCopy.values, context.variables, contextCopy.variables)) {
            assertEquals(mapOf("payload" to listOf("before")), snapshot)
            assertFailsWith<UnsupportedOperationException> { (snapshot as MutableMap).clear() }
            assertFailsWith<UnsupportedOperationException> { (snapshot["payload"] as MutableList<*>).clear() }
        }
        assertEquals(event, eventCopy)
        assertEquals(context, contextCopy)
        assertEquals(event.hashCode(), eventCopy.hashCode())
        assertEquals(context.hashCode(), contextCopy.hashCode())
        val (typeId, eventValues) = event
        assertEquals("manual", typeId)
        assertEquals(event.values, eventValues)
    }

    @Test
    fun recordsSnapshotCollectionsAtConstructionAndCopy() {
        val nested = mutableListOf<Any?>("before")
        val values = mutableMapOf<String, Any?>("payload" to nested)
        val errors = mutableListOf("temporary")
        val step = StepRecord("do[0]", "log", StepStatus.SUCCESS, 1, 0,
            input = values, output = values, attemptErrors = errors)
        val stepCopy = step.copy(input = values, output = values, attemptErrors = errors)
        val steps = mutableListOf(step)
        val record = RunRecord("run", "macro", "1", "manual", Instant.EPOCH, Instant.EPOCH,
            RunStatus.SUCCESS, steps, false)
        val recordCopy = record.copy(steps = steps)

        nested.clear()
        values.clear()
        errors.clear()
        steps.clear()

        for (snapshot in listOf(step, stepCopy)) {
            assertEquals(mapOf("payload" to listOf("before")), snapshot.input)
            assertEquals(mapOf("payload" to listOf("before")), snapshot.output)
            assertEquals(listOf("temporary"), snapshot.attemptErrors)
            assertFailsWith<UnsupportedOperationException> { (snapshot.input as MutableMap).clear() }
            assertFailsWith<UnsupportedOperationException> { (snapshot.output["payload"] as MutableList<*>).clear() }
            assertFailsWith<UnsupportedOperationException> { (snapshot.attemptErrors as MutableList).clear() }
        }
        for (snapshot in listOf(record, recordCopy)) {
            assertEquals(listOf(step), snapshot.steps)
            assertFailsWith<UnsupportedOperationException> { (snapshot.steps as MutableList).clear() }
        }
        assertEquals(step, stepCopy)
        assertEquals(record, recordCopy)
        assertEquals(step.hashCode(), stepCopy.hashCode())
        assertEquals(record.hashCode(), recordCopy.hashCode())
        assertEquals(step.input, step.component6())
        assertEquals(record.steps, record.component8())
        assertContains(record.toString(), "before")
        assertContains(record.toString(), "temporary")
    }
}
