package app.dalkak.runtime

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The play build has no sms.received trigger (`testPlayDebugUnitTest`); the full build's side is in `src/testFull`. */
class SmsTriggerRuntimePlayTest : TriggerRuntimeHarness() {
    @Test
    fun smsIsNotPlannedInThePlayBuild() {
        val process = Device().process()
        process.macros.save(yaml("sms", "[{ sms.received: {} }]"))
        process.start()
        assertTrue(process.triggers.plan.registrations.isEmpty())
        assertEquals(0, runBlocking { process.triggers.onSms(sms()) })
    }
}
