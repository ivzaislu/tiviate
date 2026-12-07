package app.tiviate.ui.library

import app.tiviate.ui.components.roomForFocus
import app.tiviate.ui.components.FocusRoom
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.Text
import app.tiviate.core.xtream.XtreamDetails
import app.tiviate.data.AppSettings
import app.tiviate.data.LibraryRepository
import app.tiviate.data.MetaRepository
import app.tiviate.data.Resume
import app.tiviate.core.meta.Kind
import androidx.compose.runtime.produceState
import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.SeriesEntity
import app.tiviate.data.db.VodSort
import app.tiviate.data.db.WatchProgressEntity
import app.tiviate.ui.FormFactor
import app.tiviate.ui.LocalFormFactor
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.LocalNavigator
import app.tiviate.ui.Screen
import app.tiviate.ui.components.ActionButton
import app.tiviate.ui.components.FocusSurface
import app.tiviate.ui.components.ProgressLine
import app.tiviate.ui.components.RemoteImage
import app.tiviate.ui.phone.PhoneBottomBar
import app.tiviate.ui.phone.PhoneTab
import app.tiviate.ui.player.Choice
import app.tiviate.ui.player.ChoiceDialog
import app.tiviate.ui.player.clock
import app.tiviate.ui.player.focusSoon
import app.tiviate.ui.t
import app.tiviate.ui.tf
import app.tiviate.ui.theme.ThemeState
import app.tiviate.ui.theme.Tokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * Movies & Series home: a large picture of one title at the top (it follows the highlighted poster; until then it
 * turns through recent titles), then rows: Continue watching, Recently added, My list, Favorites and one per group.
 * Typing a search shows the matching posters instead.
 */
@Composable
fun LibraryScreen(seriesTab: Boolean = false) {
    val graph = LocalGraph.current
    val settings by graph.settings.screenSettings.collectAsStateWithLifecycle(AppSettings())
    val playlists by graph.playlists.playlists.collectAsStateWithLifecycle(emptyList())
    val sources = app.tiviate.data.LibrarySources.eligible(playlists, seriesTab)
    val preferred = if (seriesTab) settings.seriesPlaylistId else settings.moviesPlaylistId
    val selected = app.tiviate.data.LibrarySources.select(playlists, seriesTab, preferred, settings.activePlaylistId)
    val nav = LocalNavigator.current
    if (selected == null) {
        Column(Modifier.fillMaxSize().padding(Tokens.SafeMargin), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(t(if (seriesTab) "Series" else "Movies"), style = TextStyle(color = Tokens.Text, fontSize = Tokens.TitleSize))
            Text(t("No playlists"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.BodySize))
            ActionButton(t("Settings"), { nav.push(Screen.Settings) })
            ActionButton(t("Back"), { nav.back() })
        }
        return
    }
    val pid = selected.id
    val scope = rememberCoroutineScope()
    androidx.compose.runtime.key(pid, seriesTab) {
    LibraryContent(pid, seriesTab, sources, onSource = { id ->
        scope.launch { graph.settings.update { if (seriesTab) it.copy(seriesPlaylistId = id) else it.copy(moviesPlaylistId = id) } }
    })
    }
}

