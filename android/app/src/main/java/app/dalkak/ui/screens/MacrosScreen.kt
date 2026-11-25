package app.dalkak.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.ui.components.EmptyState
import app.dalkak.ui.components.ScreenTitle
import app.dalkak.ui.icons.DalkakIcons

/** FAB(56dp) + 아래 16dp + 위 16dp. 목록 맨 아래가 FAB에 가리지 않게 한다. */
private val FabClearance = 88.dp

/** 빈 목록 상태 (docs/DESIGN.md 6.2, 7). */
@Composable
fun MacrosScreen(modifier: Modifier = Modifier) {
    Scaffold(
        modifier = modifier,
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0),
        floatingActionButton = {
            FloatingActionButton(
                onClick = {}, // 편집기 연결은 다음 작업
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                elevation = FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp),
            ) {
                Icon(DalkakIcons.Plus, contentDescription = stringResource(R.string.add_macro), modifier = Modifier.size(24.dp))
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = FabClearance),
        ) {
            item { ScreenTitle(stringResource(R.string.tab_macros)) }
            item {
                EmptyState(
                    icon = DalkakIcons.List,
                    title = stringResource(R.string.empty_macros_title),
                    body = stringResource(R.string.empty_macros_body),
                    actionLabel = stringResource(R.string.create_first_macro),
                    onAction = {}, // 편집기 연결은 다음 작업
                )
            }
        }
    }
}
