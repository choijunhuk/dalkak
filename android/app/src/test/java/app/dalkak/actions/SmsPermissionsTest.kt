package app.dalkak.actions

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsPermissionsTest {
    private fun missing(
        permissions: Set<String> = setOf(SmsPermissions.SEND),
        granted: Boolean = false,
        dryRun: Boolean = false,
        askedBefore: Boolean = false,
        full: Boolean = true,
    ) = SmsPermissions.missingBeforeManualRun(permissions, { granted }, dryRun, askedBefore, full)

    @Test
    fun aRealRunByHandOfAMacroThatSendsAsksForTheMissingSendPermission() {
        assertEquals(listOf(SmsPermissions.SEND), missing())
        // Receiving is the status check's business, not the run's.
        assertEquals(listOf(SmsPermissions.SEND), missing(permissions = SmsPermissions.ALL))
        assertTrue(missing(permissions = setOf(SmsPermissions.RECEIVE)).isEmpty())
    }

    @Test
    fun noAskWhenGrantedWhenDryWhenAskedBeforeOrInThePlayBuild() {
        assertTrue(missing(granted = true).isEmpty())
        assertTrue(missing(dryRun = true).isEmpty())
        assertTrue(missing(askedBefore = true).isEmpty())
        assertTrue(missing(full = false).isEmpty())
        assertTrue(missing(permissions = emptySet()).isEmpty())
    }

    @Test
    fun theFailureTextSendsTheUserToTheAppSettingsNotToTheStatusCheck() {
        val strings = File("src/main/res/values/strings.xml").readText()
        val text = Regex("""<string name="fail_sms_no_permission">(.*?)</string>""").find(strings)!!.groupValues[1]
        assertTrue(text, "설정 &gt; 앱 &gt; 딸깍 &gt; 권한" in text)
        assertFalse(text, "상태 점검" in text)
    }
}