@Composable
private fun LibraryContent(pid: Long, seriesTab: Boolean, sources: List<app.tiviate.data.db.PlaylistEntity>, onSource: (Long) -> Unit) {
    val graph = LocalGraph.current
    val tv = LocalFormFactor.current == FormFactor.TV
    val phone = !tv && LocalFormFactor.current == FormFactor.PHONE
    var home by rememberSaveable(pid) { mutableStateOf(!tv) }
    val onDemand by remember(pid) { graph.playlists.portalOnDemand(pid) }.collectAsStateWithLifecycle(null)
    val remoteData = rememberOnlineLibrary(pid, seriesTab)
    LaunchedEffect(pid, onDemand) { if (onDemand != null) graph.playlists.loadStalkerLibraryIfEmpty(pid) }
    var query by rememberSaveable { mutableStateOf("") }
    val search = query.trim()
    var heroImage by remember { mutableStateOf<String?>(null) }
    val importing by graph.playlists.libraryImporting.collectAsStateWithLifecycle()
    val busyImport = importing.isNotEmpty()
    val first = remember { FocusRequester() }
    LaunchedEffect(home) { if (search.isBlank()) focusSoon(first) }
    // TV: Left from the rows or the Movies tab opens the groups beside the menu (like Live TV); closing it goes back there.
    var drawer by remember { mutableStateOf(false) }
    var drawerUsed by remember { mutableStateOf(false) }
    var drawerFromTabs by remember { mutableStateOf(false) }
    val rowsFocus = remember { FocusRequester() }
    LaunchedEffect(drawer) { if (!drawer && drawerUsed) focusSoon(if (drawerFromTabs) first else rowsFocus) }
    fun openDrawer(fromTabs: Boolean) { drawer = true; drawerUsed = true; drawerFromTabs = fromTabs }
    // Hold OK on a Continue watching card: its menu; closing it goes back to the rows.
    var holding by remember { mutableStateOf<Resume?>(null) }
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(holding) { if (holding == null && held) focusSoon(rowsFocus) }
    var removing by remember { mutableStateOf<String?>(null) } // the card taken off, until it has gone

    Box(Modifier.fillMaxSize().testTag("library_screen")) {
        // The highlighted title's picture, behind the top of the screen, fading into the background.
        if (home && !phone && search.isEmpty() && !busyImport) {
            Crossfade(heroImage, animationSpec = if (ThemeState.animations) tween(450) else snap(), label = "hero") { image ->
                if (image != null) {
                    Box(Modifier.fillMaxWidth().fillMaxHeight(0.62f)) {
                        RemoteImage(image, Modifier.fillMaxSize().testTag("library_hero_image"))
                        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Tokens.Background, 0.38f to Tokens.Background.copy(alpha = 0.85f), 1f to Tokens.Background.copy(alpha = 0.15f))))
                        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.45f to Tokens.Background.copy(alpha = 0f), 1f to Tokens.Background)))
                    }
                }
            }
        }
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).padding(horizontal = Tokens.SafeMargin).padding(top = Tokens.SafeMargin), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    // Left on the first tab led nowhere (a viewer's email): it opens the groups and the menu too.
                    val leftOpens = if (tv) Modifier.onPreviewKeyEvent { e ->
                        (e.type == KeyEventType.KeyDown && e.key == Key.DirectionLeft).also { if (it) openDrawer(fromTabs = true) }
                    } else Modifier
                    if (tv) {
                        FocusSurface(onClick = { openDrawer(fromTabs = true) }, modifier = Modifier.focusRequester(first).then(leftOpens).testTag("library_section_menu"),
                            container = Color.Transparent, shape = Tokens.SmallShape, scale = 1.02f) {
                            Text(t(if (seriesTab) "Series" else "Movies"), Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                style = TextStyle(color = Tokens.Text, fontSize = Tokens.HeadingSize, fontWeight = FontWeight.SemiBold))
                        }
                    } else Text(t(if (seriesTab) "Series" else "Movies"), style = TextStyle(color = Tokens.Text, fontSize = Tokens.HeadingSize, fontWeight = FontWeight.SemiBold))
                    LazyRow(Modifier.weight(1f).roomForFocus(), contentPadding = FocusRoom,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(sources, key = { it.id }) { source ->
                            Chip(source.name, source.id == pid, "library_source_${source.id}") { onSource(source.id) }
                        }
                    }
                    Chip(t(if (home) "All" else "Home"), !home,
                        if (tv) "library_view_home" else "library_view_all") { home = !home }
                    if (!phone) {
                        Box(Modifier.width(if (tv) 150.dp else 240.dp)) { SearchField(query) { query = it } }
                    }
                }
                if (phone) SearchField(query) { query = it }
                if (search.isNotEmpty()) {
                    LibraryGrid(pid, seriesTab, all = true, category = null, search = search, sort = VodSort.PROVIDER, modifier = Modifier.weight(1f), remoteData = remoteData)
                } else if (tv && !home) {
                    LibraryGrid(pid, seriesTab, all = true, category = null, search = "", sort = VodSort.PROVIDER,
                        modifier = Modifier.weight(1f), remoteData = remoteData, focus = rowsFocus,
                        onLeft = { openDrawer(fromTabs = false) })
                } else if (!tv && !home) {
                    LocalCatalogue(pid, seriesTab, Modifier.weight(1f), rowsFocus, remoteData)
                } else {
                    HomeRows(
                        pid, seriesTab, onHeroImage = { heroImage = it }, modifier = Modifier.weight(1f), rowsFocus = rowsFocus,
                        onLeft = if (tv) ({ openDrawer(fromTabs = false) }) else null,
                        onResumeHold = { holding = it; held = true },
                        removing = removing, onRemoved = { removing = null }, showCategories = true,
                        busyImport = busyImport, remoteData = remoteData,
                    )
                }
            }
            if (phone) PhoneBottomBar(if (seriesTab) PhoneTab.SERIES else PhoneTab.LIBRARY)
        }
        if (drawer) LibraryDrawer(pid, seriesTab, remoteData) { drawer = false }
        holding?.let { ResumeMenu(it, onRemove = { removing = it.progress.itemKey }) { holding = null } }
    }
}

/** Shared full-catalogue grid; pages only local Room data. */
@Composable
private fun LocalCatalogue(pid: Long, series: Boolean, modifier: Modifier, focus: FocusRequester, remoteData: OnlineLibraryData?) {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val vod = graph.db.vod()
    val localCategories by remember(pid, series) { if (series) vod.seriesCategories(pid) else vod.movieCategories(pid) }.collectAsStateWithLifecycle(emptyList())
    val categories = libraryCategories(localCategories, remoteData)
    val count by remember(pid) { vod.libraryCount(pid) }.collectAsStateWithLifecycle(0)
    val problems by graph.playlists.libraryProblems.collectAsStateWithLifecycle()
    val loading by graph.playlists.libraryLoading.collectAsStateWithLifecycle()
    val playlists by graph.playlists.playlists.collectAsStateWithLifecycle(emptyList())
    val problem = problems[pid] ?: playlists.firstOrNull { it.id == pid }?.lastError
    var all by rememberSaveable(pid, series) { mutableStateOf(true) }
    var category by rememberSaveable(pid, series) { mutableStateOf<String?>(null) }
    var sort by rememberSaveable(pid, series) { mutableIntStateOf(VodSort.PROVIDER) }
    val sorts = listOf(t("As listed"), t("Newest"), t("A–Z"), t("Rating"))
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LazyRow(Modifier.roomForFocus().focusRequester(focus), contentPadding = FocusRoom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "all") { Chip(t("All"), all, "vportal_cat_all") { all = true; category = null } }
            item(key = "sort") { Chip(tf("Sort: %s", sorts[sort]), sort != VodSort.PROVIDER, "vportal_sort") { sort = (sort + 1) % sorts.size } }
            item(key = "manage") { Chip(t("Manage groups"), false, "vportal_manage") { nav.push(Screen.ManageLibraryGroups(pid, series)) } }
            items(categories, key = { "c:" + it.name }) { c ->
                Chip((c.name ?: t("Other")) + (if (c.count >= 0) "  " + c.count else ""), !all && category == c.name, "vportal_cat_" + c.name) { all = false; category = c.name }
            }
        }
        if (pid in loading || problem != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (pid in loading) t("Loading…") + " · " + count else t("The provider's list could not be loaded: %s").replace("%s", problem.orEmpty()),
                    Modifier.weight(1f), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize), maxLines = 2)
                if (pid !in loading) ActionButton(t("Try again"), { graph.playlists.retryLibrary(pid) }, tag = "vportal_retry")
            }
        }
        LibraryGrid(pid, series, all, category, search = "", sort = sort, modifier = Modifier.weight(1f), remoteData = remoteData)
    }
}

