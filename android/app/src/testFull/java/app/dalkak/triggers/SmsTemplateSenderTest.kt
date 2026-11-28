package app.dalkak.triggers

import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.ParseResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Full build only (`testFullDebugUnitTest`): the play plan has no sms.received trigger. */
class SmsTemplateSenderTest {
    @Test
    fun aTemplateSenderCannotBeResolvedBeforeTheMessageExists() {
        val document = (MacroParser().parse(
            "dalkak: 1\nid: s\nname: s\nversion: 1.0.0\nwhen: [{ sms.received: { from: '{{vars.n}}' } }]\ndo:\n  - log: {message: x}",
        ) as ParseResult.Success).document
        val plan = planTriggers(listOf(document))
        assertTrue(plan.registrations.isEmpty())
        assertEquals(listOf(ProblemKind.UNRESOLVED_VALUE), plan.problems.map { it.kind })
    }
}
