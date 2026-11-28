package app.dalkak.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.market.BrowseState
import app.dalkak.market.MarketListing
import app.dalkak.ui.components.EmptyState
import app.dalkak.ui.components.ScreenTitle
import app.dalkak.ui.icons.DalkakIcons

/** 마켓 탭: 연결할 수 없을 때의 빈 상태, 또는 검색창과 50개씩 이어지는 목록. docs/DESIGN.md 6.7절. */
@Composable
fun MarketScreen(
    configured: Boolean,
    state: BrowseState,
    onEnter: () -> Unit,
    onSearch: (String) -> Unit,
    onMore: () -> Unit,
    onRefresh: () -> Unit,
    onOpen: (MarketListing) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!configured) {
        Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            ScreenTitle(stringResource(R.string.tab_market))
            EmptyState(
                icon = DalkakIcons.Store,
                title = stringResource(R.string.market_not_connected_title),
                body = stringResource(R.string.market_not_connected_body),
            )
        }
        return
    }
    LaunchedEffect(Unit) { onEnter() }
    var query by rememberSaveable { mutableStateOf(state.search) }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
    ) {
        item { ScreenTitle(stringResource(R.string.tab_market)) }
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it.take(100) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.market_search_label)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch(query) }),
            )
        }
        items(state.items, key = { it.id }) { listing -> ListingCard(listing) { onOpen(listing) } }
        item {
            when {
                state.loading -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                state.error != null -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(marketErrorText(state.error)), color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = onRefresh, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.market_retry)) }
                }
                state.loaded && state.items.isEmpty() -> EmptyState(
                    icon = DalkakIcons.Store,
                    title = stringResource(R.string.market_empty_title),
                    body = stringResource(R.string.market_empty_body),
                )
                !state.endReached && state.items.isNotEmpty() -> Button(
                    onClick = onMore, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.market_more)) }
            }
        }
    }
}

@Composable
private fun ListingCard(listing: MarketListing, onClick: () -> Unit) {
    val resources = LocalResources.current
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp).padding(16.dp, 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(listing.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (listing.summary.isNotBlank()) {
                Text(listing.summary, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            // The risk here is the server's word for the card; the install screen shows what this device derives.
            val parts = buildList {
                add("v${listing.version}")
                add(resources.getString(R.string.market_users, listing.retainedInstalls))
                listing.risk?.let { add(resources.getString(R.string.market_risk_short, resources.getString(riskText(it)))) }
            }
            Text(
                parts.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
