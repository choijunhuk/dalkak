package app.dalkak.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.dalkak.DalkakState
import app.dalkak.R
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.engine.run.RunStatus
import app.dalkak.ui.screens.HomeScreen
import app.dalkak.ui.screens.MacroEditorScreen
import app.dalkak.ui.screens.MacrosScreen
import app.dalkak.ui.screens.MarketScreen
import app.dalkak.ui.screens.RunDetailScreen
import app.dalkak.ui.screens.RunHistoryScreen
import app.dalkak.ui.screens.SettingsScreen
import app.dalkak.ui.theme.DalkakTheme
import kotlinx.coroutines.launch

private const val EDITOR = "editor/{id}?template={template}"
private const val HISTORY = "history/{id}"
private const val RUN = "run/{id}"

@Composable
fun DalkakApp(state: DalkakState) {
    DalkakTheme {
        val nav = rememberNavController()
        val current by nav.currentBackStackEntryAsState()
        val snapshot by state.snapshot.collectAsState()
        val context = LocalContext.current
        val resources = LocalResources.current
        val scope = rememberCoroutineScope()
        val snackbar = remember { SnackbarHostState() }
        val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            state.resumeRunsAfterPermission()
        }

        LaunchedEffect(state, resources) {
            state.notices.collect { snackbar.showSnackbar(resources.getString(it)) }
        }

        if (Build.VERSION.SDK_INT >= 33 && snapshot.explainNotifications) {
            AlertDialog(
                onDismissRequest = state::resumeRunsAfterPermission,
                title = { Text(stringResource(R.string.notification_channel_name)) },
                text = { Text(stringResource(R.string.notification_permission_explanation)) },
                confirmButton = {
                    TextButton(onClick = {
                        state.dismissNotificationExplanation()
                        askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }) { Text(stringResource(R.string.notification_permission_continue)) }
                },
                dismissButton = {
                    TextButton(onClick = state::resumeRunsAfterPermission) {
                        Text(stringResource(R.string.notification_permission_decline))
                    }
                },
            )
        }

        val create: (MacroTemplate) -> Unit = { template ->
            nav.navigate("editor/${newMacroId()}?template=${template.name}")
        }
        val back: () -> Unit = { nav.popBackStack() }
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = {
                if (current == null || Tab.entries.any { it.route == current?.destination?.route }) {
                    NavigationBar {
                        Tab.entries.forEach { tab ->
                            NavigationBarItem(
                                selected = current?.destination?.hierarchy?.any { it.route == tab.route } == true,
                                onClick = {
                                    nav.navigate(tab.route) {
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
                }
            },
        ) { padding ->
            NavHost(nav, startDestination = Tab.Home.route, modifier = Modifier.padding(padding)) {
                composable(Tab.Home.route) {
                    if (snapshot.loading) Loading()
                    else HomeScreen(snapshot, create) { nav.navigate("run/${it.id}") }
                }
                composable(Tab.Macros.route) {
                    if (snapshot.loading) Loading()
                    else MacrosScreen(
                        snapshot = snapshot,
                        onCreate = { create(MacroTemplate.Starter) },
                        onEdit = { nav.navigate("editor/$it") },
                        onEnabled = state::setEnabled,
                        onHistory = { nav.navigate("history/$it") },
                    )
                }
                composable(Tab.Market.route) { MarketScreen() }
                composable(Tab.Settings.route) { SettingsScreen() }
                composable(
                    EDITOR,
                    arguments = listOf(navArgument("template") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    }),
                ) { entry ->
                    if (snapshot.loading) {
                        Loading()
                    } else {
                        val id = requireNotNull(entry.arguments?.getString("id"))
                        val savedId = entry.savedStateHandle.get<String>("savedId")
                        val template = entry.arguments?.getString("template")?.let(MacroTemplate::valueOf)
                        val initial = remember(entry) {
                            snapshot.macros.firstOrNull { it.document.metadata.id == (savedId ?: id) }
                        }
                        val initialYaml = initial?.yaml ?: remember(entry) { template?.yaml(context, id) }
                        if (initialYaml == null) {
                            MissingFile(back)
                        } else {
                            MacroEditorScreen(
                                initialYaml = initialYaml,
                                initialId = initial?.document?.metadata?.id,
                                onBack = back,
                                onSave = { yaml, previousId ->
                                    state.save(yaml, previousId)?.also {
                                        entry.savedStateHandle["savedId"] = it.document.metadata.id
                                    }
                                },
                                onRun = { macro, dry -> state.requestRun(macro, dry) },
                                onDuplicate = { sourceId ->
                                    val source = snapshot.macros.firstOrNull { it.document.metadata.id == sourceId }
                                    if (source != null) scope.launch {
                                        val name = resources.getString(R.string.macro_duplicate_name, source.document.metadata.name)
                                        state.duplicate(sourceId, newMacroId(), name)?.let {
                                            nav.navigate("editor/${it.document.metadata.id}")
                                        }
                                    }
                                },
                                onDelete = { state.delete(it); back() },
                                onHistory = { nav.navigate("history/$it") },
                            )
                        }
                    }
                }
                composable(HISTORY) { entry ->
                    val id = entry.arguments?.getString("id")
                    val name = snapshot.macros.firstOrNull { it.document.metadata.id == id }?.document?.metadata?.name
                    if (snapshot.loading) Loading()
                    else RunHistoryScreen(
                        name = name ?: id.orEmpty(),
                        records = snapshot.records.filter { it.macroId == id },
                        onBack = back,
                        onOpen = { nav.navigate("run/${it.id}") },
                    )
                }
                composable(RUN) { entry ->
                    val id = entry.arguments?.getString("id")
                    val record = snapshot.records.firstOrNull { it.id == id }
                    if (snapshot.loading) Loading()
                    else if (record == null) MissingFile(back)
                    else {
                        val macro = snapshot.macros.firstOrNull { it.document.metadata.id == record.macroId }?.document
                        LaunchedEffect(record.id) {
                            if (record.status == RunStatus.FAILED) state.markReviewed(record)
                        }
                        RunDetailScreen(
                            record = record,
                            macro = macro,
                            onBack = back,
                            onRerun = { previous ->
                                if (macro != null) state.requestRun(macro, previous.dryRun, TriggerEvent(previous.triggerType))
                            },
                            canRerun = macro != null && record.triggerType == "manual",
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Loading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

@Composable
private fun MissingFile(onBack: () -> Unit) {
    AlertDialog(
        onDismissRequest = onBack,
        text = { Text(stringResource(R.string.storage_item_missing)) },
        confirmButton = { TextButton(onClick = onBack) { Text(stringResource(R.string.editor_back)) } },
    )
}
