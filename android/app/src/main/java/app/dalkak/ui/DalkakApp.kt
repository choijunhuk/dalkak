package app.dalkak.ui

import android.Manifest
import android.os.Build
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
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
import androidx.core.net.toUri
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import app.dalkak.actions.SmsPermissions
import app.dalkak.actions.mayHaveSentText
import app.dalkak.engine.run.RunRecord
import app.dalkak.health.HealthItemId
import app.dalkak.ui.editor.SmsRisk
import app.dalkak.engine.run.TriggerEvent
import app.dalkak.health.HealthAction
import app.dalkak.outbox.DeliveryView
import app.dalkak.store.RunSummary
import app.dalkak.ui.editor.MacroRef
import app.dalkak.store.StoredRun
import app.dalkak.ui.screens.AccountScreen
import app.dalkak.ui.screens.MarketManageScreen
import app.dalkak.ui.screens.MarketPublishScreen
import app.dalkak.ui.screens.MarketUpdateScreen
import app.dalkak.ui.screens.DeveloperSettingsScreen
import app.dalkak.ui.screens.HealthScreen
import app.dalkak.ui.screens.HomeScreen
import app.dalkak.ui.screens.MacroEditorScreen
import app.dalkak.ui.screens.MacrosScreen
import app.dalkak.ui.screens.MarketDetailScreen
import app.dalkak.ui.screens.MarketScreen
import app.dalkak.ui.screens.marketLinkLine
import app.dalkak.ui.screens.RunDetailScreen
import app.dalkak.ui.screens.RunHistoryScreen
import app.dalkak.ui.screens.SettingsScreen
import app.dalkak.ui.theme.DalkakTheme
import kotlinx.coroutines.launch

private const val EDITOR = "editor/{id}?template={template}"
private const val HISTORY = "history/{id}"
private const val RUN = "run/{macroId}/{id}"
private const val MARKET_DETAIL = "market/{id}"
private const val MARKET_MANAGE = "market/manage/{id}"
private const val MARKET_PUBLISH = "market/publish/{id}"
private const val MARKET_UPDATE = "market/update/{id}"
private const val ACCOUNT = "settings/account"
private const val HEALTH = "health"
private const val DEVELOPER = "settings/developer"
private const val HISTORY_PAGE_SIZE = 20

