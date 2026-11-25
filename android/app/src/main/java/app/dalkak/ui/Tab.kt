package app.dalkak.ui

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import app.dalkak.R
import app.dalkak.ui.icons.DalkakIcons

/** 하단 탭 4개. 순서는 docs/DESIGN.md 5절을 따른다. */
enum class Tab(val route: String, @param:StringRes val label: Int, val icon: ImageVector) {
    Home("home", R.string.tab_home, DalkakIcons.Home),
    Macros("macros", R.string.tab_macros, DalkakIcons.List),
    Market("market", R.string.tab_market, DalkakIcons.Store),
    Settings("settings", R.string.tab_settings, DalkakIcons.Sliders),
}
