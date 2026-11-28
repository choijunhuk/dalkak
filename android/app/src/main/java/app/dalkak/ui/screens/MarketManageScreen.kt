package app.dalkak.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.market.MarketLink
import app.dalkak.market.MarketPublisher
import app.dalkak.market.MyMacro
import app.dalkak.market.ServerStatus
import kotlinx.coroutines.launch

private sealed interface Mine {
    data object Loading : Mine
    class Failed(val code: String) : Mine
    class Loaded(val macro: MyMacro?) : Mine
}

/**
 * 매크로의 마켓 화면: 올리기, 올린 매크로의 공개 상태, 마켓에서 설치한 매크로의 업데이트와 신고.
 * 올리기와 신고는 이메일을 연결한 계정만 할 수 있다(서버도 막는다).
 */
@Composable
fun MarketManageScreen(
    localId: String,
    name: String,
    link: MarketLink?,
    emailLinked: Boolean,
    myMacros: suspend () -> List<MyMacro>,
    report: suspend (String) -> Unit,
    onPublish: () -> Unit,
    onUpdate: () -> Unit,
    onBack: () -> Unit,
) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    var showReport by remember { mutableStateOf(false) }
    var reported by remember { mutableStateOf(false) }
    val mine by produceState<Mine>(Mine.Loading, localId, emailLinked) {
        value = if (!emailLinked) Mine.Loaded(null) else {
            var found: MyMacro? = null
            val failure = marketFailure { found = myMacros().firstOrNull { it.slug == localId } }
            if (failure == null) Mine.Loaded(found) else Mine.Failed(failure)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.editor_back)) }
        Text(name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        if (link != null && !link.removed) {
            Text(stringResource(R.string.market_manage_installed, link.slug, link.version), color = MaterialTheme.colorScheme.onSurfaceVariant)
            marketLinkLine(resources, link).takeIf { link.updateAvailable || link.updateRequired || link.blocked || link.withdrawn }
                ?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (link.canUpdate) {
                Button(onClick = onUpdate, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.market_update_button, link.publishedVersion ?: link.version))
                }
            } else {
                OutlinedButton(onClick = onUpdate, enabled = !link.denied, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.market_update_check_button))
                }
            }
            OutlinedButton(onClick = { showReport = true }, enabled = emailLinked && !reported, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.market_report_button))
            }
            if (!emailLinked) Text(stringResource(R.string.market_report_need_email), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (reported) Text(stringResource(R.string.market_report_done), color = MaterialTheme.colorScheme.primary)
        }
        Section(R.string.market_manage_mine_title) {
            when (val state = mine) {
                Mine.Loading -> Text("…")
                is Mine.Failed -> Text(stringResource(marketErrorText(state.code)), color = MaterialTheme.colorScheme.error)
                is Mine.Loaded -> MineLines(state.macro, emailLinked)
            }
        }
        Button(onClick = onPublish, enabled = emailLinked, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.market_publish_button))
        }
        if (!emailLinked) Text(stringResource(R.string.market_publish_need_email), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (showReport && link != null) {
        ReportDialog(
            send = { reason -> report(reason) },
            onDone = { sent ->
                showReport = false
                if (sent) reported = true
            },
        )
    }
}

@Composable
private fun MineLines(macro: MyMacro?, emailLinked: Boolean) {
    if (macro == null) {
        Text(stringResource(R.string.market_mine_none))
        return
    }
    val published = macro.publishedVersion ?: ""
    Text(
        when (macro.status) {
            ServerStatus.PUBLISHED -> stringResource(R.string.market_mine_published, published)
            ServerStatus.PENDING_REVIEW -> stringResource(R.string.market_mine_pending, macro.pendingVersion ?: "")
            ServerStatus.HIDDEN -> stringResource(R.string.market_mine_hidden)
            ServerStatus.BLOCKED -> macro.blockReason?.let { stringResource(R.string.market_mine_blocked_reason, it) } ?: stringResource(R.string.market_mine_blocked)
            ServerStatus.WITHDRAWN -> stringResource(R.string.market_mine_withdrawn)
            else -> macro.status
        },
        style = MaterialTheme.typography.titleSmall,
    )
    // A public macro with a newer version waiting for review.
    if (macro.status != ServerStatus.PENDING_REVIEW && macro.pendingVersion != null) {
        Text(stringResource(R.string.market_mine_also_pending, macro.pendingVersion!!), style = MaterialTheme.typography.bodyMedium)
    }
    if (!emailLinked) Text(stringResource(R.string.market_publish_need_email), style = MaterialTheme.typography.bodySmall)
}

private val REASONS = listOf(R.string.market_report_reason_unsafe, R.string.market_report_reason_differs, R.string.market_report_reason_spam, R.string.market_report_reason_other)

@Composable
private fun ReportDialog(send: suspend (String) -> Unit, onDone: (Boolean) -> Unit) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    var choice by remember { mutableStateOf(0) }
    var detail by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDone(false) },
        title = { Text(stringResource(R.string.market_report_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                REASONS.forEachIndexed { index, label ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = choice == index, role = Role.RadioButton, onClick = { choice = index }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = choice == index, onClick = null)
                        Text(stringResource(label), modifier = Modifier.padding(start = 12.dp))
                    }
                }
                OutlinedTextField(
                    value = detail, onValueChange = { detail = it.take(MarketPublisher.MAX_REASON) }, label = { Text(stringResource(R.string.market_report_detail_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(stringResource(marketErrorText(it)), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    error = null
                    // The picked reason leads; the free text follows. The whole is cut at the server's limit.
                    val reason = (resources.getString(REASONS[choice]) + if (detail.isBlank()) "" else ": " + detail.trim()).take(MarketPublisher.MAX_REASON)
                    scope.launch {
                        error = marketFailure { send(reason) }
                        busy = false
                        if (error == null) onDone(true)
                    }
                },
            ) { Text(stringResource(R.string.market_report_send)) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { onDone(false) }) { Text(stringResource(R.string.editor_cancel)) } },
    )
}