@Composable
fun DalkakApp(state: DalkakState) {
    DalkakTheme {
        val nav = rememberNavController()
        val current by nav.currentBackStackEntryAsState()
        val snapshot by state.snapshot.collectAsState()
        val health by state.health.collectAsState()
        val intentEnabled by state.intentTriggersEnabled.collectAsState()
        val failureAlerts by state.failureAlertsEnabled.collectAsState()
        val outboxChanges by state.outboxChanges.collectAsState()
        val openRequest by state.openRunRequest.collectAsState()
        val marketLinks by state.marketLinks.collectAsState()
        val context = LocalContext.current
        val resources = LocalResources.current
        val scope = rememberCoroutineScope()
        val snackbar = remember { SnackbarHostState() }
        val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            state.notificationPermissionResult()
        }

        val askSms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            state.smsPermissionResult()
        }
        val smsExplain by state.smsExplain.collectAsState()
        var confirmSmsEnable by remember { mutableStateOf<String?>(null) }

        smsExplain?.let { needed ->
            AlertDialog(
                onDismissRequest = state::dismissSmsExplain,
                title = { Text(stringResource(R.string.sms_risk_title)) },
                text = { Text(stringResource(R.string.sms_permission_explanation)) },
                confirmButton = {
                    TextButton(onClick = { askSms.launch(needed.toTypedArray()) }) { Text(stringResource(R.string.notification_permission_continue)) }
                },
                dismissButton = { TextButton(onClick = state::dismissSmsExplain) { Text(stringResource(R.string.notification_permission_decline)) } },
            )
        }
        confirmSmsEnable?.let { id ->
            AlertDialog(
                onDismissRequest = { confirmSmsEnable = null },
                title = { Text(stringResource(R.string.sms_risk_title)) },
                text = { Text(stringResource(R.string.sms_risk_body)) },
                confirmButton = {
                    TextButton(onClick = { SmsRisk.acknowledge(context); confirmSmsEnable = null; state.setEnabled(id, true) }) {
                        Text(stringResource(R.string.sms_risk_confirm))
                    }
                },
                dismissButton = { TextButton(onClick = { confirmSmsEnable = null }) { Text(stringResource(R.string.editor_cancel)) } },
            )
        }

        // A failure notification was tapped: its run opens once the macros are loaded.
        LaunchedEffect(openRequest, snapshot.loading) {
            val request = openRequest
            if (request != null && !snapshot.loading) {
                state.openRunRequest.value = null
                nav.navigate("run/${request.first}/${request.second}")
            }
        }

        LaunchedEffect(state, resources) {
            state.notices.collect { snackbar.showSnackbar(resources.getString(it)) }
        }

        if (Build.VERSION.SDK_INT >= 33 && snapshot.explainNotifications) {
            AlertDialog(
                onDismissRequest = state::deferNotificationPermission,
                title = { Text(stringResource(R.string.notification_channel_name)) },
                text = { Text(stringResource(R.string.notification_permission_explanation)) },
                confirmButton = {
                    TextButton(onClick = {
                        state.startNotificationPermissionPrompt()
                        askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }) { Text(stringResource(R.string.notification_permission_continue)) }
                },
                dismissButton = {
                    TextButton(onClick = state::deferNotificationPermission) {
                        Text(stringResource(R.string.notification_permission_decline))
                    }
                },
            )
        }

        val create: (MacroTemplate) -> Unit = { template ->
            nav.navigate("editor/${newMacroId()}?template=${template.name}")
        }
        val back: () -> Unit = { nav.popBackStack() }
        val openRun: (RunSummary) -> Unit = { nav.navigate("run/${it.macroId}/${it.id}") }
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
                    else {
                        LaunchedEffect(Unit) { state.refreshTodayCounts() }
                        HomeScreen(
                            snapshot, health, create, openRun, onHealth = { nav.navigate(HEALTH) },
                            onOpenDelivery = { nav.navigate("run/${it.macroId}/${it.runId}") },
                        )
                    }
                }
                composable(Tab.Macros.route) {
                    if (snapshot.loading) Loading()
                    else MacrosScreen(
                        snapshot = snapshot,
                        onCreate = { create(MacroTemplate.Blank) },
                        onEdit = { nav.navigate("editor/$it") },
                        onEnabled = { id, enabled ->
                            val usesSms = snapshot.macros.firstOrNull { it.document.metadata.id == id }?.document?.let(SmsPermissions::usesSms) == true
                            if (enabled && SmsRisk.needsAsking(context, usesSms)) confirmSmsEnable = id else state.setEnabled(id, enabled)
                        },
                        onHistory = { nav.navigate("history/$it") },
                        onEditBroken = { nav.navigate("editor/$it") },
                        market = marketLinks,
                    )
                }
                composable(Tab.Market.route) {
                    val browse by state.marketBrowse.state.collectAsState()
                    MarketScreen(
                        configured = state.market.configured,
                        state = browse,
                        onEnter = state.marketBrowse::ensureLoaded,
                        onSearch = state.marketBrowse::search,
                        onMore = state.marketBrowse::more,
                        onRefresh = state.marketBrowse::refresh,
                        onOpen = { nav.navigate("market/${it.id}") },
                    )
                }
                composable(MARKET_DETAIL) { entry ->
                    MarketDetailScreen(
                        id = requireNotNull(entry.arguments?.getString("id")),
                        prepare = state.market::prepare,
                        install = state.market::install,
                        onBack = back,
                        onOpenMacro = { localId ->
                            nav.popBackStack()
                            nav.navigate("editor/$localId")
                        },
                    )
                }
                composable(MARKET_MANAGE) { entry ->
                    val id = requireNotNull(entry.arguments?.getString("id"))
                    MarketManageScreen(
                        localId = id,
                        name = snapshot.macros.firstOrNull { it.document.metadata.id == id }?.document?.metadata?.name ?: id,
                        link = marketLinks[id],
                        emailLinked = state.market.account.email != null,
                        myMacros = state.market::myMacros,
                        report = { reason -> state.market.report(id, reason) },
                        onPublish = { nav.navigate("market/publish/$id") },
                        onUpdate = { nav.navigate("market/update/$id") },
                        onBack = back,
                    )
                }
                composable(MARKET_PUBLISH) { entry ->
                    val id = requireNotNull(entry.arguments?.getString("id"))
                    MarketPublishScreen(
                        localId = id,
                        prepare = { state.market.preparePublish(id) },
                        publish = state.market::publish,
                        onCopy = {
                            val source = snapshot.macros.firstOrNull { it.document.metadata.id == id }
                            if (source != null) scope.launch {
                                val name = resources.getString(R.string.macro_duplicate_name, source.document.metadata.name)
                                // The copy is the user's own macro (off, no link); it remembers the original for `forked_from`.
                                state.duplicate(id, newMacroId(), name)?.let {
                                    nav.popBackStack()
                                    nav.navigate("market/publish/${it.document.metadata.id}")
                                }
                            }
                        },
                        onBack = back,
                    )
                }
                composable(MARKET_UPDATE) { entry ->
                    val id = requireNotNull(entry.arguments?.getString("id"))
                    MarketUpdateScreen(
                        localId = id,
                        prepare = { state.market.prepareUpdate(id) },
                        apply = state.market::applyUpdate,
                        onBack = back,
                    )
                }
                composable(ACCOUNT) {
                    AccountScreen(
                        configured = state.market.configured,
                        readEmail = { state.market.account.email },
                        requestCode = state.market::requestEmailCode,
                        confirmCode = state.market::confirmEmailCode,
                        deleteAccount = state.market::deleteAccount,
                        onBack = back,
                    )
                }
                composable(Tab.Settings.route) {
                    SettingsScreen(
                        onOpenDeveloper = { nav.navigate(DEVELOPER) },
                        onOpenAccount = { nav.navigate(ACCOUNT) },
                        failureAlerts = failureAlerts,
                        onFailureAlerts = state::setFailureAlertsEnabled,
                    )
                }
                composable(DEVELOPER) {
                    DeveloperSettingsScreen(intentEnabled, state::setIntentTriggersEnabled, back)
                }
                composable(HEALTH) {
                    LaunchedEffect(Unit) { state.refreshHealth() }
                    HealthScreen(health, back) { item ->
                        when (item.action) {
                            HealthAction.RESTART_SERVICE -> state.restartService()
                            HealthAction.OPEN_BATTERY_SETTINGS ->
                                openSettings(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            HealthAction.OPEN_EXACT_ALARM_SETTINGS -> if (Build.VERSION.SDK_INT >= 31) {
                                openSettings(
                                    context,
                                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:${context.packageName}".toUri()),
                                )
                            }
                            HealthAction.REQUEST_NOTIFICATIONS -> {
                                val asked = context.getSharedPreferences("run_ui", Context.MODE_PRIVATE)
                                    .getBoolean("asked_notifications", false)
                                if (Build.VERSION.SDK_INT >= 33 && !asked) {
                                    askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    openSettings(
                                        context,
                                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                                    )
                                }
                            }
                            HealthAction.REQUEST_SMS_PERMISSION -> {
                                val permission = if (item.id == HealthItemId.SMS_RECEIVE_PERMISSION) SmsPermissions.RECEIVE else SmsPermissions.SEND
                                val asked = context.getSharedPreferences("run_ui", Context.MODE_PRIVATE).getBoolean("asked_sms", false)
                                // After the first answer Android may no longer show its prompt: the app's settings page is where it can be allowed.
                                if (!asked) askSms.launch(arrayOf(permission))
                                else openSettings(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
                            }
                            HealthAction.OPEN_DEVELOPER_SETTINGS -> nav.navigate(DEVELOPER)
                            HealthAction.OPEN_RUNS -> item.target?.let { nav.navigate("history/$it") }
                            HealthAction.OPEN_EDITOR -> item.target?.let { nav.navigate("editor/$it") }
                            HealthAction.OPEN_OVERLAY_SETTINGS ->
                                openSettings(
                                    context,
                                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${context.packageName}".toUri()),
                                )
                            HealthAction.OPEN_POLICY_SETTINGS ->
                                openSettings(context, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                            HealthAction.OPEN_NOTIFICATION_ACCESS_SETTINGS ->
                                openSettings(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                            null -> Unit
                        }
                    }
                }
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
                        val savedId = snapshot.savedEditorIds[entry.id] ?: entry.savedStateHandle.get<String>("savedId")
                        LaunchedEffect(savedId) {
                            if (savedId != null) entry.savedStateHandle["savedId"] = savedId
                        }
                        val template = entry.arguments?.getString("template")?.let(MacroTemplate::valueOf)
                        val initial = snapshot.macros.firstOrNull { it.document.metadata.id == (savedId ?: id) }
                        // A file that cannot run opens in the code tab with its raw text so it can be fixed.
                        val broken = if (initial == null) snapshot.broken.firstOrNull { it.id == id } else null
                        val templateYaml = remember(entry) { template?.yaml(context, id) }
                        val initialYaml = initial?.yaml ?: broken?.yaml ?: templateYaml
                        if (initialYaml == null) {
                            MissingFile(back)
                        } else {
                            MacroEditorScreen(
                                initialYaml = initialYaml,
                                initialId = initial?.document?.metadata?.id ?: broken?.id,
                                startOnCode = broken != null,
                                onBack = back,
                                onSave = { yaml, previousId -> state.save(entry.id, yaml, previousId) },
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
                                knownMacros = snapshot.macros.map { MacroRef(it.document.metadata.id, it.document.metadata.name) },
                                onMarket = { nav.navigate("market/manage/$it") },
                                marketNote = marketLinks[savedId ?: id]?.takeIf { !it.removed }?.let { marketLinkLine(resources, it) },
                            )
                        }
                    }
                }
                composable(HISTORY) { entry ->
                    val id = requireNotNull(entry.arguments?.getString("id"))
                    val name = snapshot.macros.firstOrNull { it.document.metadata.id == id }?.document?.metadata?.name
                        ?: snapshot.broken.firstOrNull { it.id == id }?.id
                    if (snapshot.loading) Loading()
                    else if (name == null) MissingFile(back)
                    else {
                        val newestId = snapshot.records.firstOrNull { it.macroId == id }?.id
                        var offset by remember(id, newestId) { mutableIntStateOf(0) }
                        var records by remember(id, newestId) { mutableStateOf<List<RunSummary>?>(null) }
                        var nextOffset by remember(id, newestId) { mutableStateOf<Int?>(null) }
                        LaunchedEffect(id, newestId, offset) {
                            val page = state.history(id, offset, HISTORY_PAGE_SIZE)
                            records = records.orEmpty() + page.records
                            nextOffset = page.nextOffset
                        }
                        if (records == null) Loading()
                        else RunHistoryScreen(
                            name = name,
                            records = records.orEmpty(),
                            canLoadMore = nextOffset != null,
                            onLoadMore = {
                                nextOffset?.let { offset = it }
                                nextOffset = null
                            },
                            onBack = back,
                            onOpen = openRun,
                        )
                    }
                }
                composable(RUN) { entry ->
                    val id = requireNotNull(entry.arguments?.getString("id"))
                    val macroId = requireNotNull(entry.arguments?.getString("macroId"))
                    val loaded by produceState<Pair<Boolean, StoredRun?>>(false to null, macroId, id) {
                        value = true to state.loadRun(macroId, id)
                    }
                    val stored = loaded.second
                    if (snapshot.loading || !loaded.first) Loading()
                    else if (stored == null) MissingFile(back)
                    else {
                        val record = stored.record
                        val macro = snapshot.macros.firstOrNull { it.document.metadata.id == macroId }
                        val deliveries by produceState<List<DeliveryView>>(emptyList(), macroId, id, outboxChanges) {
                            value = state.deliveries(macroId, id)
                        }
                        LaunchedEffect(record.id) { state.markReviewed(record) }
                        val unknownSmsText = stringResource(R.string.fail_sms_unknown)
                        var confirmRerun by remember(record.id) { mutableStateOf<RunRecord?>(null) }
                        confirmRerun?.let { previous ->
                            AlertDialog(
                                onDismissRequest = { confirmRerun = null },
                                title = { Text(stringResource(R.string.sms_rerun_title)) },
                                text = { Text(stringResource(R.string.sms_rerun_body)) },
                                confirmButton = {
                                    TextButton(onClick = {
                                        confirmRerun = null
                                        if (macro != null) state.requestRun(macro, previous.dryRun, TriggerEvent(previous.triggerType))
                                    }) { Text(stringResource(R.string.sms_rerun_confirm)) }
                                },
                                dismissButton = { TextButton(onClick = { confirmRerun = null }) { Text(stringResource(R.string.editor_cancel)) } },
                            )
                        }
                        RunDetailScreen(
                            stored = stored,
                            macro = macro,
                            onBack = back,
                            onRerun = { previous ->
                                // A message that may already have gone out is not sent again without asking (a dry run sends nothing).
                                if (!previous.dryRun && previous.mayHaveSentText(unknownSmsText)) confirmRerun = previous
                                else if (macro != null) state.requestRun(macro, previous.dryRun, TriggerEvent(previous.triggerType))
                            },
                            canRerun = macro != null && record.triggerType == "manual",
                            deliveries = deliveries,
                        )
                    }
                }
            }
        }
    }
}

/** The system screens the status check sends the user to. A device without one gets nothing, not a crash. */
private fun openSettings(context: Context, intent: Intent) {
    try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        // Some devices do not ship the screen.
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
