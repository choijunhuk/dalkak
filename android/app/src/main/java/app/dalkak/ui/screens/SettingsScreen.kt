package app.dalkak.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.ui.components.ScreenTitle
import app.dalkak.ui.icons.DalkakIcons

private class Group(val icon: ImageVector, @param:StringRes val title: Int, @param:StringRes val sub: Int)

private val groups = listOf(
    Group(DalkakIcons.Sun, R.string.settings_general, R.string.settings_general_sub),
    Group(DalkakIcons.PlayCircle, R.string.settings_run, R.string.settings_run_sub),
    Group(DalkakIcons.Folder, R.string.settings_files, R.string.settings_files_sub),
    Group(DalkakIcons.Code, R.string.settings_dev, R.string.settings_dev_sub),
    Group(DalkakIcons.User, R.string.settings_account, R.string.settings_account_sub),
)

/** 묶음 5개 목록 (docs/DESIGN.md 6.8). 지금은 "개발자"와 "계정"만 하위 화면이 있다. */
@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    onOpenDeveloper: () -> Unit = {},
    onOpenAccount: () -> Unit = {},
    failureAlerts: Boolean = true,
    onFailureAlerts: (Boolean) -> Unit = {},
) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        ScreenTitle(stringResource(R.string.tab_settings))
        Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 4.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            val label = stringResource(R.string.settings_failure_alerts)
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.settings_failure_alerts_sub),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = failureAlerts,
                onCheckedChange = onFailureAlerts,
                modifier = Modifier.padding(start = 12.dp).semantics { contentDescription = label },
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        groups.forEachIndexed { i, g ->
            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        onClick = when (g.title) {
                            R.string.settings_dev -> onOpenDeveloper
                            R.string.settings_account -> onOpenAccount
                            else -> ({}) // 나머지 묶음의 하위 화면은 다음 작업
                        },
                    )
                    .heightIn(min = 72.dp)
                    .padding(horizontal = 4.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(g.icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
                Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                    Text(stringResource(g.title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(g.sub),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(DalkakIcons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
        }
    }
}
