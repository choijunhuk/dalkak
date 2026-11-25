package app.dalkak.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import app.dalkak.ui.theme.DalkakShapes
import app.dalkak.ui.theme.DalkakTypography
import app.dalkak.ui.theme.DarkExtraColors
import app.dalkak.ui.theme.DarkScheme
import app.dalkak.ui.theme.LightExtraColors
import app.dalkak.ui.theme.LightScheme
import org.junit.Assert.assertEquals
import org.junit.Test

/** docs/DESIGN.md 3, 4절의 값과 테마가 일치하는지 확인한다. */
class ThemeTokensTest {
    private fun c(hex: Long) = Color(0xFF000000 or hex)

    @Test
    fun lightTokens() {
        val s = LightScheme
        assertEquals(c(0x3D5AFE), s.primary)
        assertEquals(c(0xFAFAFC), s.surface)
        assertEquals(c(0xFFFFFF), s.surfaceContainer)
        assertEquals(c(0xE2E3EA), s.outlineVariant)
        assertEquals(c(0x8B8E9E), s.outline)
        assertEquals(c(0x1B1C22), s.onSurface)
        assertEquals(c(0x5A5D69), s.onSurfaceVariant)
        assertEquals(c(0xE3E8FF), s.primaryContainer)
        assertEquals(c(0xE03131), s.error)
        val x = LightExtraColors
        assertEquals(listOf(c(0xE8590C), c(0x7048E8), c(0x0C8599), c(0x2F9E44), c(0xF08C00)),
            listOf(x.roleWhen, x.roleIf, x.roleDo, x.success, x.warning))
    }

    @Test
    fun darkTokens() {
        val s = DarkScheme
        assertEquals(c(0xB4C0FF), s.primary)
        assertEquals(c(0x121318), s.surface)
        assertEquals(c(0x1C1D24), s.surfaceContainer)
        assertEquals(c(0x33353F), s.outlineVariant)
        assertEquals(c(0x7B7E8E), s.outline)
        assertEquals(c(0xE6E7EE), s.onSurface)
        assertEquals(c(0xA3A6B3), s.onSurfaceVariant)
        assertEquals(c(0x2A3170), s.primaryContainer)
        assertEquals(c(0xFF8787), s.error)
        val x = DarkExtraColors
        assertEquals(listOf(c(0xFFA066), c(0xB197FC), c(0x66D9E8), c(0x69DB7C), c(0xFFD43B)),
            listOf(x.roleWhen, x.roleIf, x.roleDo, x.success, x.warning))
    }

    @Test
    fun typeAndShape() {
        assertEquals(22.sp, DalkakTypography.titleLarge.fontSize)
        assertEquals(17.sp, DalkakTypography.titleMedium.fontSize)
        assertEquals(15.sp, DalkakTypography.bodyLarge.fontSize)
        assertEquals(13.sp, DalkakTypography.bodySmall.fontSize)
        // 칩 8dp, 버튼 12dp, 카드 16dp. 밀도 1이면 px가 dp와 같다.
        val d = Density(1f)
        fun corner(s: CornerBasedShape) = s.topStart.toPx(Size.Zero, d)
        assertEquals(listOf(8f, 12f, 16f), listOf(DalkakShapes.small, DalkakShapes.medium, DalkakShapes.large).map(::corner))
    }
}
