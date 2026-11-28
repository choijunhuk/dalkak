package app.dalkak.market

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BrowseState(
    val search: String = "",
    val items: List<MarketListing> = emptyList(),
    val loading: Boolean = false,
    /** A fixed code ([MarketException.code]) of the last failed load, null when it worked. */
    val error: String? = null,
    val endReached: Boolean = false,
    val loaded: Boolean = false,
    val nextOffset: Int = 0,
)

/** The market list: 50 at a time, newest page appended, one search at a time. Lives with the ViewModel so coming back from a macro keeps the list. */
class MarketBrowseModel(private val load: suspend (search: String, offset: Int) -> List<MarketListing>, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(BrowseState())
    val state: StateFlow<BrowseState> = mutable
    private var job: Job? = null

    fun ensureLoaded() {
        val current = mutable.value
        if (!current.loaded && !current.loading) start(current.search, reset = true)
    }

    fun search(text: String) = start(text, reset = true)

    fun refresh() = start(mutable.value.search, reset = true)

    fun more() {
        val current = mutable.value
        if (!current.loading && !current.endReached && current.error == null) start(current.search, reset = false)
    }

    private fun start(search: String, reset: Boolean) {
        job?.cancel()
        val offset = if (reset) 0 else mutable.value.nextOffset
        mutable.update {
            it.copy(
                search = search, loading = true, error = null,
                items = if (reset) emptyList() else it.items, endReached = if (reset) false else it.endReached,
            )
        }
        job = scope.launch {
            try {
                val page = load(search, offset)
                mutable.update {
                    it.copy(
                        items = if (reset) page else it.items + page, loading = false, loaded = true,
                        endReached = page.size < MarketQueries.PAGE_SIZE, nextOffset = offset + MarketQueries.PAGE_SIZE,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: MarketException) {
                mutable.update { it.copy(loading = false, error = failure.code) }
            } catch (_: Exception) {
                mutable.update { it.copy(loading = false, error = MarketException.UNKNOWN) }
            }
        }
    }
}
