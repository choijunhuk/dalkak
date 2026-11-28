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
import androidx.compose.material3.OutlinedTextField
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
import app.dalkak.market.ForkNote
import app.dalkak.market.MarketException
import app.dalkak.market.MarketPublisher
import app.dalkak.market.PublishDraft
import app.dalkak.market.PublishPrep
import app.dalkak.market.PublishProblem
import app.dalkak.market.PublishResult
import app.dalkak.market.ServerIssue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private sealed interface PrepState {
    data object Loading : PrepState
    data object Missing : PrepState
    class Failed(val code: String) : PrepState
    class Loaded(val prep: PublishPrep) : PrepState
}

/** What a failed upload says: a fixed code and, for `CHECK_FAILED`, the server's issues. */
private class PublishFailure(val code: String, val issues: List<ServerIssue>)

/**
 * 올리기. 순서: 이 기기가 검사하고(막히면 서버를 부르지 않는다), 기기가 도출한 하는 일·권한·위험도·주소를 보여 주고,
 * 사용자가 제목·요약·변경 내용을 적어 올린다. 서버도 같은 검사를 다시 하며, 걸리면 기기 결과와 함께 보여 준다.
 */
@Composable
fun MarketPublishScreen(
    localId: String,
    prepare: suspend () -> PublishPrep?,
    publish: suspend (PublishDraft, String, String, String) -> PublishResult,
    /** Makes the copy under a new id and opens its upload screen. */
    onCopy: () -> Unit,
    onBack: () -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    val state by produceState<PrepState>(PrepState.Loading, localId, attempt) {
        value = PrepState.Loading
        var prep: PublishPrep? = null
        val failure = marketFailure { prep = prepare() }
        value = when {
            failure != null -> PrepState.Failed(failure)
            prep == null -> PrepState.Missing
            else -> PrepState.Loaded(prep!!)
        }
    }
    Column(Modifier.fillMaxSize()) {
        TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp)) { Text(stringResource(R.string.editor_back)) }
        when (val current = state) {
            PrepState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Text(stringResource(R.string.market_publish_checking), modifier = Modifier.padding(top = 12.dp))
                }
            }
            PrepState.Missing -> Text(stringResource(R.string.storage_item_missing), modifier = Modifier.padding(16.dp))
            is PrepState.Failed -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(marketErrorText(current.code)), color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { attempt++ }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.market_retry)) }
            }
            is PrepState.Loaded -> when (val prep = current.prep) {
                is PublishPrep.Refused -> Refused(prep)
                is PublishPrep.Linked -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.market_publish_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                    Text(stringResource(if (prep.copyAllowed) R.string.market_publish_linked else R.string.market_publish_linked_denied))
                    Button(onClick = onCopy, enabled = prep.copyAllowed, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.market_publish_copy))
                    }
                }
                is PublishPrep.Ready -> Ready(prep.draft, publish, onBack)
            }
        }
    }
}

