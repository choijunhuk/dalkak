package app.dalkak.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.ui.components.EmptyState
import app.dalkak.ui.components.Role
import app.dalkak.ui.components.RoleLine
import app.dalkak.ui.components.ScreenTitle
import app.dalkak.ui.icons.DalkakIcons

private class Suggestion(@param:StringRes val title: Int, @param:StringRes val whenText: Int, @param:StringRes val doText: Int)

private val suggestions = listOf(
    Suggestion(R.string.suggest_deposit_title, R.string.suggest_deposit_when, R.string.suggest_deposit_do),
    Suggestion(R.string.suggest_charge_title, R.string.suggest_charge_when, R.string.suggest_charge_do),
    Suggestion(R.string.suggest_evening_title, R.string.suggest_evening_when, R.string.suggest_evening_do),
)

/** 매크로 0개일 때의 시작 화면 (docs/DESIGN.md 6.1). */
@Composable
fun HomeScreen(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 0.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenTitle(stringResource(R.string.app_name))
        EmptyState(
            icon = DalkakIcons.Bolt,
            title = stringResource(R.string.empty_macros_title),
            body = stringResource(R.string.empty_macros_body),
            actionLabel = stringResource(R.string.create_first_macro),
            onAction = {}, // 편집기 연결은 다음 작업
        )
        Text(
            text = stringResource(R.string.home_suggestions),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = 4.dp, top = 8.dp).semantics { heading() },
        )
        suggestions.forEach { SuggestionCard(it) }
    }
}

@Composable
private fun SuggestionCard(s: Suggestion) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(s.title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            RoleLine(Role.When, stringResource(s.whenText))
            RoleLine(Role.Do, stringResource(s.doText))
            TextButton(
                onClick = {}, // 매크로 만들기 연결은 다음 작업
                modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.try_it)) }
        }
    }
}
