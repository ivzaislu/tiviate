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
import androidx.compose.ui.focus.focusGroup
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import app.tiviate.data.LibraryRepository
import app.tiviate.data.catalog.VodCatalogCursor
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.catalog.VodCatalogPage
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.vportal.VPortalRemoteSession
import app.tiviate.data.vportal.VPortalSelection
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.LocalNavigator
import app.tiviate.ui.Screen
import app.tiviate.ui.components.ActionButton
import app.tiviate.ui.components.FocusRoom
import app.tiviate.ui.components.roomForFocus
import app.tiviate.ui.t
import app.tiviate.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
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
    val session = remember(playlist.id, playlist.url, playlist.xtreamPass) {
        runCatching { graph.library.openRemoteCatalogue(playlist) }.getOrNull()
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
    var selectedBusy by remember(session) { mutableStateOf(false) }
    var selectionError by remember(session, search) { mutableStateOf<String?>(null) }
    val select: (VodCatalogEntry.Title) -> Unit = { entry ->
        if (!selectedBusy) {
            selectedBusy = true
            selectionError = null
            scope.launch {
                try {
                    when (val result = graph.playlists.selectRemoteVPortal(session, entry)) {
                        is VPortalSelection.Movie -> nav.push(Screen.MovieDetails(playlist.id, result.row.streamId))
                        is VPortalSelection.Series -> nav.push(Screen.SeriesDetails(playlist.id, result.row.seriesId))
                        null -> selectionError = "Synchronization busy. Try again."
                        VPortalSelection.Unresolved.CATEGORY_REQUIRED -> selectionError = "Open this title in its category or the local library."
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
        selectionError?.let { Text(it, style = TextStyle(color = Tokens.Danger, fontSize = Tokens.CaptionSize)) }
        if (hidden == null) {
            Text(t("Loading…"))
        } else if (search.isNotBlank()) {
            // Search responses have no proven category membership. Do not bypass hidden groups.
            if (hidden.isNotEmpty()) {
                Text("Remote search is unavailable with hidden groups. Use the local library.",
                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.BodySize))
            } else {
                androidx.compose.runtime.key(session, search, kind) {
                    RemotePosterRow(session, t("Search"), null, kind, hidden, select, query = search)
                }
            }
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

/** Only one response is displayed at a time; users can advance or return without accumulating pages. */
@Composable
private fun RemotePosterRow(
    session: VPortalRemoteSession,
    name: String,
    initial: VodCatalogCursor?,
    kind: VodCatalogKind,
    hidden: Set<String>,
    select: (VodCatalogEntry.Title) -> Unit,
    count: Long? = null,
    query: String? = null,
) {
    var cursor by remember(session, initial, query) { mutableStateOf(initial) }
    var previous by remember(session, initial, query) { mutableStateOf<List<VodCatalogCursor?>>(emptyList()) }
    var page by remember(session, initial, query) { mutableStateOf<VodCatalogPage?>(null) }
    var loading by remember(session, initial, query) { mutableStateOf(true) }
    var failed by remember(session, initial, query) { mutableStateOf(false) }
    var repeated by remember(session, initial, query) { mutableStateOf(false) }
    var lastForwardPage by remember(session, initial, query) { mutableStateOf<Set<String>?>(null) }
    var retry by remember(session, initial, query) { mutableIntStateOf(0) }
    val rowState = rememberLazyListState()
    LaunchedEffect(session, cursor, query, retry) {
        loading = true
        failed = false
        repeated = false
        try {
            if (query != null && cursor == null) delay(350)
            val result = cursor?.let { session.page(it) } ?: session.search(requireNotNull(query))
            val next = result.next
            val identities = result.entries.mapNotNull { entry ->
                when (entry) {
                    is VodCatalogEntry.Category -> "category:" + entry.key
                    is VodCatalogEntry.Title -> entry.membershipId?.let { "title:" + it }
                        ?: entry.aliases.takeIf { it.isNotEmpty() }?.sorted()?.joinToString(":")
                }
            }.toSet()
            repeated = next != null && (next.route == cursor?.route || previous.any { it?.route == next.route } ||
                (identities.isNotEmpty() && identities == lastForwardPage))
            lastForwardPage = null
            page = result
            rowState.scrollToItem(0)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true; page = null }
        finally { loading = false }
    }
    val current = page
    val titles = current?.entries?.filterIsInstance<VodCatalogEntry.Title>().orEmpty()
        .filter { it.kind == kind && it.categoryPath.orEmpty() !in hidden }
    val folders = current?.entries?.filterIsInstance<VodCatalogEntry.Category>().orEmpty()
        .filter { it.cursor.categoryPath.orEmpty() !in hidden }
    val total = current?.reportedCount ?: count.takeIf { cursor?.categoryKey == initial?.categoryKey }
    val heading = cursor?.categoryPath ?: name
    Column(Modifier.fillMaxWidth().focusGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(heading + (total?.let { " · $it entries" } ?: ""), style = TextStyle(color = Tokens.Text,
            fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold))
        if (loading) Text(t("Loading…"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        if (failed) ActionButton(t("Try again"), { retry++ }, tag = "remote_page_retry")
        if (!loading && !failed && titles.isEmpty() && folders.isEmpty()) {
            Text("No matching titles on this page.", style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        }
        LazyRow(state = rowState, modifier = Modifier.roomForFocus().testTag("remote_poster_row"),
            contentPadding = FocusRoom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            itemsIndexed(folders) { _, folder ->
                ActionButton(folder.title, {
                    if (!loading && previous.size < 64) { lastForwardPage = null; previous = previous + listOf(cursor); cursor = folder.cursor }
                })
            }
            itemsIndexed(titles) { i, title ->
                PosterCard(title.title, title.poster, "remote_title_$i", width = 100.dp) {
                    if (!loading && !failed) select(title)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (previous.isNotEmpty()) ActionButton("Previous page", {
                if (!loading) { lastForwardPage = null; cursor = previous.last(); previous = previous.dropLast(1) }
            })
            if (current?.next != null && !repeated && previous.size < 64) ActionButton("Next page", {
                if (!loading && !failed) {
                    lastForwardPage = current.entries.mapNotNull { entry ->
                        when (entry) {
                            is VodCatalogEntry.Category -> "category:" + entry.key
                            is VodCatalogEntry.Title -> entry.membershipId?.let { "title:" + it }
                                ?: entry.aliases.takeIf { it.isNotEmpty() }?.sorted()?.joinToString(":")
                        }
                    }.toSet()
                    previous = previous + listOf(cursor); cursor = current.next
                }
            })
        }
        if (repeated || (current != null && current.next == null && !current.endKnown) || previous.size >= 64)
            Text("Further results are not confirmed.", style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
    }
}
