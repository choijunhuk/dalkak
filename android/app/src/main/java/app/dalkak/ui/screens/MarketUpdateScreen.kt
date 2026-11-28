package app.dalkak.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.market.FactsDiff
import app.dalkak.market.SecretRoutes
import app.dalkak.market.UpdateOutcome
import app.dalkak.market.UpdatePlan
import app.dalkak.market.UpdatePrep
import kotlinx.coroutines.launch

private sealed interface UpdateState {
    data object Loading : UpdateState
    class Failed(val code: String) : UpdateState
    class Loaded(val prep: UpdatePrep) : UpdateState
}

/**
 * 업데이트. 새 버전의 변경 내용과, 이 기기가 읽은 권한·위험도·주소의 차이(늘어난 것은 강조)를 보여 준다.
 * 검사는 설치와 같은 길이고 하나라도 걸리면 적용하지 않는다. 사용자가 누르면 적용한다.
 */
@Composable
fun MarketUpdateScreen(
    localId: String,
    prepare: suspend () -> UpdatePrep,
    apply: suspend (UpdatePlan) -> UpdateOutcome,
    onBack: () -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    val state by produceState<UpdateState>(UpdateState.Loading, localId, attempt) {
        value = UpdateState.Loading
        var prep: UpdatePrep? = null
        val failure = marketFailure { prep = prepare() }
        value = if (failure != null) UpdateState.Failed(failure) else UpdateState.Loaded(prep!!)
    }
    Column(Modifier.fillMaxSize()) {
        TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp)) { Text(stringResource(R.string.editor_back)) }
        when (val current = state) {
            UpdateState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Text(stringResource(R.string.market_update_checking), modifier = Modifier.padding(top = 12.dp))
                }
            }
            is UpdateState.Failed -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(marketErrorText(current.code)), color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { attempt++ }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.market_retry)) }
            }
            is UpdateState.Loaded -> when (val prep = current.prep) {
                UpdatePrep.NoUpdate -> Text(stringResource(R.string.market_update_none), modifier = Modifier.padding(16.dp))
                UpdatePrep.CurrentUnreadable -> Text(stringResource(R.string.market_update_unreadable), modifier = Modifier.padding(16.dp))
                is UpdatePrep.Refused -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.market_refused_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(refusalText(prep.reason)))
                    if (prep.reason != app.dalkak.market.RefusalReason.APP_TOO_OLD && prep.reason != app.dalkak.market.RefusalReason.NEEDS_FULL_BUILD) {
                        Text(stringResource(R.string.market_refused_report))
                    }
                }
                is UpdatePrep.Ready -> Ready(prep.plan, apply, onBack)
            }
        }
    }
}

