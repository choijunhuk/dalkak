package app.dalkak.triggers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationTriggersTest {
    private fun info(
        key: String = "k1", app: String = "com.bank", title: String = "신한", text: String = "입금 10,000원",
        ongoing: Boolean = false, summary: Boolean = false,
    ) = NotificationInfo(key, app, title, text, 1_000L, ongoing, summary)

    private val own = "app.dalkak"

    // ---- which notifications count ----

    @Test
    fun theAppsOwnNotificationsAreIgnoredSoAMacroCannotStartItself() {
        assertFalse(NotificationRules.relevant(info(app = own), own))
        assertTrue(NotificationRules.relevant(info(app = "com.bank"), own))
    }

    @Test
    fun ongoingNotificationsAndGroupSummariesAreIgnored() {
        assertFalse(NotificationRules.relevant(info(ongoing = true), own))
        assertFalse(NotificationRules.relevant(info(summary = true), own))
        assertTrue(NotificationRules.relevant(info(), own))
    }

    // ---- filters ----

    @Test
    fun anEmptyAppMeansEveryAppAndAnAppMustMatchExactly() {
        assertTrue(NotificationRules.matches(TriggerSpec.NotificationReceived("", ""), info()))
        assertTrue(NotificationRules.matches(TriggerSpec.NotificationReceived("com.bank", ""), info()))
        assertFalse(NotificationRules.matches(TriggerSpec.NotificationReceived("com.ban", ""), info()))
        assertFalse(NotificationRules.matches(TriggerSpec.NotificationReceived("com.other", ""), info()))
    }

    @Test
    fun theTextIsLookedForInTheTitleOrTheBodyWithoutRegardToCase() {
        val spec = { word: String -> TriggerSpec.NotificationReceived("", word) }
        assertTrue(NotificationRules.matches(spec("입금"), info()))
        assertTrue(NotificationRules.matches(spec("신한"), info(text = "other")))
        assertTrue(NotificationRules.matches(spec("DEPOSIT"), info(text = "A deposit of 5")))
        assertTrue(NotificationRules.matches(spec("deposit"), info(title = "DEPOSIT", text = "")))
        assertFalse(NotificationRules.matches(spec("출금"), info()))
        // A plain substring, not a pattern.
        assertFalse(NotificationRules.matches(spec("입.*원"), info()))
        assertTrue(NotificationRules.matches(spec("1.*"), info(text = "x 1.* y")))
    }

    @Test
    fun bothFiltersMustHold() {
        val spec = TriggerSpec.NotificationReceived("com.bank", "입금")
        assertTrue(NotificationRules.matches(spec, info()))
        assertFalse(NotificationRules.matches(spec, info(app = "com.chat")))
        assertFalse(NotificationRules.matches(spec, info(text = "출금")))
    }

    // ---- the same notification again ----

    @Test
    fun theSameKeyWithTheSameContentIsNotNewTwice() {
        val seen = NotificationDedupe()
        assertTrue(seen.isNew(info()))
        assertFalse(seen.isNew(info()))
        assertFalse(seen.isNew(info(ongoing = false)))
    }

    @Test
    fun aChangedTitleOrTextUnderTheSameKeyIsNewAgain() {
        val seen = NotificationDedupe()
        assertTrue(seen.isNew(info(text = "입금 10,000원")))
        assertTrue(seen.isNew(info(text = "입금 20,000원")))
        assertFalse(seen.isNew(info(text = "입금 20,000원")))
        assertTrue(seen.isNew(info(title = "다른 제목", text = "입금 20,000원")))
    }

    @Test
    fun anotherKeyWithTheSameContentIsANewNotification() {
        val seen = NotificationDedupe()
        assertTrue(seen.isNew(info(key = "a")))
        assertTrue(seen.isNew(info(key = "b")))
    }

    @Test
    fun aRemovedNotificationIsForgottenSoTheNextOneUnderItsKeyCounts() {
        val seen = NotificationDedupe()
        assertTrue(seen.isNew(info()))
        seen.forget("k1")
        assertTrue(seen.isNew(info()))
    }

    @Test
    fun onlyTheNewestKeysAreRemembered() {
        val seen = NotificationDedupe(capacity = 2)
        seen.isNew(info(key = "a"))
        seen.isNew(info(key = "b"))
        seen.isNew(info(key = "c"))
        // "a" was the oldest and is gone: it counts as new; "c" is still remembered.
        assertFalse(seen.isNew(info(key = "c")))
        assertTrue(seen.isNew(info(key = "a")))
    }
}
