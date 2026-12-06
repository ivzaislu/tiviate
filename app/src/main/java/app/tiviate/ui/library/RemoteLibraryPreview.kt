package app.tiviate.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.Text
import app.tiviate.data.LibraryRepository
import app.tiviate.data.catalog.VodCatalogCursor
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.catalog.VodCatalogPage
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.catalog.RemoteVodSession
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.catalog.RemoteVodSelection
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.LocalNavigator
import app.tiviate.ui.Screen
import app.tiviate.ui.components.ActionButton
import app.tiviate.ui.components.FocusRoom
import app.tiviate.ui.components.roomForFocus
import app.tiviate.ui.t
import app.tiviate.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Explicit opt-in preview. The normal library (including personal rows) remains available. */
@Composable
internal fun RemoteLibraryPreview(
    playlist: PlaylistEntity,
    series: Boolean,
    search: String,
    modifier: Modifier = Modifier,
) {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    var nativeSeries by remember(playlist.id, series) { mutableStateOf(series) }
    val session: RemoteVodSession? = remember(playlist.id, playlist.url, playlist.xtreamPass, playlist.xtreamUser, playlist.userAgent, nativeSeries) {
        runCatching {
            if (playlist.type == PlaylistType.STALKER) graph.library.openStalkerCatalogue(playlist, nativeSeries)
            else graph.library.openRemoteCatalogue(playlist)
        }.getOrNull()
    }
    if (session == null) {
        Text(t("The provider's list could not be loaded"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.BodySize))
        return
    }
    val marks by remember(playlist.id) {
        graph.db.vod().marks(playlist.id, LibraryRepository.HIDDEN_GROUP)
    }.collectAsStateWithLifecycle(null)
    val prefix = if (series) "scat:" else "mcat:"
    val hidden = marks?.filter { it.itemKey.startsWith(prefix) }?.map { it.itemKey.removePrefix(prefix) }?.toSet()
    val kind = if (series) VodCatalogKind.SERIES else VodCatalogKind.MOVIE
    var debouncedSearch by remember(session) { mutableStateOf("") }
    LaunchedEffect(session, search) {
        debouncedSearch = ""
        if (search.isNotBlank()) { kotlinx.coroutines.delay(350); debouncedSearch = search }
    }
    var selectedBusy by remember(session) { mutableStateOf(false) }
    var selectionError by remember(session, search) { mutableStateOf<String?>(null) }
    val select: (VodCatalogEntry.Title) -> Unit = { entry ->
        if (!selectedBusy) {
            selectedBusy = true
            selectionError = null
            scope.launch {
                try {
                    when (val result = graph.playlists.selectRemoteVod(session, entry)) {
                        is RemoteVodSelection.Movie -> nav.push(Screen.MovieDetails(playlist.id, result.row.streamId))
                        is RemoteVodSelection.Series -> nav.push(Screen.SeriesDetails(playlist.id, result.row.seriesId))
                        null -> selectionError = "Synchronization busy. Try again."
                        RemoteVodSelection.Unresolved.CATEGORY_REQUIRED -> selectionError = "Open this title in its category or the local library."
                        else -> selectionError = "Title identity could not be matched safely. Use the local library."
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { selectionError = "Title could not be opened. Try again." }
                finally { selectedBusy = false }
            }
        }
    }
    var root by remember(session) { mutableStateOf<VodCatalogPage?>(null) }
    var rootFailed by remember(session) { mutableStateOf(false) }
    var retry by remember(session) { mutableIntStateOf(0) }
    var counts by remember(session) { mutableStateOf<Map<String, Long?>>(emptyMap()) }
    LaunchedEffect(session, retry, search.isBlank()) {
        if (search.isNotBlank()) return@LaunchedEffect
        rootFailed = false
        try {
            counts = graph.playlists.vportalCategorySnapshot(playlist.id)?.categories
                ?.associate { it.key to it.reportedCount }.orEmpty()
            if (retry > 0) session.clearCache()
            root = session.root()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { rootFailed = true }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (playlist.type == PlaylistType.STALKER && series) {
            ActionButton(if (nativeSeries) "Series · switch to legacy VOD" else "Legacy VOD · switch to series",
                { nativeSeries = !nativeSeries }, tag = "remote_stalker_series_type")
        }
        selectionError?.let { Text(it, style = TextStyle(color = Tokens.Danger, fontSize = Tokens.CaptionSize)) }
        if (hidden == null) {
            Text(t("Loading…"))
        } else if (search.isNotBlank()) {
            // Search responses have no proven category membership. Do not bypass hidden groups.
            if (hidden.isNotEmpty()) {
                Text("Remote search is unavailable with hidden groups. Use the local library.",
                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.BodySize))
            } else if (debouncedSearch == search) {
                androidx.compose.runtime.key(session, debouncedSearch, kind) {
                    RemotePosterRow(session, t("Search"), null, kind, hidden, select, query = debouncedSearch)
                }
            } else Text(t("Loading…"))
        } else {
            if (rootFailed) ActionButton(t("Try again"), { retry++ }, tag = "remote_root_retry")
            if (root == null && !rootFailed) Text(t("Loading…"))
            val current = root
            if (current != null) {
                val categories = current.entries.filterIsInstance<VodCatalogEntry.Category>()
                    .filter { it.title !in hidden }
                if (!current.endKnown || current.next != null) {
                    Text("Partial root catalogue. Use the local library for other categories.",
                        style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
                }
                LazyColumn(Modifier.fillMaxSize().testTag("remote_library_rows"),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    contentPadding = PaddingValues(bottom = 24.dp)) {
                    itemsIndexed(categories, key = { index, category -> "${category.key}:$index" }) { _, category ->
                        val total = counts[category.key] ?: category.advertisedCount
                        RemotePosterRow(session, category.title, category.cursor, kind, hidden, select, count = total)
                    }
                    val direct = current.entries.filterIsInstance<VodCatalogEntry.Title>()
                        .filter { it.kind == kind && it.categoryPath.orEmpty() !in hidden }
                    if (direct.isNotEmpty()) item(key = "root_titles") {
                        LazyRow(Modifier.roomForFocus(), contentPadding = FocusRoom,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            itemsIndexed(direct) { i, entry ->
                                PosterCard(entry.title, entry.poster, "remote_root_title_$i", width = 100.dp) { select(entry) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Append/prepend on poster access; stable item keys preserve the focused card across appends. */
@Composable
private fun RemotePosterRow(
    session: RemoteVodSession,
    name: String,
    initial: VodCatalogCursor?,
    kind: VodCatalogKind,
    hidden: Set<String>,
    select: (VodCatalogEntry.Title) -> Unit,
    count: Long? = null,
    query: String? = null,
) {
    var start by remember(session, initial, query) { mutableStateOf(initial) }
    var folderStack by remember(session, initial, query) { mutableStateOf<List<VodCatalogCursor?>>(emptyList()) }
    var generation by remember(session, initial, query) { mutableIntStateOf(0) }
    val rowKey = initial?.categoryKey ?: "search"
    val reportedCount = remember(session, start, query, generation) {
        kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
    }
    val serverCount by reportedCount.collectAsStateWithLifecycle()
    val initialCursor = start
    val pages = remember(session, initialCursor, query, kind, hidden, generation) {
        androidx.paging.Pager(
            androidx.paging.PagingConfig(pageSize = 50, initialLoadSize = 50, prefetchDistance = 8,
                enablePlaceholders = false, maxSize = 300)
        ) {
            app.tiviate.data.catalog.RemoteVodPagingSource(session, initialCursor, query, kind, hidden, reportedCount)
        }.flow
    }.collectAsLazyPagingItems()
    val rowState = androidx.compose.runtime.key(start, generation, query) { rememberLazyListState() }
    val total = serverCount ?: count.takeIf { start?.categoryKey == initial?.categoryKey }
    val heading = start?.categoryPath ?: name
    Column(Modifier.fillMaxWidth().focusGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(heading + (total?.let { " · $it entries" } ?: ""), style = TextStyle(color = Tokens.Text,
            fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold))
        if (folderStack.isNotEmpty()) ActionButton("Back to category", {
            start = folderStack.last()
            folderStack = folderStack.dropLast(1)
            generation++
        }, tag = "remote_parent_$rowKey")
        if (pages.loadState.refresh is androidx.paging.LoadState.Loading)
            Text(t("Loading…"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        if (pages.loadState.refresh is androidx.paging.LoadState.NotLoading && pages.itemCount == 0)
            Text("No matching titles.", style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        LazyRow(state = rowState, modifier = Modifier.roomForFocus().testTag("remote_poster_row_$rowKey"),
            contentPadding = FocusRoom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(pages.itemCount, key = pages.itemKey { it.key }) { i ->
                val item = pages[i] ?: return@items
                when (val entry = item.entry) {
                    is VodCatalogEntry.Category -> ActionButton(entry.title, {
                        if (folderStack.size < 16) {
                            folderStack = folderStack + listOf(start)
                            start = entry.cursor
                            generation++
                        }
                    })
                    is VodCatalogEntry.Title -> PosterCard(entry.title, entry.poster, "remote_title_${rowKey}_$i", width = 100.dp) {
                        select(entry)
                    }
                    null -> {
                        if (item.resume != null) ActionButton("Continue browsing", {
                            start = item.resume
                            generation++
                        }, tag = "remote_continue_$rowKey")
                        else Text("Further results are not confirmed.", style = TextStyle(color = Tokens.TextSecondary,
                            fontSize = Tokens.CaptionSize))
                    }
                }
            }
        }
        val state = pages.loadState
        if (state.append is androidx.paging.LoadState.Loading || state.prepend is androidx.paging.LoadState.Loading)
            Text(t("Loading…"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        if (state.refresh is androidx.paging.LoadState.Error || state.append is androidx.paging.LoadState.Error ||
            state.prepend is androidx.paging.LoadState.Error) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(t("Try again"), { pages.retry() }, tag = "remote_page_retry_$rowKey")
                ActionButton("Refresh row", { generation++ }, tag = "remote_row_refresh_$rowKey")
            }
        }
    }
}
