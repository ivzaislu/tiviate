package app.tiviate.ui.library

import app.tiviate.ui.components.roomForFocus
import app.tiviate.ui.components.FocusRoom
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.runtime.key
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.paging.cachedIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.Text
import app.tiviate.core.xtream.XtreamDetails
import app.tiviate.data.AppSettings
import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.SeriesEntity
import app.tiviate.data.db.VodSort
import app.tiviate.ui.FormFactor
import app.tiviate.ui.LocalFormFactor
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.LocalNavigator
import app.tiviate.ui.Screen
import app.tiviate.ui.components.FocusSurface
import app.tiviate.ui.components.RemoteImage
import app.tiviate.ui.components.TvTextField
import app.tiviate.ui.phone.PhoneBottomBar
import app.tiviate.ui.phone.PhoneTab
import app.tiviate.ui.player.clock
import app.tiviate.ui.player.focusSoon
import app.tiviate.ui.t
import app.tiviate.ui.tf
import app.tiviate.ui.theme.Tokens
import kotlinx.coroutines.delay

/**
 * "Show all" of a row: every film or series of a group (or all of them, or the most recently added films), as a
 * poster grid with group chips; on the TV, what the highlighted title is about beside it.
 */
@Composable
fun LibraryAllScreen(series: Boolean, category: String?, all: Boolean, newestFirst: Boolean = false, playlistId: Long? = null) {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val phone = LocalFormFactor.current == FormFactor.PHONE
    val settings by graph.settings.screenSettings.collectAsStateWithLifecycle(AppSettings())
    val sources by graph.playlists.playlists.collectAsStateWithLifecycle(emptyList())
    val preferred = if (series) settings.seriesPlaylistId else settings.moviesPlaylistId
    val pid = playlistId ?: app.tiviate.data.LibrarySources.select(sources, series, preferred, settings.activePlaylistId)?.id ?: return
    var chosen by rememberSaveable { mutableStateOf(category) }
    var everything by rememberSaveable { mutableStateOf(all) }
    var sort by rememberSaveable { mutableStateOf(if (newestFirst) VodSort.NEWEST else VodSort.PROVIDER) }
    var genre by rememberSaveable { mutableStateOf<String?>(null) }
    val remoteData = rememberOnlineLibrary(pid, series)
    val localCategories by remember(pid, series) { if (series) graph.db.vod().seriesCategories(pid) else graph.db.vod().movieCategories(pid) }
        .collectAsStateWithLifecycle(emptyList())
    val categories = libraryCategories(localCategories, remoteData)
    // Series genres, most common first ("Drama, Crime" counts for both).
    val genreValues by remember(pid, series) { if (series) graph.db.vod().seriesGenreValues(pid) else kotlinx.coroutines.flow.flowOf(emptyList()) }
        .collectAsStateWithLifecycle(emptyList())
    val localGenres = remember(genreValues) {
        genreValues.flatMap { it.split(',', '/', '|') }.map { it.trim() }.filter { it.isNotEmpty() }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(20).map { it.key }
    }
    val genres = if (remoteData == null) localGenres else if (everything) remoteData.genreRoutes.keys.toList() else emptyList()
    LaunchedEffect(remoteData != null, everything, genres) {
        if (remoteData != null && genre != null && genre !in genres) genre = null
    }
    val sortNames = listOf(t("As listed"), t("Newest"), t("A–Z"), t("Rating"))
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusSoon(first) }
    Column(Modifier.fillMaxSize().testTag("library_all_screen")) {
        Column(Modifier.weight(1f).padding(horizontal = Tokens.SafeMargin).padding(top = Tokens.SafeMargin), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                if (everything) (if (series) t("Series") else t("Movies")) else chosen ?: t("Other"),
                style = TextStyle(color = Tokens.Text, fontSize = Tokens.TitleSize, fontWeight = FontWeight.SemiBold),
            )
            LazyRow(Modifier.roomForFocus(), contentPadding = FocusRoom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "sort") { Chip(tf("Sort: %s", sortNames[sort]), sort != VodSort.PROVIDER, "library_sort") { sort = (sort + 1) % sortNames.size } }
                item(key = "all") {
                    Chip(t("All"), everything && sort != VodSort.NEWEST, "library_cat_all", Modifier.focusRequester(first)) {
                        everything = true; chosen = null; if (sort == VodSort.NEWEST) sort = VodSort.PROVIDER
                    }
                }
                item(key = "manage") { Chip(t("Manage groups"), false, "library_manage_groups") { nav.push(Screen.ManageLibraryGroups(pid, series)) } }
                if (!series) item(key = "recent") { Chip(t("Recently added"), everything && sort == VodSort.NEWEST, "library_cat_recent") { everything = true; chosen = null; sort = VodSort.NEWEST } }
                items(categories, key = { "c:" + it.name }) { c ->
                    Chip((c.name ?: t("Other")) + if (c.count >= 0) "  ${c.count}" else "", !everything && chosen == c.name, "library_cat_${c.name}") { everything = false; chosen = c.name }
                }
            }
            if (series && genres.isNotEmpty()) {
                LazyRow(Modifier.roomForFocus(), contentPadding = FocusRoom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item(key = "any") { Chip(t("Every genre"), genre == null, "library_genre_any") { genre = null } }
                    items(genres, key = { "g:$it" }) { g -> Chip(g, genre == g, "library_genre_$g") { genre = if (genre == g) null else g } }
                }
            }
            LibraryGrid(pid, series, everything, chosen, search = "", sort = sort, genre = genre, modifier = Modifier.weight(1f), remoteData = remoteData)
        }
        if (phone) PhoneBottomBar(if (series) PhoneTab.SERIES else PhoneTab.LIBRARY)
    }
}