/** A Continue watching card's menu: take it off the row (watching it again brings it back). */
@Composable
private fun ResumeMenu(card: Resume, onRemove: () -> Unit, onClose: () -> Unit) {
    val graph = LocalGraph.current
    androidx.activity.compose.BackHandler(onBack = onClose)
    // The rows behind stay out of reach while it is open.
    Box(Modifier.focusProperties { onExit = { cancelFocusChange() } }.focusGroup()) {
        ChoiceDialog(
            card.next?.title ?: card.progress.title,
            listOf(Choice(t("Remove from Continue watching"), false) {
                onRemove()
                graph.appScope.launch { graph.library.removeFromContinueWatching(card.progress) }
                onClose()
            }),
            tag = "library_resume_menu", onDismiss = onClose,
        )
    }
}

/** The groups of the Movies or the Series tab, from the left edge (TV); OK opens one. */
@Composable
private fun LibraryDrawer(pid: Long, series: Boolean, remoteData: OnlineLibraryData?, onClose: () -> Unit) {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val vod = graph.db.vod()
    val localCategories by remember(pid, series) { if (series) vod.seriesCategories(pid) else vod.movieCategories(pid) }.collectAsStateWithLifecycle(emptyList())
    val categories = libraryCategories(localCategories, remoteData)
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusSoon(first) }
    androidx.activity.compose.BackHandler(onBack = onClose)
    val settings by graph.settings.screenSettings.collectAsStateWithLifecycle(AppSettings())
    val hasGuide by remember(settings.activePlaylistId) { settings.activePlaylistId?.let { graph.db.channels().hasGuide(it) } ?: flowOf(false) }.collectAsStateWithLifecycle(false)
    val profiles by graph.profiles.observe().collectAsStateWithLifecycle(emptyList())
    val sources by graph.playlists.playlists.collectAsStateWithLifecycle(emptyList())
    fun go(screen: Screen) { onClose(); nav.push(screen) }
    fun switchSection(toSeries: Boolean) {
        onClose()
        app.tiviate.ui.guide.GuideLaunch.libraryRail = if (toSeries) app.tiviate.ui.guide.RailItem.SERIES else app.tiviate.ui.guide.RailItem.LIBRARY
        nav.openLibrary(toSeries)
    }
    @Composable
    fun Entry(label: String, count: Int?, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
        FocusSurface(onClick = onClick, modifier = modifier.fillMaxWidth().testTag(tag), container = Color.Transparent, shape = Tokens.SmallShape, scale = 1.02f) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize))
                count?.let { Text("$it", style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize)) }
            }
        }
    }
    Box(Modifier.fillMaxSize().background(Tokens.Scrim)) {
        Row(Modifier.fillMaxHeight()) {
        // The menu beside the groups, as in the TV guide: TV, Search and Settings are one Left away (a viewer's email).
        app.tiviate.ui.guide.NavRail(
            onSearch = { go(Screen.Search) },
            onTv = {
                onClose()
                app.tiviate.ui.guide.GuideLaunch.menuOnLibrary = false // straight to the guide, not to its menu
                nav.back()
                if (nav.current != Screen.Guide) nav.push(Screen.Guide)
            },
            onSettings = { go(Screen.Settings) },
            onLibrary = if (app.tiviate.data.LibrarySources.eligible(sources, false).isNotEmpty() || !series) ({ switchSection(false) }) else null,
            onSeries = if (app.tiviate.data.LibrarySources.eligible(sources, true).isNotEmpty() || series) ({ switchSection(true) }) else null,
            onRecordings = { go(Screen.Recordings) },
            onSports = if (hasGuide || settings.sportsScores) ({ go(Screen.Sports) }) else null,
            profileName = if (settings.profiles) profiles.firstOrNull { it.id == settings.activeProfileId }?.name ?: t("Profiles") else null,
            onProfile = { graph.askProfile.value = true },
            here = if (series) app.tiviate.ui.guide.RailItem.SERIES else app.tiviate.ui.guide.RailItem.LIBRARY, focusFirst = null,
            onRight = { runCatching { first.requestFocus() } },
        )
        Column(
            Modifier.fillMaxHeight().width(360.dp).background(Tokens.Surface)
                .padding(horizontal = 16.dp, vertical = Tokens.SafeMargin)
                // Left goes to the menu; Right (or Back) closes; focus stays in here otherwise.
                .focusProperties {
                    onExit = {
                        when (requestedFocusDirection) {
                            FocusDirection.Left -> Unit
                            FocusDirection.Right -> { cancelFocusChange(); onClose() }
                            else -> cancelFocusChange()
                        }
                    }
                }
                .focusGroup()
                .testTag("library_drawer"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(if (series) t("Series") else t("Movies"), modifier = Modifier.padding(horizontal = 14.dp), style = TextStyle(color = Tokens.Text, fontSize = Tokens.HeadingSize, fontWeight = FontWeight.SemiBold))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                item(key = "all") {
                    Entry(t("All"), categories.takeIf { list -> remoteData == null && list.all { it.count >= 0 } }?.sumOf { it.count }, "library_drawer_all", Modifier.focusRequester(first)) {
                        onClose(); nav.push(Screen.LibraryAll(series = series, category = null, all = true, playlistId = pid))
                    }
                }
                item(key = "manage") {
                    Entry(t("Manage groups"), null, "library_drawer_manage") { onClose(); nav.push(Screen.ManageLibraryGroups(pid, series)) }
                }
                if (!series) item(key = "recent") {
                    Entry(t("Recently added"), null, "library_drawer_recent") {
                        onClose(); nav.push(Screen.LibraryAll(series = false, category = null, all = true, newest = true, playlistId = pid))
                    }
                }
                itemsIndexed(categories, key = { _, c -> "c:" + c.name }) { i, c ->
                    Entry(c.name ?: t("Other"), c.count.takeIf { it >= 0 }, "library_drawer_$i", Modifier) {
                        onClose(); nav.push(Screen.LibraryAll(series = series, category = c.name, all = false, playlistId = pid))
                    }
                }
            }
        }
        }
    }
}

