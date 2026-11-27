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
    fun aKeywordOnlyInTheExpandedBodyOrOnlyInThePlainLineStillMatches() {
        val spec = { word: String -> TriggerSpec.NotificationReceived("", word) }
        // An inbox style: the expanded body holds the lines, the plain line only the last one.
        val inbox = info(text = "a\n입금 3,000원\nb", title = "메일").copy(shortText = "b")
        assertTrue(NotificationRules.matches(spec("입금"), inbox))
        assertTrue(NotificationRules.matches(spec("b"), inbox))
        // A big text that leaves out what the plain line says.
        assertTrue(NotificationRules.matches(spec("요약"), info(text = "긴 내용").copy(shortText = "요약 줄")))
        assertFalse(NotificationRules.matches(spec("없음"), inbox))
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
    fun aNotificationNotedAsShowingIsARepeatWhenPostedAgainButAChangeIsNew() {
        val seen = NotificationDedupe()
        seen.remember(info())
        assertFalse(seen.isNew(info()))
        assertTrue(seen.isNew(info(text = "다른 내용")))
    }

    @Test
    fun aKeyIsNotForgottenByUseOnlyByRemovalOrByTheCapacity() {
        val seen = NotificationDedupe(capacity = 3)
        seen.isNew(info(key = "a"))
        seen.isNew(info(key = "b"))
        // Looking at "a" again (a repeat) does not keep it ahead of newer keys, and nothing else removes it.
        assertFalse(seen.isNew(info(key = "a")))
        seen.isNew(info(key = "c"))
        assertFalse(seen.isNew(info(key = "a")))
        assertFalse(seen.isNew(info(key = "b")))
        // Past the capacity the oldest goes first.
        seen.isNew(info(key = "d"))
        assertTrue(seen.isNew(info(key = "a")))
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
