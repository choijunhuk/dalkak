package app.dalkak.ui

import app.dalkak.R
import org.junit.Assert.assertEquals
import org.junit.Test

class TabTest {
    @Test
    fun fourTabsInDesignOrder() {
        assertEquals(listOf("home", "macros", "market", "settings"), Tab.entries.map { it.route })
        assertEquals(
            listOf(R.string.tab_home, R.string.tab_macros, R.string.tab_market, R.string.tab_settings),
            Tab.entries.map { it.label },
        )
    }
}