/** The hero and the rows of the Movies or the Series tab. */
@Composable
private fun HomeRows(
    pid: Long, series: Boolean, onHeroImage: (String?) -> Unit, modifier: Modifier,
    rowsFocus: FocusRequester = remember { FocusRequester() },
    /** Left past the first poster of a row (TV: opens the groups). */
    onLeft: (() -> Unit)? = null,
    onResumeHold: (Resume) -> Unit,
    /** The Continue watching card being taken off; [onRemoved] once it has gone from the row. */
    removing: String? = null,
    onRemoved: () -> Unit = {},
    showCategories: Boolean = true,
    busyImport: Boolean = false,
    remoteData: OnlineLibraryData? = null,
) {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val phone = LocalFormFactor.current == FormFactor.PHONE
    val vod = graph.db.vod()
    val resume by remember(pid) { graph.library.continueWatching(pid) }.collectAsStateWithLifecycle(emptyList())
    val recent by remember(pid, series, remoteData != null) { if (series || remoteData != null) flowOf(emptyList()) else vod.recentMovies(pid, 20) }.collectAsStateWithLifecycle(emptyList())
    val recentFeed = rememberRecentOnlineFeed(remoteData.takeUnless { series })
    var recentOnlineTitles by remember(recentFeed) { mutableStateOf<List<OnlineTitle>>(emptyList()) }
    val myList by remember(pid, series) { if (series) vod.markedSeries(pid, LibraryRepository.MY_LIST) else vod.markedMovies(pid, LibraryRepository.MY_LIST) }.collectAsStateWithLifecycle(emptyList())
    val favorites by remember(pid, series) { if (series) vod.markedSeries(pid, LibraryRepository.FAVORITE) else vod.markedMovies(pid, LibraryRepository.FAVORITE) }.collectAsStateWithLifecycle(emptyList())
    val localCategories by remember(pid, series) { if (series) vod.seriesCategories(pid) else vod.movieCategories(pid) }.collectAsStateWithLifecycle(null)
    val categories = if (remoteData == null) localCategories else if (remoteData.loading && remoteData.groups.isEmpty() && remoteData.direct.isEmpty()) null else libraryCategories(emptyList(), remoteData)
    val heroSeries by remember(pid, series, remoteData != null) { if (series && remoteData == null) vod.heroSeries(pid, 6) else flowOf(emptyList()) }.collectAsStateWithLifecycle(emptyList())
    val newEpisodes by remember(pid) { vod.seriesWithNewEpisodes(pid) }.collectAsStateWithLifecycle(emptyList())
    val resumeHere = remember(resume, series) { resume.filter { (it.progress.seriesId != null) == series } }
    // With a TMDB key: today's most watched that this playlist has, and more like the title watched last.
    val services by remember { graph.meta.services }.collectAsStateWithLifecycle(emptySet())
    val online = MetaRepository.Service.TMDB in services
    val kind = if (series) Kind.TV else Kind.MOVIE
    val top10 by produceState(emptyList<Any>(), pid, series, online) {
        value = if (online) graph.library.findInLibrary(pid, graph.meta.trending().filter { it.kind == kind }).take(10) else emptyList()
    }
    val lastWatched = resumeHere.firstOrNull()?.progress
    val because by produceState<Pair<String, List<Any>>?>(null, pid, series, online, lastWatched?.itemKey) {
        value = null
        val w = lastWatched ?: return@produceState
        if (!online) return@produceState
        val name = if (w.seriesId != null) vod.seriesItem(pid, w.seriesId)?.name else w.title
        val info = name?.let { graph.meta.titleInfo(kind, it, null) } ?: return@produceState
        val found = graph.library.findInLibrary(pid, info.recommendations)
        if (found.isNotEmpty()) value = name to found
    }

    // The hero: the highlighted title; until one is highlighted, recent titles in turn (every 8 s, not without animations).
    var highlighted by remember(series, remoteData != null) { mutableStateOf<Any?>(null) }
    val pool: List<Any> = if (remoteData != null) (recentOnlineTitles.ifEmpty { remoteData.direct }).take(6) else if (series) heroSeries else recent.take(6)
    var turn by remember(series) { mutableIntStateOf(0) }
    LaunchedEffect(pool.size, highlighted == null, ThemeState.animations, busyImport) {
        if (busyImport || highlighted != null || pool.size < 2 || !ThemeState.animations) return@LaunchedEffect
        while (true) { delay(8_000); turn++ }
    }
    val shown = highlighted ?: pool.getOrNull(turn % pool.size.coerceAtLeast(1))
    val filmDetails = remember(pid) { mutableStateMapOf<Long, XtreamDetails>() }
    val shownFilm = (shown as? MovieEntity)?.streamId
    LaunchedEffect(shownFilm, busyImport) {
        if (busyImport) return@LaunchedEffect
        val id = shownFilm ?: return@LaunchedEffect
        if (id in filmDetails) return@LaunchedEffect
        delay(300) // only the title the viewer stops on
        val playlist = graph.playlists.get(pid) ?: return@LaunchedEffect
        filmDetails[id] = graph.library.movieDetails(playlist, id)
    }
    val image = when (shown) {
        is MovieEntity -> filmDetails[shown.streamId]?.backdrop
        is SeriesEntity -> shown.backdrop
        is OnlineTitle -> shown.title.metadata["backdrop"] ?: shown.title.poster
        else -> null
    }
    LaunchedEffect(image) { onHeroImage(image) }
    val highlight = { item: Any -> highlighted = item }

    // Up from a row whose row above has scrolled away went to the hero's Watch now (Sam): the row above instead.
    val listState = rememberLazyListState()
    // Rows that come late (Continue watching's next episodes, Top 10) go above those shown; the list keeps its
    // first row in place by default, which hid them. At the top, it stays at the top.
    val topRow = when { phone && shown != null -> "hero"; resumeHere.isNotEmpty() -> "resume"; top10.isNotEmpty() -> "top10"; else -> null }
    val lastTopRow = remember { arrayOfNulls<String>(1) }
    SideEffect {
        if (topRow != lastTopRow[0] && listState.firstVisibleItemIndex == 0) listState.requestScrollToItem(0)
        lastTopRow[0] = topRow
    }
    // The card taken off Continue watching had the focus: once it has gone, back into the rows (not lost with it).
    LaunchedEffect(removing, resumeHere) {
        if (removing != null && resumeHere.none { it.progress.itemKey == removing }) { onRemoved(); focusSoon(rowsFocus) }
    }
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val upRetry = remember { booleanArrayOf(false) }
    var focusedRow by remember { mutableStateOf<Any?>(null) }
    // No focusRestorer per row: it refused focus to a row that never had it, so Up could not enter the row above.
    fun Modifier.homeRow(key: Any) = onFocusChanged { if (it.hasFocus) focusedRow = key }
        .focusGroup()

    BoxWithConstraints(modifier) {
        // Rows stay one poster row high at least; the hero takes what is left (and drops its description first).
        val card: Dp = if (phone) 104.dp else if (maxHeight < 380.dp) 84.dp else 100.dp
        // A row: its name, the poster and its title, plus the focused poster's growth and ring. With less, the list
        // scrolled a little to fit the focused poster and cut the row's name under the hero (GitHub #49).
        val rowHeight = card * 1.5f + 88.dp
        val heroHeight = if (phone) 0.dp else (maxHeight - rowHeight - 12.dp).coerceIn(0.dp, 300.dp)
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!phone && shown != null && heroHeight >= 110.dp) Hero(pid, shown, filmDetails, Modifier.height(heroHeight), full = heroHeight >= 190.dp)
            // Two focus groups: this outer one handles leaving the rows (its exit rules would be replaced by the
            // focusRestorer's if both sat on the list); the list inside remembers the poster for coming back.
            val leftOpens = onLeft != null && categories?.isNotEmpty() == true
            Box(
                Modifier.weight(1f).fillMaxWidth()
                    // Left with nothing further left: no focus change happens at all, so onExit below never hears of it.
                    .onPreviewKeyEvent { e ->
                        if (!leftOpens || e.type != KeyEventType.KeyDown || e.key != Key.DirectionLeft) return@onPreviewKeyEvent false
                        if (!focusManager.moveFocus(FocusDirection.Left)) onLeft?.invoke()
                        true
                    }
                    .focusProperties {
                        onExit = {
                            if (requestedFocusDirection == FocusDirection.Left && leftOpens) { cancelFocusChange(); onLeft?.invoke() }
                            val at = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == focusedRow }?.index
                            if (requestedFocusDirection == FocusDirection.Up && at != null && at > 0) {
                                cancelFocusChange()
                                // Bring the row above into view, then move Up again: it is now the nearest thing above.
                                // (A row group that never had the focus refuses requestFocus.) If the row above has
                                // nothing to focus yet (still loading), the focus stays where it is.
                                if (!upRetry[0]) scope.launch {
                                    listState.scrollToItem(at - 1)
                                    // A row coming into view needs a frame or two before it has a size (its titles load).
                                    kotlinx.coroutines.withTimeoutOrNull(1_000) {
                                        while ((listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == at - 1 }?.size ?: 0) <= 0) withFrameNanos { }
                                    }
                                    upRetry[0] = true
                                    focusManager.moveFocus(FocusDirection.Up)
                                    upRetry[0] = false
                                }
                            }
                        }
                    }
                    .focusGroup(),
            ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().testTag("library_rows")
                    .focusRequester(rowsFocus)
                    .focusRestorer()
                    .focusGroup(),
                verticalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                if (phone && shown != null) item(key = "hero") { Hero(pid, shown, filmDetails, Modifier.fillMaxWidth(), full = true) }
                if (resumeHere.isNotEmpty()) item(key = "resume") { Box(Modifier.homeRow("resume")) { ResumeRow(pid, resumeHere, if (phone) 200.dp else card * 2.2f, onResumeHold) } }
                if (top10.isNotEmpty()) item(key = "top10") { Box(Modifier.homeRow("top10")) { TitleRow(pid, t("Top 10 today"), "top10", top10, card, newEpisodes, highlight, ranked = true) } }
                because?.let { (name, titles) ->
                    item(key = "because") { Box(Modifier.homeRow("because")) { TitleRow(pid, tf("Because you watched %s", name), "because", titles, card, newEpisodes, highlight) } }
                }
                if (recentFeed != null || recent.isNotEmpty()) item(key = "recent") {
                    Box(Modifier.homeRow("recent")) {
                        if (recentFeed != null) OnlineTitleRow(pid, t("Recently added"), "recent", card, recentFeed,
                            false, remoteData?.hidden.orEmpty(), newEpisodes, highlight, onInitial = {},
                            onSample = { if (recentOnlineTitles.isEmpty() && it.isNotEmpty()) recentOnlineTitles = it })
                        else PagedTitleRow<MovieEntity>(pid, t("Recently added"), "recent", card, newEpisodes, highlight,
                            pageKey = "recent", source = { vod.recentMoviesPaged(pid) })
                    }
                }
                if (myList.isNotEmpty()) item(key = "mylist") { Box(Modifier.homeRow("mylist")) { TitleRow(pid, t("My list"), "mylist", myList, card, newEpisodes, highlight) } }
                if (favorites.isNotEmpty()) item(key = "favorites") { Box(Modifier.homeRow("favorites")) { TitleRow(pid, t("Favorites"), "favorites", favorites, card, newEpisodes, highlight) } }
                if (remoteData?.failed == true) item(key = "remote_error") {
                    ActionButton(t("Try again"), remoteData.retry, tag = "library_remote_retry")
                }
                if (remoteData?.loading == true && categories == null) item(key = "remote_loading") { Text(t("Loading…")) }
                if (categories?.isEmpty() == true && remoteData?.failed != true) item(key = "empty") {
                    if (remoteData == null) EmptyLibrary(pid, series) else Text(t("Nothing here yet. Movies and series load after the channels; check again in a minute."))
                }
                items(if (showCategories) categories.orEmpty() else emptyList(), key = { "c:" + it.name }) { c ->
                    // Only composed rows create a local pager; scrolling reads the rest from Room.
                    Box(Modifier.homeRow("c:" + c.name)) {
                        if (remoteData != null) {
                            val feed = rememberOnlineFeed(remoteData, false, c.name)
                            OnlineTitleRow(pid, c.name ?: t("Other"), c.name ?: "other", card, feed, series, remoteData.hidden, newEpisodes, highlight,
                                onInitial = { if (highlighted == null && pool.isEmpty()) highlighted = it })
                        } else if (series) PagedTitleRow<SeriesEntity>(pid, c.name ?: t("Other"), c.name ?: "other", card,
                            newEpisodes, highlight, pageKey = c.name, source = { vod.series(pid, false, c.name, "", VodSort.PROVIDER) })
                        else PagedTitleRow<MovieEntity>(pid, c.name ?: t("Other"), c.name ?: "other", card,
                            newEpisodes, highlight, pageKey = c.name, source = { vod.movies(pid, false, c.name, "", VodSort.PROVIDER) })
                    }
                }
            }
            }
        }
    }
}

