package app.dalkak.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.ui.components.EmptyState
import app.dalkak.ui.components.ScreenTitle
import app.dalkak.ui.icons.DalkakIcons

/** "준비 중" 한 화면. 할 수 있는 행동이 아직 없어 버튼은 두지 않는다. */
@Composable
fun MarketScreen(modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        ScreenTitle(stringResource(R.string.tab_market))
        EmptyState(
            icon = DalkakIcons.Store,
            title = stringResource(R.string.market_title),
            body = stringResource(R.string.market_body),
        )
    }
}