@Composable
private fun Refused(prep: PublishPrep.Refused) {
    val resources = LocalResources.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.market_publish_refused_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (prep.issues.isEmpty()) Text(stringResource(R.string.market_publish_refused_invalid))
                prep.issues.forEach { Text("· " + issueText(resources, it.code.name, it.path, it.detail)) }
            }
        }
        Text(stringResource(R.string.market_publish_refused_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Ready(draft: PublishDraft, publish: suspend (PublishDraft, String, String, String) -> PublishResult, onBack: () -> Unit) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf(draft.name) }
    var summary by remember { mutableStateOf("") }
    var changelog by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<PublishFailure?>(null) }
    var result by remember { mutableStateOf<PublishResult?>(null) }
    val problem = draft.problem
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.market_publish_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        Text(stringResource(R.string.market_publish_version_line, draft.version), style = MaterialTheme.typography.titleSmall)
        when (problem) {
            PublishProblem.VERSION_NOT_INCREASED -> Problem(stringResource(R.string.market_publish_version_low, draft.serverVersion ?: ""))
            PublishProblem.MACRO_BLOCKED -> Problem(stringResource(R.string.market_publish_blocked))
            PublishProblem.MACRO_WITHDRAWN -> Problem(stringResource(R.string.market_publish_withdrawn))
            PublishProblem.ORIGIN_DENIED -> Problem(stringResource(R.string.market_publish_origin_denied))
            null -> Unit
        }
        Text(stringResource(R.string.market_publish_facts_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FactsSections(draft.document, draft.facts, draft.document.variables.filter { it.secret }.map { it.name })
        if (draft.removedSecretValues.isNotEmpty()) {
            Text(stringResource(R.string.market_publish_secret_removed, draft.removedSecretValues.joinToString(", ")))
        }
        draft.warnings.forEach {
            Text(stringResource(R.string.market_publish_warn_random, it), color = MaterialTheme.colorScheme.tertiary)
        }
        Text(stringResource(R.string.market_publish_limit_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (draft.needsReview) Text(stringResource(R.string.market_publish_review_note), color = MaterialTheme.colorScheme.error)
        if (draft.forkedFrom != null) Text(stringResource(R.string.market_publish_fork_note), style = MaterialTheme.typography.bodySmall)
        if (draft.forkNote == ForkNote.UNKNOWN) Text(stringResource(R.string.market_publish_fork_unknown), style = MaterialTheme.typography.bodySmall)

        OutlinedTextField(
            value = title, onValueChange = { title = it.take(MarketPublisher.MAX_TITLE) }, singleLine = true, enabled = !busy,
            label = { Text(stringResource(R.string.market_publish_title_label)) }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = summary, onValueChange = { summary = it.take(MarketPublisher.MAX_SUMMARY) }, enabled = !busy,
            label = { Text(stringResource(R.string.market_publish_summary_label)) }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = changelog, onValueChange = { changelog = it.take(MarketPublisher.MAX_CHANGELOG) }, enabled = !busy,
            label = { Text(stringResource(R.string.market_publish_changelog_label)) }, modifier = Modifier.fillMaxWidth(),
        )
        failure?.let { shown ->
            Text(stringResource(publishErrorText(shown.code)), color = MaterialTheme.colorScheme.error)
            if (shown.issues.isNotEmpty()) {
                Text(stringResource(R.string.market_publish_server_issues), style = MaterialTheme.typography.titleSmall)
                // The device passed (it is the screen above); the server's findings are listed next to that.
                Text(stringResource(R.string.market_publish_device_ok), style = MaterialTheme.typography.bodySmall)
                shown.issues.forEach { Text("· " + issueText(resources, it.code, it.path)) }
            }
        }
        Button(
            onClick = {
                busy = true
                failure = null
                scope.launch {
                    try {
                        result = publish(draft, title, summary, changelog)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: MarketException) {
                        failure = PublishFailure(error.code, error.issues)
                    } catch (_: Exception) {
                        failure = PublishFailure(MarketException.UNKNOWN, emptyList())
                    }
                    busy = false
                }
            },
            enabled = !busy && problem == null && result == null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(stringResource(if (busy) R.string.market_publish_going else R.string.market_publish_go)) }
    }
    result?.let { done ->
        AlertDialog(
            onDismissRequest = onBack,
            // What the server answered decides the words: a version of risk `high` waits for review.
            text = {
                Text(
                    if (done.review == "pending" || !done.published) stringResource(R.string.market_publish_done_review, title.trim().ifEmpty { draft.name }, done.version)
                    else stringResource(R.string.market_publish_done_public, title.trim().ifEmpty { draft.name }, done.version),
                )
            },
            confirmButton = { TextButton(onClick = onBack) { Text(stringResource(R.string.market_close)) } },
        )
    }
}

@Composable
private fun Problem(text: String) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(text, modifier = Modifier.padding(16.dp)) }
}