/** A tab with nothing in it: says so, why when the provider's list failed to load, and offers to load it again. */
@Composable
private fun EmptyLibrary(pid: Long, series: Boolean) {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    // Titles there, but every group of the tab hidden.
    val groups by remember(pid, series) { graph.library.groups(pid, series) }.collectAsStateWithLifecycle(null)
    if (groups == null) return
    if (groups?.isNotEmpty() == true) {
        Column(Modifier.fillMaxWidth().padding(vertical = 24.dp).testTag("library_groups_hidden"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(t("Every group is hidden."), style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold))
            ActionButton(t("Manage groups"), { nav.push(Screen.ManageLibraryGroups(pid, series)) }, tag = "library_groups_hidden_manage")
        }
        return
    }
    val problems by graph.playlists.libraryProblems.collectAsStateWithLifecycle()
    val loadingPlaylists by graph.playlists.libraryLoading.collectAsStateWithLifecycle()
    val loading = pid in loadingPlaylists
    Column(Modifier.fillMaxWidth().padding(vertical = 24.dp).testTag("library_empty"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            if (loading) t("Loading…") else if (series) t("This playlist has no series yet.") else t("This playlist has no films yet."),
            style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold),
        )
        problems[pid]?.let {
            Text(tf("The provider's list could not be loaded: %s", it), modifier = Modifier.testTag("library_problem"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        }
        app.tiviate.ui.components.ActionButton(
            if (loading) t("Loading…") else t("Try again"),
            { if (!loading) graph.playlists.retryLibrary(pid) },
            tag = "library_retry",
        )
    }
}

/** One title large: its name, facts, rating, description (when there is room) and Watch now / More info. */
@Composable
private fun Hero(pid: Long, shown: Any, filmDetails: Map<Long, XtreamDetails>, modifier: Modifier, full: Boolean) {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val phone = LocalFormFactor.current == FormFactor.PHONE
    val openOnline = rememberOpenOnlineTitle()
    fun details() = when (shown) {
        is MovieEntity -> nav.push(Screen.MovieDetails(pid, shown.streamId))
        is SeriesEntity -> nav.push(Screen.SeriesDetails(pid, shown.seriesId))
        is OnlineTitle -> openOnline(shown, false)
        else -> Unit
    }
    fun watch() {
        if (shown is OnlineTitle) { openOnline(shown, true); return }
        if (shown is SeriesEntity) {
            scope.launch {
                val playlist = graph.playlists.get(pid) ?: return@launch
                val play = runCatching { graph.library.seriesPlay(playlist, shown) }.getOrNull()
                if (play != null) nav.push(Screen.VodPlayer(play)) else details()
            }
            return
        }
        val film = shown as? MovieEntity ?: return
        scope.launch {
            val playlist = graph.playlists.get(pid) ?: return@launch
            val at = graph.db.vod().progress(pid, LibraryRepository.movieKey(film.streamId))?.takeIf { !it.finished }?.positionMs ?: 0
            nav.push(Screen.VodPlayer(graph.library.moviePlay(playlist, film, at)))
        }
    }
    Column(modifier.fillMaxWidth(if (phone) 1f else 0.58f).testTag("library_hero"), verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom)) {
        if (phone) {
            val image = when (shown) { is MovieEntity -> filmDetails[shown.streamId]?.backdrop; is SeriesEntity -> shown.backdrop; is OnlineTitle -> shown.title.metadata["backdrop"] ?: shown.title.poster; else -> null }
            if (image != null) Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Tokens.Raised, Tokens.SmallShape)) { RemoteImage(image, Modifier.fillMaxSize()) }
        }
        when (shown) {
            is MovieEntity -> {
                val d = filmDetails[shown.streamId] ?: XtreamDetails()
                TitleInfo(shown.name, filmParts(d), d.rating ?: shown.rating, if (full) d.plot else null, 2, big = true)
            }
            is SeriesEntity -> TitleInfo(shown.name, seriesParts(shown), shown.rating, if (full) shown.plot else null, 2, big = true)
            is OnlineTitle -> TitleInfo(shown.title.title, listOfNotNull(shown.title.metadata["year"], shown.title.metadata["genre"]), shown.title.metadata["rating"], if (full) shown.title.plot else null, 2, big = true)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton(t("Watch now"), ::watch, primary = true, tag = "hero_play", icon = Icons.Rounded.PlayArrow)
            ActionButton(t("More info"), ::details, tag = "hero_info", icon = Icons.Rounded.Info)
        }
    }
}