@Composable
private fun Ready(plan: UpdatePlan, apply: suspend (UpdatePlan) -> UpdateOutcome, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<UpdateOutcome?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.market_update_title, plan.name), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        Text(stringResource(R.string.market_update_versions, plan.fromVersion, plan.toVersion), style = MaterialTheme.typography.titleSmall)
        Section(R.string.market_update_changelog) {
            Text(plan.changelog.ifBlank { stringResource(R.string.market_update_changelog_empty) })
        }
        Section(R.string.market_update_diff_title) { DiffLines(plan.diff) }
        if (plan.editedLocally) Warning(stringResource(R.string.market_update_edited))
        if (plan.savedOff) Warning(stringResource(R.string.market_update_saved_off))
        if (plan.secretsKept.isNotEmpty()) Text(stringResource(R.string.market_update_secrets_kept, plan.secretsKept.joinToString(", ")))
        // Where each kept secret goes, one line each: the user sees the value does not move to a place it did not go before.
        plan.keptRoutes.forEach { (name, routes) ->
            if (routes.isNotEmpty()) {
                Text(
                    stringResource(R.string.market_update_secret_route, name, routes.map { routeText(it) }.joinToString(", ")),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (plan.secretsToFill.isNotEmpty()) Text(stringResource(R.string.market_update_secrets_new, plan.secretsToFill.joinToString(", ")), color = MaterialTheme.colorScheme.tertiary)
        Text(stringResource(R.string.market_update_keeps), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(
            onClick = {
                busy = true
                scope.launch {
                    outcome = try {
                        apply(plan)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: app.dalkak.market.MarketException) {
                        UpdateOutcome.Failed(failure.code)
                    } catch (_: Exception) {
                        UpdateOutcome.Failed(app.dalkak.market.MarketException.UNKNOWN)
                    }
                    busy = false
                }
            },
            enabled = !busy && outcome !is UpdateOutcome.Done,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(stringResource(if (busy) R.string.market_update_applying else R.string.market_update_apply)) }
    }
    when (val done = outcome) {
        is UpdateOutcome.Done -> AlertDialog(
            onDismissRequest = onBack,
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.market_update_done, plan.toVersion))
                    if (!done.registered) Text(stringResource(R.string.market_update_done_pending))
                    if (done.savedOff) Text(stringResource(R.string.market_update_saved_off))
                    if (done.secretsToFill.isNotEmpty()) Text(stringResource(R.string.market_update_secrets_new, done.secretsToFill.joinToString(", ")))
                }
            },
            confirmButton = { TextButton(onClick = onBack) { Text(stringResource(R.string.market_close)) } },
        )
        is UpdateOutcome.Failed -> AlertDialog(
            onDismissRequest = { outcome = null },
            text = { Text(stringResource(marketErrorText(done.code))) },
            confirmButton = { TextButton(onClick = { outcome = null }) { Text(stringResource(R.string.market_close)) } },
        )
        null -> Unit
    }
}

/** What grew is in the error colour and says so; what shrank is plain. */
@Composable
private fun DiffLines(diff: FactsDiff) {
    val resources = LocalResources.current
    val grew = MaterialTheme.colorScheme.error
    var any = false
    if (diff.riskIncreased) {
        any = true
        Text(stringResource(R.string.market_update_risk_up, riskWord(diff.riskBefore.name), riskWord(diff.riskAfter.name)), color = grew, style = MaterialTheme.typography.titleSmall)
    } else if (diff.riskAfter != diff.riskBefore) {
        any = true
        Text(stringResource(R.string.market_update_risk_down, riskWord(diff.riskBefore.name), riskWord(diff.riskAfter.name)))
    }
    diff.addedPermissions.forEach { any = true; Text(stringResource(R.string.market_update_perm_added, permissionText(resources, it)), color = grew) }
    diff.removedPermissions.forEach { any = true; Text(stringResource(R.string.market_update_perm_removed, permissionText(resources, it))) }
    diff.addedDomains.forEach { any = true; Text(stringResource(R.string.market_update_domain_added, it), color = grew) }
    diff.removedDomains.forEach { any = true; Text(stringResource(R.string.market_update_domain_removed, it)) }
    diff.addedTypeIds.forEach { any = true; Text(stringResource(R.string.market_update_type_added, it), color = grew) }
    diff.removedTypeIds.forEach { any = true; Text(stringResource(R.string.market_update_type_removed, it)) }
    if (diff.dynamicIncreased) {
        any = true
        Text(stringResource(R.string.market_update_dynamic_up, diff.dynamicBefore, diff.dynamicAfter), color = grew)
    } else if (diff.dynamicAfter != diff.dynamicBefore) {
        any = true
        Text(stringResource(R.string.market_update_dynamic_down, diff.dynamicBefore, diff.dynamicAfter))
    }
    if (!any) Text(stringResource(R.string.market_update_diff_none))
    if (diff.increased) Text(stringResource(R.string.market_update_diff_grew), color = grew, style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun routeText(route: String): String = when (route) {
    SecretRoutes.DYNAMIC -> stringResource(R.string.market_route_dynamic)
    SecretRoutes.ANYWHERE -> stringResource(R.string.market_route_anywhere)
    else -> route
}

@Composable
private fun riskWord(name: String): String = stringResource(riskText(name.lowercase()))

@Composable
private fun Warning(text: String) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(text, modifier = Modifier.padding(16.dp)) }
}