/** Posters of films or series (a group, all, a search), paged; on the TV with the highlighted title's details beside them. */
@Composable
internal fun LibraryGrid(
    pid: Long, series: Boolean, all: Boolean, category: String?, search: String, sort: Int, genre: String? = null, modifier: Modifier = Modifier,
    remoteData: OnlineLibraryData? = null,
    focus: FocusRequester? = null,
    onLeft: (() -> Unit)? = null,
) {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val tv = LocalFormFactor.current == FormFactor.TV
    val phone = LocalFormFactor.current == FormFactor.PHONE
    val entry = nav.currentEntry
    val playlists by graph.playlists.playlists.collectAsStateWithLifecycle(emptyList())
    val source = playlists.firstOrNull { it.id == pid }
    val mode by remember(pid) { graph.playlists.portalOnDemand(pid) }.collectAsStateWithLifecycle(null)
    val waiting = mode == null || (mode == true && remoteData?.ready != true)
    // A hidden group cannot safely be enforced against unscoped remote search results.
    val useRemote = remoteData != null && (search.isBlank() || remoteData.hidden.isEmpty())
    val viewKey = listOf(pid, series, all, category, search, sort, genre)
    // Connection fields invalidate the RAM-only pager, never saveable state.
    val sourceKey = listOf(source?.type, source?.url, source?.xtreamUser, source?.xtreamPass,
        source?.userAgent, source?.enabled, source?.loadMovies, source?.loadSeries, mode)
    var debouncedSearch by rememberSaveable(search) { mutableStateOf(if (search.isBlank()) search else "") }
    LaunchedEffect(search) { if (debouncedSearch != search) { delay(350); debouncedSearch = search } }
    val feed = rememberOnlineFeed(remoteData.takeIf { useRemote && debouncedSearch == search }, all, category, debouncedSearch, sort, genre)
    var retryGeneration by rememberSaveable { mutableStateOf(0) }
    val remoteKey = listOf(viewKey, sourceKey, remoteData?.hidden, retryGeneration)
    val retained = if (feed != null && source != null && !waiting) remember(entry, remoteKey) {
        entry.retain("remote-grid", remoteKey) { scope -> OnlinePagesMemory(feed, scope) }
    } else null
    val online = rememberOnlinePages(retained?.initialFeed, series, remoteData?.hidden.orEmpty(), retained)
    val remotePages = online?.pages
    val openOnline = rememberOpenOnlineTitle()
    val local = !waiting && !useRemote && source != null
    val movies = if (local && !series) remember(entry, viewKey, sourceKey) {
        entry.retain("local-movies", listOf(viewKey, sourceKey)) { scope ->
            Pager(PagingConfig(pageSize = 60, maxSize = 300)) { graph.db.vod().movies(pid, all, category, search, sort) }.flow.cachedIn(scope)
        }
    }.collectAsLazyPagingItems() else null
    val shows = if (local && series) remember(entry, viewKey, sourceKey) {
        entry.retain("local-series", listOf(viewKey, sourceKey)) { scope ->
            Pager(PagingConfig(pageSize = 60, maxSize = 300)) { graph.db.vod().series(pid, all, category, search, sort, genre) }.flow.cachedIn(scope)
        }
    }.collectAsLazyPagingItems() else null
    val gridState = key(pid, series, all, category, search, sort, genre) { rememberLazyGridState() }
    var selectedKey by key(pid, series, all, category, search, sort, genre) { rememberSaveable { mutableStateOf<String?>(null) } }
    var restoring by remember(viewKey) { mutableStateOf(selectedKey != null) }
    val selectedFocus = remember { FocusRequester() }
    var focusedIndex by remember(viewKey) { mutableStateOf(-1) }
    val targetIndex = when {
        selectedKey == null -> -1
        useRemote -> remotePages?.itemSnapshotList?.let { snapshot ->
            snapshot.items.indexOfFirst { it.key == selectedKey }.takeIf { it >= 0 }?.plus(snapshot.placeholdersBefore)
        } ?: -1
        series -> shows?.itemSnapshotList?.let { snapshot ->
            snapshot.items.indexOfFirst { "s${it.seriesId}" == selectedKey }.takeIf { it >= 0 }?.plus(snapshot.placeholdersBefore)
        } ?: -1
        else -> movies?.itemSnapshotList?.let { snapshot ->
            snapshot.items.indexOfFirst { "m${it.streamId}" == selectedKey }.takeIf { it >= 0 }?.plus(snapshot.placeholdersBefore)
        } ?: -1
    }
    LaunchedEffect(restoring, targetIndex) {
        if (restoring && targetIndex >= 0) {
            androidx.compose.runtime.withFrameNanos { }
            if (gridState.layoutInfo.visibleItemsInfo.none { it.index == targetIndex })
                gridState.scrollToItem(targetIndex)
        }
    }
    val newEpisodes by remember(pid) { graph.db.vod().seriesWithNewEpisodes(pid) }.collectAsStateWithLifecycle(emptyList())
    // The highlighted poster (a film or a series) and the films' details, fetched once each.
    var highlighted by remember(pid, series, all, category, search, useRemote) { mutableStateOf<Any?>(null) }
    val filmDetails = remember(pid) { mutableStateMapOf<Long, XtreamDetails>() }
    val highlightedFilm = (highlighted as? MovieEntity)?.streamId
    LaunchedEffect(highlightedFilm) {
        val id = highlightedFilm ?: return@LaunchedEffect
        if (!tv || id in filmDetails) return@LaunchedEffect
        delay(300) // only the title the viewer stops on, not each one passed
        val playlist = graph.playlists.get(pid) ?: return@LaunchedEffect
        filmDetails[id] = graph.library.movieDetails(playlist, id)
    }
    fun focusOn(item: Any?, index: Int) = { focused: Boolean ->
        if (focused) { highlighted = item; focusedIndex = index }
        else if (highlighted == item) highlighted = null
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val count = if (useRemote) remotePages?.itemCount ?: 0 else if (series) shows?.itemCount ?: 0 else movies?.itemCount ?: 0
        if (useRemote && remoteData?.failed == true) app.tiviate.ui.components.ActionButton(t("Try again"), {
            retryGeneration++
            remoteData.retry()
        })
        if (online?.canBack == true) app.tiviate.ui.components.ActionButton(t("Back"), online.back)
        val genreSupported = genre == null || (all && remoteData?.genreRoutes?.containsKey(genre) == true)
        if (useRemote && (remoteData?.supportsSort(sort, all, category) == false || !genreSupported || (genre != null && sort != VodSort.PROVIDER))) {
            Text("This sort or genre filter is not verified for this online source. Results may remain in provider order.",
                style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        }
        if (useRemote && remotePages != null && (remotePages.loadState.refresh is androidx.paging.LoadState.Error ||
            remotePages.loadState.append is androidx.paging.LoadState.Error || remotePages.loadState.prepend is androidx.paging.LoadState.Error)) {
            app.tiviate.ui.components.ActionButton(t("Try again"), { remotePages.retry() })
        }
        if (count == 0) {
            val loading = waiting || (useRemote && (remoteData?.loading == true || debouncedSearch != search ||
                remotePages?.loadState?.refresh is androidx.paging.LoadState.Loading)) ||
                movies?.loadState?.refresh is androidx.paging.LoadState.Loading ||
                shows?.loadState?.refresh is androidx.paging.LoadState.Loading
            val empty = if (loading) t("Loading…") else if (search.isNotEmpty()) t("No titles match this search.") else t("Nothing here yet. Movies and series load after the channels; check again in a minute.")
            Text(empty, style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.BodySize))
        }
        LazyVerticalGrid(
                columns = if (tv) GridCells.Fixed(8) else GridCells.Adaptive(if (phone) 104.dp else 130.dp),
                state = gridState,
                modifier = Modifier.weight(1f).fillMaxWidth()
                    .then(if (focus != null) Modifier.focusRequester(focus).focusGroup() else Modifier)
                    .onPreviewKeyEvent { e ->
                        if (tv && onLeft != null && e.type == KeyEventType.KeyDown &&
                            e.key == Key.DirectionLeft && focusedIndex >= 0 &&
                            gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == focusedIndex }?.column == 0) {
                            onLeft(); true
                        } else false
                    }.testTag("library_grid"),
                contentPadding = FocusRoom,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (useRemote) {
                    if (remotePages != null) items(remotePages.itemCount, key = remotePages.itemKey { it.key },
                        span = { index ->
                            if (remotePages.peek(index)?.entry is app.tiviate.data.catalog.VodCatalogEntry.Title) GridItemSpan(1)
                            else GridItemSpan(maxLineSpan)
                        }) { i ->
                        val item = remotePages[i] ?: return@items
                        when (val entry = item.entry) {
                            is app.tiviate.data.catalog.VodCatalogEntry.Title -> online?.feed?.sessionFor(entry)?.let { session ->
                                val card = OnlineTitle(session, entry)
                                PosterCard(entry.title, entry.poster, "library_item_$i", focusOn(card, i),
                                    modifier = RestorePosterFocus(tv && restoring && selectedKey == item.key, selectedFocus) { restoring = false }) {
                                    selectedKey = item.key
                                    openOnline(card, false)
                                }
                            }
                            is app.tiviate.data.catalog.VodCatalogEntry.Category ->
                                app.tiviate.ui.components.ActionButton(entry.title, { online?.folder?.invoke(entry) })
                            null -> if (item.resume != null) app.tiviate.ui.components.ActionButton(t("Continue browsing"), { online?.resume?.invoke(item.resume) })
                                else Text("Further results are not confirmed.", style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
                        }
                    }
                } else if (series && shows != null) {
                    items(shows.itemCount, key = shows.itemKey { "s${it.seriesId}" }) { i ->
                        val s = shows[i]
                        PosterCard(s?.name.orEmpty(), s?.cover, "library_item_$i", focusOn(s, i), newTag = s?.seriesId?.takeIf { it in newEpisodes }?.let { "library_new_$it" },
                            modifier = RestorePosterFocus(tv && restoring && s != null && selectedKey == "s${s.seriesId}", selectedFocus) { restoring = false }) {
                            s?.let { selectedKey = "s${it.seriesId}"; nav.push(Screen.SeriesDetails(pid, it.seriesId)) }
                        }
                    }
                } else if (movies != null) {
                    items(movies.itemCount, key = movies.itemKey { "m${it.streamId}" }) { i ->
                        val m = movies[i]
                        PosterCard(m?.name.orEmpty(), m?.poster, "library_item_$i", focusOn(m, i),
                            modifier = RestorePosterFocus(tv && restoring && m != null && selectedKey == "m${m.streamId}", selectedFocus) { restoring = false }) {
                            m?.let { selectedKey = "m${it.streamId}"; nav.push(Screen.MovieDetails(pid, it.streamId)) }
                        }
                    }
                }
            }
        if (tv) InfoPanel(highlighted, (highlighted as? MovieEntity)?.let { filmDetails[it.streamId] })
    }
}