/** Common poster renderer for local catalogue pages and curated rows. */
@Composable
private fun RowPoster(pid: Long, key: String, i: Int, item: Any, card: Dp, newEpisodes: List<Long>,
                      onHighlight: (Any) -> Unit, ranked: Boolean = false) {
    val nav = LocalNavigator.current
    val tag = "library_row_${key}_item_$i"
    when (item) {
        is MovieEntity -> PosterCard(item.name, item.poster, tag, { if (it) onHighlight(item) }, width = card, rank = if (ranked) i + 1 else null) {
            nav.push(Screen.MovieDetails(pid, item.streamId))
        }
        is OnlineTitle -> {
            val open = rememberOpenOnlineTitle()
            PosterCard(item.title.title, item.title.poster, tag, { if (it) onHighlight(item) }, width = card) { open(item, false) }
        }
        is SeriesEntity -> PosterCard(item.name, item.cover, tag, { if (it) onHighlight(item) },
            newTag = item.seriesId.takeIf { it in newEpisodes }?.let { "library_new_$it" }, width = card, rank = if (ranked) i + 1 else null) {
            nav.push(Screen.SeriesDetails(pid, item.seriesId))
        }
    }
}

/** Full local row, fetched in small pages; no Show all sentinel and no provider requests. */
@Composable
private fun <T : Any> PagedTitleRow(
    pid: Long, name: String, key: String, card: Dp, newEpisodes: List<Long>, onHighlight: (Any) -> Unit,
    pageKey: String?, source: () -> PagingSource<Int, T>,
) {
    val pages = remember(pid, key, pageKey) {
        Pager(PagingConfig(pageSize = 40, initialLoadSize = 80, prefetchDistance = 20,
            enablePlaceholders = true, maxSize = 320), pagingSourceFactory = source).flow
    }.collectAsLazyPagingItems()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name, style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold))
        if (pages.itemCount == 0) {
            Box(Modifier.fillMaxWidth().height(card * 1.5f + 36.dp))
        } else LazyRow(Modifier.roomForFocus().testTag("library_row_$key"),
            contentPadding = FocusRoom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(pages.itemCount, key = pages.itemKey {
                when (it) {
                    is MovieEntity -> "m${it.streamId}"
                    is SeriesEntity -> "s${it.seriesId}"
                    else -> error("Unsupported title")
                }
            }) { i ->
                val item = pages[i]
                if (item != null) RowPoster(pid, key, i, item, card, newEpisodes, onHighlight)
                else Box(Modifier.width(card).aspectRatio(2f / 3f).background(Tokens.Raised, Tokens.SmallShape))
            }
        }
    }
}

