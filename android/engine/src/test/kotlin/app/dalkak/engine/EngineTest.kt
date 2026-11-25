package app.dalkak.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class EngineTest {
    @Test
    fun formatVersionIsOne() {
        assertEquals(1, FORMAT_VERSION)
    }
}
