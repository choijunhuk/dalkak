package app.dalkak.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrokenDetailTest {
    @Test
    fun aSyntaxErrorOfAnUnreadableFileIsShownInKoreanWithItsLine() {
        val shown = brokenDetailMessage("3행: YAML 문법을 확인하세요: expected the node content, but found '<stream end>'") { "번역 $it" }
        assertTrue(shown, shown.startsWith("3행: YAML 문법을 확인하세요: 번역 "))
        assertFalse(shown, "expected the node content" in shown)
    }

    @Test
    fun otherDetailsPassThroughUnchanged() {
        assertEquals("5행: 알 수 없는 액션입니다.", brokenDetailMessage("5행: 알 수 없는 액션입니다.") { "x" })
        assertEquals("abc", brokenDetailMessage("abc") { "x" })
    }
}