/** Same row/header/poster geometry as the Room-backed PagedTitleRow. Only its feed differs. */
@Composable
private fun OnlineTitleRow(
    pid: Long, name: String, key: String, card: Dp, feed: app.tiviate.data.catalog.LibraryFeed?,
    series: Boolean, hidden: Set<String>, newEpisodes: List<Long>, highlight: (Any) -> Unit, onInitial: (OnlineTitle) -> Unit,
    onSample: (List<OnlineTitle>) -> Unit = {},
) {
    val view = rememberOnlinePages(feed, series, hidden)
    val pages = view?.pages
    val sample = pages?.itemSnapshotList?.items.orEmpty().asSequence().mapNotNull { item ->
        val title = item.entry as? app.tiviate.data.catalog.VodCatalogEntry.Title ?: return@mapNotNull null
        view?.feed?.sessionFor(title)?.let { OnlineTitle(it, title) }
    }.take(6).toList()
    val initial = sample.firstOrNull()
    LaunchedEffect(sample) { initial?.let(onInitial); onSample(sample) }
    // A continuation/incomplete marker is not catalogue content. In particular a VPortal
    // series-only page in Movies (or vice versa) must not create a header + Continue browsing
    // row. The original All/category grid still allows an explicit continuation for mixed groups.
    if (pages == null) return
    val hasContent = app.tiviate.data.catalog.hasVisibleCatalogueContent(pages.itemSnapshotList.items)
    if (!hasContent && view?.canBack != true) {
        when (pages.loadState.refresh) {
            is androidx.paging.LoadState.Loading -> Box(Modifier.fillMaxWidth().height(card * 1.5f + 36.dp))
            is androidx.paging.LoadState.Error -> ActionButton(t("Try again"), { pages.retry() }, tag = "library_row_retry_$key")
            else -> Unit
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name, style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold))
        if (view?.canBack == true) ActionButton(t("Back"), view.back)
        if (pages == null || pages.itemCount == 0) {
            Box(Modifier.fillMaxWidth().height(card * 1.5f + 36.dp))
        } else LazyRow(Modifier.roomForFocus().testTag("library_row_$key"),
            contentPadding = FocusRoom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(pages.itemCount, key = pages.itemKey { it.key }) { i ->
                val item = pages[i] ?: return@items
                when (val entry = item.entry) {
                    is app.tiviate.data.catalog.VodCatalogEntry.Title -> view?.feed?.sessionFor(entry)?.let {
                        RowPoster(pid, key, i, OnlineTitle(it, entry), card, newEpisodes, highlight)
                    }
                    is app.tiviate.data.catalog.VodCatalogEntry.Category -> ActionButton(entry.title, { view?.folder?.invoke(entry) })
                    null -> if (item.resume != null) ActionButton(t("Continue browsing"), { view?.resume?.invoke(item.resume) })
                        else Text("Further results are not confirmed.", style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
                }
            }
        }
        if (pages != null && (pages.loadState.refresh is androidx.paging.LoadState.Error || pages.loadState.append is androidx.paging.LoadState.Error || pages.loadState.prepend is androidx.paging.LoadState.Error)) {
            ActionButton(t("Try again"), { pages.retry() }, tag = "library_row_retry_$key")
        }
    }
}

