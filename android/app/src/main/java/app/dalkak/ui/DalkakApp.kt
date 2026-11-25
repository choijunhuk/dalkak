package app.dalkak.ui

import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import app.dalkak.ui.screens.HomeScreen
import app.dalkak.ui.screens.MacrosScreen
import app.dalkak.ui.screens.MarketScreen
import app.dalkak.ui.screens.SettingsScreen
import app.dalkak.ui.theme.DalkakTheme

@Composable
fun DalkakApp() {
    DalkakTheme {
        val nav = rememberNavController()
        val current by nav.currentBackStackEntryAsState()
        Scaffold(
            bottomBar = {
                NavigationBar {
                    Tab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = current?.destination?.hierarchy?.any { it.route == tab.route } == true,
                            onClick = {
                                nav.navigate(tab.route) {
                                    // 탭마다 상태(스크롤 등)를 저장하고 돌아오면 복원한다.
                                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            label = { Text(stringResource(tab.label)) },
                        )
                    }
                }
            },
        ) { padding ->
            NavHost(nav, startDestination = Tab.Home.route, modifier = Modifier.padding(padding)) {
                composable(Tab.Home.route) { HomeScreen() }
                composable(Tab.Macros.route) { MacrosScreen() }
                composable(Tab.Market.route) { MarketScreen() }
                composable(Tab.Settings.route) { SettingsScreen() }
            }
        }
    }
}