/** Restore only after the selected poster has actually been composed. */
@Composable
private fun RestorePosterFocus(active: Boolean, requester: FocusRequester, onRestored: () -> Unit): Modifier {
    if (!active) return Modifier
    LaunchedEffect(requester) {
        focusSoon(requester)
        onRestored()
    }
    return Modifier.focusRequester(requester)
}

@Composable
internal fun SearchField(query: String, onChange: (String) -> Unit) =
    TvTextField("", query, onChange, tag = "library_search", hint = t("Name"), keyboardType = KeyboardType.Text,
        leadingIcon = Icons.Rounded.Search, compact = true)

/** What the highlighted film or series is about (TV): name, year, genre, rating and the description. */
@Composable
private fun InfoPanel(item: Any?, film: XtreamDetails?) {
    Column(Modifier.fillMaxWidth().height(104.dp).testTag("library_info"), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        when (item) {
            is MovieEntity -> TitleInfo(item.name, filmParts(film ?: XtreamDetails()), film?.rating ?: item.rating, film?.plot, 2)
            is SeriesEntity -> TitleInfo(item.name, seriesParts(item), item.rating, item.plot, 2)
            is OnlineTitle -> TitleInfo(item.title.title, listOfNotNull(item.title.metadata["year"], item.title.metadata["genre"]), item.title.metadata["rating"], item.title.plot, 2)
        }
    }
}

