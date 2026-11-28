package app.dalkak.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.engine.market.MarketDomains
import app.dalkak.engine.market.MarketFacts
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.registry.Kind
import app.dalkak.market.InstallCheck
import app.dalkak.market.InstallOutcome
import app.dalkak.market.InstallPlan
import app.dalkak.market.MarketException
import app.dalkak.market.MarketListing
import app.dalkak.market.PreparedInstall
import app.dalkak.ui.components.Role
import app.dalkak.ui.components.RoleLine
import app.dalkak.ui.components.describeMacroPart
import app.dalkak.ui.components.describeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private sealed interface DetailState {
    data object Loading : DetailState
    data object Gone : DetailState
    class Failed(val code: String) : DetailState
    class Loaded(val prepared: PreparedInstall) : DetailState
}

/**
 * 마켓 매크로 상세와 설치 확인 (docs/DESIGN.md 6.7절). 보여 주는 권한·위험도·주소는 서버가 아니라 이 기기가 도출한 값이다.
 * 검증에 실패하면 설치하지 않고 신고를 권한다.
 */
@Composable
fun MarketDetailScreen(
    id: String,
    prepare: suspend (String) -> PreparedInstall?,
    install: suspend (MarketListing, InstallPlan) -> InstallOutcome,
    onBack: () -> Unit,
    onOpenMacro: (String) -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    val state by produceState<DetailState>(DetailState.Loading, id, attempt) {
        value = DetailState.Loading
        value = try {
            prepare(id)?.let { DetailState.Loaded(it) } ?: DetailState.Gone
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: MarketException) {
            DetailState.Failed(failure.code)
        } catch (_: Exception) {
            DetailState.Failed(MarketException.UNKNOWN)
        }
    }
    Column(Modifier.fillMaxSize()) {
        TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp)) { Text(stringResource(R.string.editor_back)) }
        when (val current = state) {
            DetailState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            DetailState.Gone -> Message(stringResource(R.string.market_error_gone))
            is DetailState.Failed -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(marketErrorText(current.code)), color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { attempt++ }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.market_retry)) }
            }
            is DetailState.Loaded -> Loaded(current.prepared, install, onOpenMacro, onDone = onBack)
        }
    }
}

@Composable
private fun Message(text: String) {
    Text(text, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun Loaded(
    prepared: PreparedInstall,
    install: suspend (MarketListing, InstallPlan) -> InstallOutcome,
    onOpenMacro: (String) -> Unit,
    onDone: () -> Unit,
) {
    val listing = prepared.listing
    val scope = rememberCoroutineScope()
    var installing by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<InstallOutcome?>(null) }
    var showCode by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(listing.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        Text(
            stringResource(R.string.market_detail_meta, listing.slug, listing.version, listing.retainedInstalls),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (listing.summary.isNotBlank()) Text(listing.summary, style = MaterialTheme.typography.bodyLarge)
        when (val check = prepared.check) {
            is InstallCheck.Refused -> Refusal(check)
            is InstallCheck.Ready -> {
                Confirmation(check.plan)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { showCode = true }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.market_show_code))
                    }
                    Button(
                        onClick = {
                            installing = true
                            scope.launch {
                                outcome = try {
                                    install(listing, check.plan)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: MarketException) {
                                    InstallOutcome.Failed(failure.code)
                                } catch (_: Exception) {
                                    InstallOutcome.Failed(MarketException.UNKNOWN)
                                }
                                installing = false
                            }
                        },
                        enabled = !installing && outcome == null,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) { Text(stringResource(if (installing) R.string.market_installing else R.string.market_install)) }
                }
                if (showCode) CodeDialog(check.plan.yaml) { showCode = false }
            }
        }
    }
    when (val done = outcome) {
        is InstallOutcome.Done -> AlertDialog(
            onDismissRequest = onDone,
            title = { Text(stringResource(R.string.market_installed_title, done.name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.market_installed_body))
                    if (done.secretNames.isNotEmpty()) Text(stringResource(R.string.market_installed_secrets, done.secretNames.joinToString(", ")))
                    if (!done.registered) Text(stringResource(R.string.market_installed_pending))
                }
            },
            confirmButton = { TextButton(onClick = { onOpenMacro(done.localId) }) { Text(stringResource(R.string.market_open_macro)) } },
            dismissButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.market_close)) } },
        )
        is InstallOutcome.Failed -> AlertDialog(
            onDismissRequest = { outcome = null },
            text = { Text(stringResource(marketErrorText(done.code))) },
            confirmButton = { TextButton(onClick = { outcome = null }) { Text(stringResource(R.string.market_close)) } },
        )
        null -> Unit
    }
}

@Composable
private fun Refusal(check: InstallCheck.Refused) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.market_refused_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(refusalText(check.reason)), style = MaterialTheme.typography.bodyMedium)
            // An old app is not the macro's fault: only a mismatch asks the user to report.
            if (check.reason != app.dalkak.market.RefusalReason.APP_TOO_OLD && check.reason != app.dalkak.market.RefusalReason.NEEDS_FULL_BUILD) {
                Text(stringResource(R.string.market_refused_report), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** 이 기기가 도출한 값: 하는 일(언제·조건·실행), 권한과 위험도, 외부로 보내는 주소, 설치 뒤 입력할 것. */
@Composable
private fun Confirmation(plan: InstallPlan) {
    FactsSections(plan.document, plan.facts, plan.secretNames)
    Text(stringResource(R.string.market_installs_off), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** The sections of what a macro does, as this device read it. The install, upload and update screens all show these. */
@Composable
internal fun FactsSections(document: MacroDoc, facts: MarketFacts, secretNames: List<String>) {
    val context = LocalContext.current
    val resources = LocalResources.current
    Section(R.string.market_section_does) {
        document.triggers.forEach { RoleLine(Role.When, describeMacroPart(Kind.TRIGGER, it.typeId, it.parameters)) }
        document.conditions.forEach { RoleLine(Role.If, describeMacroPart(Kind.CONDITION, it.typeId, it.parameters)) }
        document.steps.forEach { RoleLine(Role.Do, describeStep(context, it)) }
    }
    Section(R.string.market_section_permissions) {
        Text(stringResource(R.string.market_risk_line, stringResource(riskText(facts.risk.name.lowercase()))), style = MaterialTheme.typography.titleSmall)
        if (facts.permissions.isEmpty()) Text(stringResource(R.string.market_no_permissions))
        facts.permissions.forEach { Text("· " + permissionText(resources, it)) }
    }
    Section(R.string.market_section_sends) {
        if (facts.domains.isEmpty() && !facts.hasDynamicUrls) Text(stringResource(R.string.market_sends_nothing))
        facts.domains.forEach { domain ->
            Text("· $domain", fontFamily = FontFamily.Monospace)
            if (MarketDomains.isPrivate(domain)) {
                Text(stringResource(R.string.market_private_warning), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (facts.hasDynamicUrls) {
            Text("· " + stringResource(R.string.market_dynamic_address), color = MaterialTheme.colorScheme.error)
            Text(stringResource(R.string.market_dynamic_address_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (secretNames.isNotEmpty()) {
        Section(R.string.market_section_inputs) {
            Text(secretNames.joinToString(" · "))
            Text(stringResource(R.string.market_inputs_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun Section(title: Int, content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            content()
        }
    }
}

@Composable
private fun CodeDialog(yaml: String, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.market_show_code)) },
        text = {
            Box(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                SelectionContainer {
                    Text(yaml, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, overflow = TextOverflow.Clip)
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.market_close)) } },
    )
}
