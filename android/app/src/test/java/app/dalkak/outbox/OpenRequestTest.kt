package app.dalkak.outbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRequestTest {
    private val run = "123e4567-e89b-12d3-a456-426614174000"

    @Test
    fun aNotificationTapWithOurOwnIdsIsAccepted() {
        assertEquals("deposit-alert" to run, openRequestOf("deposit-alert", run))
    }

    @Test
    fun idsOfAnotherShapeAreIgnoredBeforeTheyBecomeAPath() {
        assertNull(openRequestOf(null, run))
        assertNull(openRequestOf("deposit", null))
        assertNull(openRequestOf("../../settings", run))
        assertNull(openRequestOf("deposit/extra", run))
        assertNull(openRequestOf("Deposit", run))
        assertNull(openRequestOf("deposit?x=1", run))
        assertNull(openRequestOf("{id}", run))
        assertNull(openRequestOf("", run))
        assertNull(openRequestOf("a".repeat(65), run))
        assertNull(openRequestOf("deposit", "run-1"))
        assertNull(openRequestOf("deposit", "$run/../x"))
        assertNull(openRequestOf("deposit", "$run\n"))
        assertNull(openRequestOf("deposit", ""))
    }

    @Test
    fun theNotificationPermissionIsOnlyAskedAboutFromAndroid13() {
        for (sdk in 26..32) assertFalse("API $sdk has no notification permission", notificationPermissionRequired(sdk))
        assertTrue(notificationPermissionRequired(33))
        assertTrue(notificationPermissionRequired(35))
    }

    @Test
    fun everyRunHasItsOwnTapTarget() {
        val other = "123e4567-e89b-12d3-a456-426614174001"
        assertNotEquals(alertTapUri("deposit", run), alertTapUri("deposit", other))
        assertNotEquals(alertTapUri("deposit", run), alertTapUri("other", run))
        // Two tags with the same hash code no longer share a pending intent: the data is what tells them apart.
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertNotEquals(alertTapUri("aa", run), alertTapUri("bb", run))
    }
}