/** A title's name, its facts (year, genre, length), its rating and the start of its description. */
@Composable
internal fun TitleInfo(name: String, parts: List<String>, rating: String?, plot: String?, plotLines: Int, big: Boolean = false) {
    Text(
        name, maxLines = 2, overflow = TextOverflow.Ellipsis,
        style = TextStyle(color = Tokens.Text, fontSize = if (big) Tokens.TitleSize * 1.3f else Tokens.HeadingSize, fontWeight = FontWeight.SemiBold),
    )
    MetaLine(parts, rating)
    plot?.let { Text(it, maxLines = plotLines, overflow = TextOverflow.Ellipsis, style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize)) }
}

/** Facts side by side with room between them, and the rating in a small pill (no dots or separators). */
@Composable
internal fun MetaLine(parts: List<String>, rating: String?, badges: List<Pair<String, String>> = emptyList()) {
    val shownRating = rating?.trim()?.takeIf { r -> r.isNotEmpty() && r.toDoubleOrNull()?.let { it > 0 } != false }
    if (parts.isEmpty() && shownRating == null && badges.isEmpty()) return
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        parts.forEach { Text(it, maxLines = 1, style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Medium)) }
        shownRating?.let {
            Text(
                "★ $it", Modifier.background(Tokens.Raised, Tokens.PillShape).padding(horizontal = 10.dp, vertical = 3.dp),
                style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.SemiBold),
            )
        }
        // IMDb / Rotten Tomatoes (with the viewer's keys).
        badges.forEach { (tag, text) ->
            Text(
                text, Modifier.testTag(tag).background(Tokens.Raised, Tokens.PillShape).padding(horizontal = 10.dp, vertical = 3.dp),
                style = TextStyle(color = Tokens.Text, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.SemiBold),
            )
        }
    }
}