/** A finite curated row (favorites, watch list, recommendations, top ten). */
@Composable
private fun TitleRow(
    pid: Long, name: String, key: String, titles: List<Any>, card: Dp, newEpisodes: List<Long>, onHighlight: (Any) -> Unit, ranked: Boolean = false,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name, style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold))
        LazyRow(Modifier.roomForFocus().testTag("library_row_$key"), contentPadding = FocusRoom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            itemsIndexed(titles, key = { _, it -> if (it is MovieEntity) "m${it.streamId}" else "s${(it as SeriesEntity).seriesId}" }) { i, item ->
                RowPoster(pid, key, i, item, card, newEpisodes, onHighlight, ranked)
            }
        }
    }
}

/** Continue watching: wide cards with the picture, the title and how much is left, or a series' next episode. Hold OK: [onHold]. */
@Composable
private fun ResumeRow(pid: Long, resume: List<Resume>, cardWidth: Dp, onHold: (Resume) -> Unit) {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val phone = LocalFormFactor.current == FormFactor.PHONE
    fun open(p: WatchProgressEntity) {
        if (p.seriesId != null) { nav.push(Screen.SeriesDetails(pid, p.seriesId)); return }
        val streamId = p.itemKey.removePrefix("movie:").toLongOrNull() ?: return
        scope.launch {
            val playlist = graph.playlists.get(pid) ?: return@launch
            val movie = graph.db.vod().movie(pid, streamId) ?: return@launch
            nav.push(Screen.VodPlayer(graph.library.moviePlay(playlist, movie, p.positionMs)))
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(t("Continue watching"), style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold))
        LazyRow(Modifier.roomForFocus(), contentPadding = FocusRoom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            itemsIndexed(resume, key = { _, r -> r.progress.itemKey }) { i, r ->
                val p = r.progress
                val next = r.next
                FocusSurface(
                    onClick = { if (next != null) nav.push(Screen.VodPlayer(next)) else open(p) },
                    modifier = Modifier.width(cardWidth).testTag(if (next != null) "library_next_$i" else "library_resume_$i"),
                    onLongClick = { onHold(r) },
                    shape = Tokens.SmallShape,
                ) {
                    Column {
                        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Tokens.Raised)) { RemoteImage(next?.poster ?: p.poster, Modifier.fillMaxSize()) }
                        if (next == null) ProgressLine((p.positionMs.toFloat() / p.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f))
                        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(next?.title ?: p.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = Tokens.Text, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Medium))
                            Text(
                                if (next != null) t("Next episode") else tf("%s left", clock(p.durationMs - p.positionMs)),
                                style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
                            )
                        }
                    }
                }
            }
        }
    }
}