internal fun filmParts(d: XtreamDetails) = listOfNotNull(d.year, d.genre, d.durationSec?.let { clock(it * 1000L) })

internal fun seriesParts(s: SeriesEntity) = listOfNotNull(s.year, s.genre)

@Composable
internal fun Chip(label: String, selected: Boolean, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    FocusSurface(
        onClick = onClick, modifier = modifier.testTag(tag), shape = Tokens.PillShape, scale = 1.04f,
        container = if (selected) Tokens.Selected else Tokens.Surface,
    ) {
        Text(label, modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp), maxLines = 1, style = TextStyle(color = if (selected) Tokens.Cyan else Tokens.Text, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Medium))
    }
}

/** A poster with its title under it; [newTag] marks a series with new episodes. [width] fixes its size in a row. */
@Composable
internal fun PosterCard(
    title: String, poster: String?, tag: String, onFocus: (Boolean) -> Unit = {}, newTag: String? = null, width: Dp? = null, rank: Int? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    FocusSurface(
        onClick = onClick, modifier = (if (width != null) modifier.width(width) else modifier).testTag(tag).onFocusChanged { onFocus(it.hasFocus) },
        shape = Tokens.SmallShape, scale = 1.05f,
    ) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).background(Tokens.Raised), contentAlignment = Alignment.Center) {
                Text(title.take(1), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.TitleSize))
                RemoteImage(poster, Modifier.fillMaxSize())
                // Top 10: its place, large, in the corner.
                if (rank != null) {
                    Text(
                        "$rank", Modifier.align(Alignment.BottomStart).padding(6.dp).background(Tokens.Background.copy(alpha = 0.85f), Tokens.SmallShape).padding(horizontal = 10.dp),
                        style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.TitleSize, fontWeight = FontWeight.Bold),
                    )
                }
                // A series with episodes added since the viewer last watched or opened it.
                if (newTag != null) {
                    Text(
                        t("New episodes"),
                        Modifier.align(Alignment.TopStart).padding(6.dp).background(Tokens.Cyan, Tokens.PillShape).padding(horizontal = 8.dp, vertical = 3.dp).testTag(newTag),
                        style = TextStyle(color = Tokens.Background, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.SemiBold),
                    )
                }
            }
            Text(
                title, maxLines = if (width != null) 1 else 2, minLines = if (width != null) 1 else 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(8.dp), style = TextStyle(color = Tokens.Text, fontSize = Tokens.CaptionSize),
            )
        }
    }
}
