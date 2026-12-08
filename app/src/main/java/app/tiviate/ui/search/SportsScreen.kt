package app.tiviate.ui.search

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.border
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.tv.material3.Icon
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.first
import androidx.tv.material3.Text
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import app.tiviate.data.*
import app.tiviate.data.db.ChannelEntity
import app.tiviate.ui.FormFactor
import app.tiviate.ui.LocalFormFactor
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.guide.NavRail
import app.tiviate.ui.guide.RailItem
import app.tiviate.ui.guide.GuideLaunch
import app.tiviate.ui.LocalNavigator
import app.tiviate.ui.LocalScreenActive
import app.tiviate.ui.Screen
import app.tiviate.ui.components.ActionButton
import app.tiviate.ui.components.ChannelLogo
import app.tiviate.ui.components.FocusSurface
import app.tiviate.ui.components.TvTextField
import app.tiviate.ui.components.formatTime
import app.tiviate.ui.components.usesBottomSheets
import app.tiviate.ui.player.Choice
import app.tiviate.ui.player.ChoiceDialog
import app.tiviate.ui.player.VideoSlot
import app.tiviate.ui.player.backgroundWithHole
import app.tiviate.ui.player.focusSoon
import app.tiviate.ui.I18n
import app.tiviate.ui.SportsDisplayNames
import app.tiviate.ui.t
import app.tiviate.ui.tf
import app.tiviate.ui.theme.Tokens
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class SportsCell(val key: String, val heading: String? = null, val event: EventTile? = null,
    val favoriteRow: Boolean = false, val featured: Boolean = false)

/** The mode is independent of sport, date and archive filters. Unknown guide events stay in Matches. */
internal fun sportsModeMatches(event: EventTile, showsMode: Boolean): Boolean =
    (event.guide?.isShow == true) == showsMode

/** Keep the first view short, with every other game still reachable below. No synthetic fixtures. */
internal fun homeCells(events: List<EventTile>, favorites: Boolean, onlyLive: Boolean, onlyUpcoming: Boolean, archiveOnly: Boolean,
    previous: List<SportsCell> = emptyList(), showsMode: Boolean = false): List<SportsCell> {
    val modeEvents = events.filter { sportsModeMatches(it, showsMode) }
    val result = ArrayList<SportsCell>()
    // Remember layout, never old event data. Removed events disappear immediately.
    val previousSections = HashMap<String, MutableList<String>>()
    var previousHeading: String? = null
    previous.forEach { cell ->
        if (cell.heading != null) previousHeading = cell.heading
        else if (cell.event != null) previousHeading?.let { previousSections.getOrPut(it) { ArrayList() }.add(cell.key) }
    }
    fun section(label: String, games: List<EventTile>, featured: Boolean = false, stable: Boolean = false) {
        if (games.isEmpty()) return
        val ranks = if (stable) previousSections[label].orEmpty().withIndex().associate { it.value to it.index } else emptyMap()
        val ordered = if (ranks.isEmpty()) games else games.sortedBy { ranks[it.key] ?: Int.MAX_VALUE }
        result += SportsCell("header:$label", heading = label)
        result += ordered.map { SportsCell(it.key, event = it, featured = featured) }
    }
    if (archiveOnly) {
        val format = java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.getDefault())
        modeEvents.sortedByDescending { it.startMs }.groupBy { format.format(java.util.Date(it.startMs)) }
            .forEach { (date, games) -> section(date, games, featured = true) }
        return result
    }
    if (showsMode) {
        section("Shows on air", modeEvents.filter { it.state == GameState.LIVE }.sortedBy { it.startMs }, featured = true, stable = true)
        section("Upcoming shows", modeEvents.filter { it.state == GameState.PRE }.sortedBy { it.startMs })
        section("Past shows", modeEvents.filter { it.state == GameState.POST }.sortedByDescending { it.startMs })
        return result
    }
    val live = modeEvents.filter { it.state == GameState.LIVE }
        .sortedWith(compareBy<EventTile>({ it.channels.isEmpty() }, { it.board == null }, { it.knownReplay }, { it.startMs }, { it.key }))
    // Generic EPG listings do not establish which match is playing. Keep access
    // under More on air rather than promoting them to confirmed matches.
    val matchedLive = live.filter { !it.knownReplay && (it.board != null ||
        it.guideArt != null && it.guideArt.previousGameId == null) }
    val previouslyFeatured = previousSections["Live and on air"].orEmpty().toHashSet()
    val previouslyOnAir = previouslyFeatured + previousSections["More on air"].orEmpty()
    // A card already on screen does not move up just because a logo arrived.
    // Genuine state transitions and confirmed replays still change their section.
    val kept = live.filter { it.key in previouslyFeatured && !it.knownReplay }
    val added = matchedLive.filter { it.key !in previouslyOnAir }
    val featuredLive = if (onlyLive) kept + added else (kept + added).take(2)
    val featuredKeys = featuredLive.mapTo(HashSet()) { it.key }
    val upcoming = modeEvents.filter { it.state == GameState.PRE }.sortedBy { it.startMs }
    val finished = modeEvents.filter { it.state == GameState.POST }.sortedByDescending { it.startMs }
    // Guide cards describe what is scheduled on TV, not necessarily a live sporting event.
    section("Live and on air", featuredLive, featured = true, stable = true)
    if (favorites) {
        result += SportsCell("header:Favorite teams", heading = "Favorite teams")
        result += SportsCell("favorite-teams", favoriteRow = true)
    }
    section("Starting soon", if (onlyUpcoming) upcoming else upcoming.take(4))
    section("More on air", live.filter { it.key !in featuredKeys }, featured = true, stable = true)
    if (!onlyUpcoming) section("More upcoming games", upcoming.drop(4))
    section("Finished games", finished)
    return result
}

private val sportFilters = listOf("" to "All", "soccer" to "Football", "hockey" to "Hockey", "basketball" to "Basketball",
    "racing" to "Motorsport", "tennis" to "Tennis", "mma" to "Fighting", "football" to "American football",
    "baseball" to "Baseball", "cricket" to "Cricket", "rugby" to "Rugby", "rugby-league" to "Rugby league", "golf" to "Golf",
    "australian-football" to "Australian football", "field-hockey" to "Field hockey", "lacrosse" to "Lacrosse",
    "volleyball" to "Volleyball", "water-polo" to "Water polo", "handball" to "Handball",
    "winter" to "Winter sports", "cycling" to "Cycling", "bandy" to "Bandy", "futsal" to "Futsal", "floorball" to "Floorball")

private fun sportIcon(sport: String): ImageVector = when (sport) {
    "" -> Icons.Rounded.Apps
    "soccer" -> Icons.Rounded.SportsSoccer
    "hockey" -> Icons.Rounded.SportsHockey
    "basketball" -> Icons.Rounded.SportsBasketball
    "racing" -> Icons.Rounded.SportsMotorsports
    "tennis" -> Icons.Rounded.SportsTennis
    "mma" -> Icons.Rounded.SportsMma
    "football" -> Icons.Rounded.SportsFootball
    "baseball" -> Icons.Rounded.SportsBaseball
    "cricket" -> Icons.Rounded.SportsCricket
    "rugby", "rugby-league" -> Icons.Rounded.SportsRugby
    "golf" -> Icons.Rounded.SportsGolf
    else -> Icons.Rounded.Sports
}

/** Dedicated TV sports centre. SearchScreen keeps its independent phone/search implementation. */
@Composable
fun SportsScreen() {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val phone = usesBottomSheets()
    val tv = LocalFormFactor.current == FormFactor.TV
    val focusManager = LocalFocusManager.current
    val screenActive = LocalScreenActive.current
    val settings by graph.settings.screenSettings.collectAsStateWithLifecycle(graph.settings.latest)
    val playlists by graph.playlists.playlists.collectAsStateWithLifecycle(emptyList())
    val pid = settings.activePlaylistId
    val current by graph.player.current.collectAsStateWithLifecycle()
    var videoRect by remember { mutableStateOf<Rect?>(null) }
    var selectedDay by rememberSaveable { mutableIntStateOf(0) }
    val day = selectedDay.coerceIn(-settings.sportsPastDays.coerceIn(1, 14), settings.sportsFutureDays.coerceIn(1, 14))
    var calendarOpen by remember { mutableStateOf(false) }
    var sport by rememberSaveable { mutableStateOf("") }
    var showsMode by rememberSaveable { mutableStateOf(false) }
    // A saved screen from the previous release could have the old "shows" sport filter.
    LaunchedEffect(Unit) { if (sport == "shows") { showsMode = true; sport = "" } }
    var liveOnly by rememberSaveable { mutableStateOf(false) }
    var upcomingOnly by rememberSaveable { mutableStateOf(false) }
    var archiveOnly by rememberSaveable { mutableStateOf(false) }
    var favoritesOnly by rememberSaveable { mutableStateOf(false) }
    var favoriteKey by rememberSaveable { mutableStateOf<String?>(null) }
    var availableOnly by rememberSaveable { mutableStateOf(false) }
    var hideFinished by rememberSaveable { mutableStateOf(false) }
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var detailKey by rememberSaveable { mutableStateOf<String?>(null) }
    var revealedKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val revealed = revealedKeys.toSet()
    val catalogue by graph.sportsCatalog.state.collectAsStateWithLifecycle()
    val snapshot = catalogue?.takeIf { it.playlistId == pid && it.profileId == settings.activeProfileId }
    DisposableEffect(screenActive) {
        graph.sportsCatalog.request()
        graph.sportsCatalog.screenOpen = screenActive
        onDispose { graph.sportsCatalog.screenOpen = false }
    }
    val prepared by graph.sportsCards.state.collectAsStateWithLifecycle()
    val cardKey = remember(settings) { SportsCardKey.of(settings) }
    LaunchedEffect(day, screenActive) { if (screenActive) graph.sportsCards.selectDay(day) }
    val anchorDate = prepared?.date ?: SportsCalendar.date(System.currentTimeMillis())
    val page = prepared?.takeIf { it.key == cardKey && it.stamp == snapshot?.stamp }?.page(day, archiveOnly)
    val all = page?.events.orEmpty()
    val favorites = page?.favorites.orEmpty()
    val guideLoading = pid != null && (snapshot?.complete != true || page == null)
    val guideProblem = false
    val boardProblem = page?.failed == true
    var toast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toast) { if (toast != null) { delay(2500); toast = null } }
    LaunchedEffect(settings.sportsScores, favorites, favoriteKey) {
        if (!settings.sportsScores) { favoritesOnly = false; favoriteKey = null }
        else if (favoriteKey != null && favorites.none { it.key == favoriteKey }) favoriteKey = null
    }
    val selectedTeam = if (showsMode) null else favoriteKey?.let { k -> favorites.firstOrNull { it.key == k } }
    val sportsLanguage = I18n.current
    val filtered = remember(all, sportsLanguage, showsMode, sport, liveOnly, upcomingOnly, availableOnly, hideFinished, favoritesOnly, selectedTeam, query, archiveOnly) {
        all.filter { event ->
            val g = event.board
            val followsTeam = selectedTeam == null || (g != null &&
                listOfNotNull(g.game.home, g.game.away).any { SportsScores.followsSide(selectedTeam.team, g.game.league, it) })
            sportsModeMatches(event, showsMode) &&
                (showsMode || sport.isEmpty() || (event.guideCompetition?.sport ?: event.sport) == sport) &&
                (!liveOnly || event.state == GameState.LIVE) &&
                (!upcomingOnly || event.state == GameState.PRE) &&
                (!availableOnly || event.channels.isNotEmpty()) &&
                (showsMode || archiveOnly || !hideFinished || event.state != GameState.POST) &&
                (showsMode || !favoritesOnly || g?.followed?.isNotEmpty() == true) && followsTeam &&
                (query.isBlank() || (event.name + " " + g?.league?.name.orEmpty() + " " +
                    eventCompetitionName(event, sportsLanguage).orEmpty() + " " +
                    event.displayTeams.joinToString(" ") { SportsDisplayNames.team(eventTeamLeague(event), it, language = sportsLanguage) + " " + it.name } + " " +
                    event.channels.joinToString(" ") { it.name }).contains(query.trim(), ignoreCase = true))
        }
    }
    // Reset the layout only for a different date, scope, or intentional filter change.
    // Commit the last successful composition without introducing a second recomposition.
    val layoutHistory = remember(cardKey, anchorDate, day, archiveOnly, showsMode, sport, liveOnly, upcomingOnly,
        availableOnly, hideFinished, favoritesOnly, favoriteKey, query) { arrayOf(emptyList<SportsCell>()) }
    val cells = remember(filtered, favorites.isNotEmpty(), liveOnly, upcomingOnly, archiveOnly, showsMode, layoutHistory) {
        homeCells(filtered, !showsMode && favorites.isNotEmpty(), liveOnly, upcomingOnly, archiveOnly, layoutHistory[0], showsMode)
    }
    SideEffect { layoutHistory[0] = cells }
    val grid = rememberLazyGridState()
    val restoreFocus = remember { FocusRequester() }
    val todayFocus = remember { FocusRequester() }
    val contentFocus = remember { FocusRequester() }
    var drawerOpen by remember { mutableStateOf(false) }
    var drawerUsed by remember { mutableStateOf(false) }
    var queryFocused by remember { mutableStateOf(false) }
    var edgeControl by remember { mutableStateOf<String?>(null) }
    // A horizontal row's first control is an explicit left boundary, regardless
    // of a diagonally positioned focusable element in another row.
    fun Modifier.menuEdge(id: String): Modifier = if (!tv) this else onFocusChanged {
        if (it.hasFocus) edgeControl = id
        else if (edgeControl == id) edgeControl = null
    }
    var restoring by remember { mutableStateOf(true) }
    var interacted by remember { mutableStateOf(false) }
    var focusedEvent by remember { mutableStateOf<String?>(null) }
    val loading = guideLoading || (!showsMode && settings.sportsScores && page?.pending == true)
    val detail = all.firstOrNull { it.key == detailKey && sportsModeMatches(it, showsMode) }
    var menuSelection by remember(pid, settings.activeProfileId) { mutableStateOf<String?>(null) }
    val menu = all.firstOrNull { it.key == menuSelection && sportsModeMatches(it, showsMode) }
    fun switchMode(next: Boolean) {
        if (showsMode == next) return
        showsMode = next
        // Keep the selected day, Catch-up and common filters. Don't carry focus or search
        // text into a different list, and don't reopen a match dialog from a show tab.
        selectedKey = null; focusedEvent = null; detailKey = null; menuSelection = null
        restoring = false; interacted = true
        query = ""
        if (cells.isNotEmpty()) scope.launch { grid.scrollToItem(0) }
    }
    fun openDrawer() {
        if (!tv || !screenActive || drawerOpen || calendarOpen || menu != null) return
        interacted = true
        restoring = false
        focusedEvent = null
        drawerUsed = true
        drawerOpen = true
    }
    fun closeDrawer() { drawerOpen = false }
    LaunchedEffect(drawerOpen, screenActive) {
        if (!drawerOpen && drawerUsed && screenActive) {
            drawerUsed = false
            focusSoon(contentFocus)
        }
    }
    val restoreKey = if (restoring && detailKey == null && !interacted && !drawerOpen) {
        selectedKey?.takeIf { key -> cells.any { it.key == key } } ?: cells.firstOrNull { it.event != null }?.key
    } else null
    LaunchedEffect(restoreKey, loading, detailKey, menu, drawerOpen) {
        if (detailKey != null || menu != null || drawerOpen || !restoring || interacted) return@LaunchedEffect
        if (loading && cells.none { it.event != null }) return@LaunchedEffect
        val index = cells.indexOfFirst { it.key == restoreKey && it.event != null }
        if (index >= 0) {
            if (grid.layoutInfo.visibleItemsInfo.none { it.index == index }) grid.scrollToItem(index)
            withFrameNanos { }
            focusSoon(restoreFocus)
        } else if (!loading) { restoring = false; focusSoon(todayFocus) }
    }
    fun restore() { interacted = false; restoring = true }
    fun open(event: EventTile) { selectedKey = event.key; detailKey = event.key; focusedEvent = null }
    fun closeDetail() { detailKey = null; restore() }
    fun hidden(event: EventTile): Boolean = event.board?.let { scoreHidden(it, settings.sportsHideScores, revealed) } ?: false
    fun reveal(event: EventTile) { event.board?.game?.id?.let { if (it !in revealedKeys) revealedKeys = ArrayList(revealedKeys + it) } }
    fun fullscreen() = nav.replaceAll(Screen.Player)
    fun play(c: ChannelEntity) {
        scope.launch {
            val valid = graph.sportsCatalog.visibleChannel(c) ?: return@launch
            if (valid.stableKey == current?.stableKey && valid.playlistId == current?.playlistId) fullscreen()
            else graph.player.tune(valid, graph.playlists.get(valid.playlistId)?.userAgent)
        }
    }
    fun remind(event: EventTile, c: ChannelEntity) {
        if (!event.timeValid || event.startMs <= System.currentTimeMillis() || event.board?.game?.allDay == true) return
        scope.launch {
            val valid = graph.sportsCatalog.visibleChannel(c) ?: return@launch
            val set = Reminders.toggle(context, graph.settings, valid, event.board?.let(::gameName) ?: event.name, event.startMs)
            toast = if (set) tf("Reminder set for %s", android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(event.startMs))) else t("Reminder cancelled")
        }
    }
    fun action(event: EventTile, c: ChannelEntity) {
        if (event.archive && event.guide != null) {
            val p = event.guide.programme
            scope.launch {
                val latest = graph.settings.settings.first()
                val valid = if (latest.activePlaylistId == c.playlistId)
                    graph.sportsCatalog.archiveChannel(c.playlistId, c, event.guide, latest.catchupGuess) else null
                val playlist = valid?.let { graph.playlists.get(it.playlistId) }?.takeIf { it.enabled }
                if (valid != null && playlist != null && graph.player.playCatchup(valid, playlist, p.title, p.startMs, p.stopMs)) fullscreen()
                else toast = t("Archive is no longer available")
            }
        } else if (event.playable(System.currentTimeMillis())) play(c)
        else if (event.state == GameState.PRE) remind(event, c)
    }
    fun multi(event: EventTile) {
        val c = event.channels.firstOrNull() ?: return
        if (!event.playable(System.currentTimeMillis())) return
        scope.launch {
            val valid = graph.sportsCatalog.visibleChannel(c) ?: return@launch
            graph.multiViewExtra.value = valid
            nav.push(Screen.MultiView)
        }
    }
    fun follow(event: EventTile, side: Side) {
        val game = event.board?.game ?: return
        scope.launch {
            toast = if (graph.scores.toggleFollow(game, side)) tf("Following %s", SportsDisplayNames.team(game.league, side)) else tf("No longer following %s", SportsDisplayNames.team(game.league, side))
        }
    }
    LaunchedEffect(focusedEvent, detailKey, settings.sportsPreview, screenActive, menu, drawerOpen, showsMode) {
        if (!settings.sportsPreview || !screenActive || detailKey != null || menu != null || drawerOpen) return@LaunchedEffect
        val event = all.firstOrNull { it.key == focusedEvent && it.state == GameState.LIVE && sportsModeMatches(it, showsMode) } ?: return@LaunchedEffect
        val c = event.channels.firstOrNull() ?: return@LaunchedEffect
        delay(1500)
        if (c.stableKey != current?.stableKey || c.playlistId != current?.playlistId) {
            val valid = graph.sportsCatalog.visibleChannel(c) ?: return@LaunchedEffect
            graph.player.tune(valid, graph.playlists.get(valid.playlistId)?.userAgent)
        }
    }
    BackHandler(enabled = screenActive && detailKey != null && !drawerOpen) { closeDetail() }
    BackHandler(enabled = screenActive && drawerOpen) { closeDrawer() }
    Box(Modifier.fillMaxSize()) {
        // Keep the boundary handler separate from the focusRestorer, like the library rows.
        Box(Modifier.fillMaxSize().focusProperties {
            onEnter = { if (drawerOpen) cancelFocusChange() }
            onExit = {
                if (tv && !drawerOpen && !queryFocused && screenActive && !calendarOpen && menu == null &&
                    requestedFocusDirection == FocusDirection.Left) {
                    cancelFocusChange()
                    openDrawer()
                }
            }
        }.focusGroup()) {
        Column(Modifier.fillMaxSize().backgroundWithHole(Tokens.Background, { videoRect.takeIf { current != null } })
            .imePadding().testTag("sports_screen").onPreviewKeyEvent {
                if (drawerOpen) return@onPreviewKeyEvent true
                if (it.type == KeyEventType.KeyDown && menu == null) { interacted = true; restoring = false }
                // A failed directional search at the very left edge never calls onExit.
                if (tv && screenActive && !queryFocused && !calendarOpen && menu == null &&
                    it.type == KeyEventType.KeyDown && it.key == Key.DirectionLeft) {
                    // Compose's spatial search can jump diagonally to the Search
                    // chip instead of recognizing the left edge of the match grid.
                    val gridEdge = focusedEvent?.let { key ->
                        grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.column == 0
                    } == true
                    if (gridEdge || edgeControl != null) openDrawer()
                    else if (!focusManager.moveFocus(FocusDirection.Left)) openDrawer()
                    true
                } else false
            }.focusRequester(contentFocus).focusRestorer().focusGroup().padding(horizontal = Tokens.SafeMargin, vertical = if (detailKey == null) 12.dp else Tokens.SafeMargin),
            verticalArrangement = Arrangement.spacedBy(if (detailKey == null) 7.dp else 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (detailKey == null) {
                    SportsHomeHero(Modifier.weight(1f), showSearch, query, { query = it },
                        onSearch = { showSearch = !showSearch; if (!showSearch) { query = ""; queryFocused = false } },
                        onSettings = { nav.push(Screen.Settings) },
                        onQueryFocus = { queryFocused = it },
                        searchModifier = Modifier.menuEdge("search"), showsMode = showsMode, onMode = ::switchMode)
                } else Column(Modifier.weight(1f)) {
                    Text(t("Sports"), style = TextStyle(color = Tokens.Text, fontSize = Tokens.TitleSize, fontWeight = FontWeight.SemiBold))
                }
                if (!phone && current != null) {
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val previewWidth = if (detailKey != null) 176.dp else 170.dp
                        FocusSurface(onClick = ::fullscreen, modifier = Modifier.width(previewWidth).aspectRatio(16f / 9f).testTag("search_video_full"),
                            container = Color.Transparent, focusedContainer = Color.Transparent, scale = 1f) {
                            VideoSlot(DisplayMode.FIT, 100, Modifier.fillMaxSize().testTag("search_video")) { videoRect = it }
                        }
                        Text(current?.name.orEmpty(), modifier = Modifier.width(previewWidth).testTag("search_video_channel"),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
                    }
                }
            }
            if (phone && current != null) VideoSlot(DisplayMode.FIT, 100, Modifier.fillMaxWidth().heightIn(max = if (detailKey == null) 120.dp else 180.dp)
                .aspectRatio(16f / 9f).testTag("search_video")) { videoRect = it }
            if (detailKey != null) {
                if (detail == null) {
                    ActionButton(t("Back"), ::closeDetail, tag = "sports_detail_back")
                    SportsCaption(t(if (loading) "Loading…" else "This event is no longer available."))
                } else key(detail.key) {
                    SportsEventPage(detail, hidden(detail), Modifier.weight(1f), playlists.firstOrNull { it.id == pid }?.name.orEmpty(),
                        onBack = ::closeDetail, onAction = { action(detail, it) }, onReveal = { reveal(detail) },
                        onMulti = { multi(detail) }, onFollow = { follow(detail, it) })
                }
            } else {
                fun resetScroll() { if (cells.isNotEmpty()) scope.launch { grid.scrollToItem(0) } }
                if (!showsMode) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    sportFilters.forEach { (id, label) ->
                        HomeChip(t(label), sport == id, "sports_filter_${id.ifEmpty { "all" }}", sportIcon(id),
                            if (id.isEmpty()) Modifier.menuEdge("sports_filter_all") else Modifier) {
                            sport = id; favoriteKey = null; resetScroll()
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    SportsDay.entries.forEach { d ->
                        HomeChip(d.label, d.offset == day && !archiveOnly, "sports_day_${d.name.lowercase()}", if (d == SportsDay.TODAY) Icons.Rounded.CalendarToday else null,
                            (if (d == SportsDay.TODAY) Modifier.focusRequester(todayFocus) else Modifier)
                                .then(if (d == SportsDay.entries.first()) Modifier.menuEdge("first_day") else Modifier)) {
                            selectedDay = d.offset; archiveOnly = false; resetScroll()
                        }
                    }
                    HomeChip(t("Sports calendar") + " · " + SportsCalendar.label(anchorDate, day), day !in -1..1 && !archiveOnly,
                        "sports_calendar", Icons.Rounded.CalendarToday) { calendarOpen = true }
                    HomeChip(if (settings.sportsPastDays == 7) t("Sports archive (7 days)") else
                        t("Sports archive") + " (" + settings.sportsPastDays + " " + t("days") + ")", archiveOnly, "sports_filter_archive", Icons.Rounded.History) {
                        archiveOnly = !archiveOnly; liveOnly = false; upcomingOnly = false; favoritesOnly = false
                        favoriteKey = null; selectedDay = 0; resetScroll()
                    }
                    HomeChip("LIVE", liveOnly, "sports_filter_live", Icons.Rounded.LiveTv,
                        Modifier) {
                        archiveOnly = false; liveOnly = !liveOnly; if (liveOnly) upcomingOnly = false; resetScroll()
                    }
                    HomeChip(t("On your channels"), availableOnly, "sports_filter_available", Icons.Rounded.Tv) { availableOnly = !availableOnly; resetScroll() }
                    if (!showsMode && settings.sportsScores) HomeChip(t("Favorites"), favoritesOnly || selectedTeam != null, "sports_filter_favorites", Icons.Rounded.Star) {
                        archiveOnly = false; favoritesOnly = !(favoritesOnly || selectedTeam != null); favoriteKey = null; resetScroll()
                    }
                    HomeChip(t("Starting soon"), upcomingOnly, "sports_filter_upcoming", Icons.Rounded.Schedule) {
                        archiveOnly = false; upcomingOnly = !upcomingOnly; if (upcomingOnly) liveOnly = false; resetScroll()
                    }
                    if (!showsMode) HomeChip(t("Hide finished games"), hideFinished, "sports_filter_finished") { hideFinished = !hideFinished; resetScroll() }
                }
                if (!showsMode && !settings.sportsScores) Text(t("For scores and every game of your leagues, turn on Settings → Sports."),
                    modifier = Modifier.testTag("sports_scores_hint"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
                // Keep one status slot so the grid does not move up/down every refresh.
                Box(Modifier.fillMaxWidth().heightIn(min = 20.dp)) {
                    when {
                        !showsMode && boardProblem -> Text(t("Scores couldn't be updated. Showing the last ones."),
                            modifier = Modifier.testTag("sports_scores_error"), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = Tokens.Danger, fontSize = Tokens.CaptionSize))
                        guideProblem -> SportsCaption(t("TV guide could not be loaded"))
                        loading && filtered.isEmpty() -> SportsCaption(t("Loading…"))
                        snapshot?.complete == false -> SportsCaption(t("Updating sports catalogue"))
                        !loading && filtered.isEmpty() -> Text(t(if (showsMode) "No shows match these filters." else "No games match these filters."), modifier = Modifier.testTag("sports_day_empty"),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
                    }
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val columns = if (maxWidth >= 740.dp && !phone) 4 else if (maxWidth >= 400.dp) 2 else 1
                    LazyVerticalGrid(columns = GridCells.Fixed(columns), state = grid,
                        modifier = Modifier.fillMaxSize().testTag("sports_grid"),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        cells.forEach { cell ->
                            if (cell.heading != null) item(key = cell.key, span = { GridItemSpan(maxLineSpan) }) {
                                HomeSectionHeading(t(cell.heading))
                            } else if (cell.favoriteRow) item(key = cell.key, span = { GridItemSpan(maxLineSpan) }) {
                                LazyRow(Modifier.fillMaxWidth().testTag("sports_favorite_teams"),
                                    contentPadding = PaddingValues(3.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                    items(favorites, key = { it.key }) { favorite ->
                                        FavoriteTeamCard(favorite, favorite.key == favoriteKey,
                                            if (favorite.key == favorites.firstOrNull()?.key) Modifier.menuEdge("first_favorite") else Modifier) {
                                            favoriteKey = if (favoriteKey == favorite.key) null else favorite.key
                                            favoritesOnly = false; sport = ""; query = ""
                                        }
                                    }
                                }
                            } else cell.event?.let { event ->
                                item(key = cell.key, span = { GridItemSpan(if (cell.featured) (if (columns == 4) 2 else maxLineSpan) else 1) }) {
                                    HomeMatchCard(event, hidden(event), cell.featured,
                                        (if (restoreKey == event.key) Modifier.focusRequester(restoreFocus) else Modifier)
                                            .onFocusChanged {
                                                if (it.isFocused) { selectedKey = event.key; focusedEvent = event.key; restoring = false }
                                                else if (focusedEvent == event.key) focusedEvent = null
                                            }.testTag(event.tag),
                                        onOk = { open(event) }, onHold = { selectedKey = event.key; menuSelection = event.key })
                                }
                            }
                        }
                    }
                }
            }
        }
        }
        toast?.let {
            Text(it, Modifier.align(Alignment.BottomCenter).padding(24.dp).background(Tokens.Raised, Tokens.PillShape).padding(12.dp).testTag("search_toast"),
                style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.BodySize))
        }
        if (drawerOpen) {
            val kids by graph.profiles.kidsOn.collectAsStateWithLifecycle(false)
            val profiles by graph.profiles.observe().collectAsStateWithLifecycle(emptyList())
            fun go(target: Screen) {
                closeDrawer()
                if (target == nav.previous) nav.back() else nav.push(target)
            }
            Box(Modifier.fillMaxSize().background(Tokens.Scrim)
                .focusProperties { onExit = { cancelFocusChange() } }.focusGroup()
                .testTag("sports_drawer")) {
                NavRail(
                    onSearch = { go(Screen.Search) },
                    onTv = { GuideLaunch.menuOnLibrary = false; go(Screen.Guide) },
                    onSettings = { go(Screen.Settings) },
                    onLibrary = if (!kids && LibrarySources.eligible(playlists, false).isNotEmpty()) ({ go(Screen.Library) }) else null,
                    onSeries = if (!kids && LibrarySources.eligible(playlists, true).isNotEmpty()) ({ go(Screen.SeriesLibrary) }) else null,
                    onRecordings = { go(Screen.Recordings) },
                    onSports = ::closeDrawer,
                    profileName = if (settings.profiles) profiles.firstOrNull { it.id == settings.activeProfileId }?.name ?: t("Profiles") else null,
                    onProfile = { closeDrawer(); graph.askProfile.value = true },
                    here = RailItem.SPORTS,
                    focusFirst = RailItem.SPORTS,
                    onRight = ::closeDrawer,
                )
            }
        }
    }
    if (calendarOpen) {
        ChoiceDialog(t("Sports calendar"), (-cardKey.pastDays..cardKey.futureDays).map { offset ->
            Choice(SportsCalendar.label(anchorDate, offset), offset == day && !archiveOnly) {
                selectedDay = offset; archiveOnly = false; calendarOpen = false
                if (cells.isNotEmpty()) scope.launch { grid.scrollToItem(0) }
            }
        }, tag = "sports_calendar_dialog", onDismiss = { calendarOpen = false })
        BackHandler(enabled = screenActive) { calendarOpen = false }
    }
    menu?.let { event ->
        val game = event.board
        fun close() { menuSelection = null; restore() }
        ChoiceDialog(game?.let(::gameName) ?: event.name,
            (if (hidden(event)) listOf(Choice(t("Show score"), false) { reveal(event); close() }) else emptyList()) +
                game?.let { sides(it).filter { s -> s.id != null }.map { s ->
                    Choice(if (s.id in it.followed) tf("Unfollow %s", SportsDisplayNames.team(it.league.id, s)) else tf("Follow %s", SportsDisplayNames.team(it.league.id, s)), false) { close(); follow(event, s) }
                } }.orEmpty() +
                listOf(Choice(t("Game details"), false) { menuSelection = null; open(event) }) +
                (if (event.playable(System.currentTimeMillis()) && event.channels.isNotEmpty())
                    listOf(Choice(t("Watch in multi-view"), false) { close(); multi(event) }) else emptyList()),
            tag = "sports_game_menu", onDismiss = ::close)
        BackHandler(enabled = screenActive) { close() }
    }
}

@Composable
private fun SportChip(label: String, selected: Boolean, tag: String, modifier: Modifier = Modifier, click: () -> Unit) {
    FocusSurface(onClick = click, modifier = modifier.testTag(tag), shape = Tokens.PillShape,
        container = if (selected) Tokens.Selected else Tokens.Surface, scale = 1f) {
        Text(label, Modifier.padding(horizontal = 14.dp, vertical = 7.dp), maxLines = 1,
            style = TextStyle(color = if (selected) Tokens.Cyan else Tokens.Text, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.SemiBold))
    }
}

@Composable
private fun SportsCaption(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
}

@Composable
private fun eventStatus(event: EventTile, hidden: Boolean): String {
    val game = event.board?.game
    if (event.archive) return t("Catch-up") + " · " + formatTime(event.startMs)
    if (event.guide != null && event.state == GameState.LIVE) {
        val subtitle = event.guide.programme.subtitle
        return t(when {
            event.knownReplay -> "Replay"
            event.guideArt?.previousGameId != null && !SportsArtwork.explicitlyLive(event.name, subtitle) -> "Possible replay"
            else -> "On air"
        })
    }
    return when (event.state) {
        GameState.LIVE -> if (hidden) t("Live") else game?.status ?: t("Live")
        GameState.POST -> if (hidden) t("Score hidden") else game?.status ?: t("Finished")
        GameState.PRE -> if (event.timeValid) {
            if (game?.allDay == true) app.tiviate.ui.guide.dayLabel(event.startMs, System.currentTimeMillis())
            else if (event.section == "My teams") app.tiviate.ui.guide.dayLabel(event.startMs, System.currentTimeMillis()) + " " + formatTime(event.startMs)
            else formatTime(event.startMs)
        } else game?.status ?: "TBD"
    }
}

@Composable
private fun TeamBadge(side: Side, size: androidx.compose.ui.unit.Dp) {
    val context = LocalContext.current
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        val url = side.logoUrl
        var failed by remember(url) { mutableStateOf(false) }
        var loaded by remember(url) { mutableStateOf(false) }
        if (!loaded || failed || url == null) {
            Box(Modifier.fillMaxSize().background(Tokens.Raised, Tokens.SmallShape), contentAlignment = Alignment.Center) {
                Text(side.short.take(3).uppercase(), style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Bold))
            }
        }
        if (url != null && !failed) AsyncImage(
            model = remember(url, context) { ImageRequest.Builder(context).data(url).diskCachePolicy(CachePolicy.ENABLED).build() },
            contentDescription = null, modifier = Modifier.fillMaxSize().padding(1.dp), contentScale = ContentScale.Fit,
            onSuccess = { loaded = true; SportsDiagnostics.info("club logo loaded") },
            onError = { failed = true; SportsDiagnostics.info("club logo failed") })
    }
}

@Composable
private fun LeagueBadge(url: String?, sport: String, size: androidx.compose.ui.unit.Dp) {
    val context = LocalContext.current
    var failed by remember(url) { mutableStateOf(false) }
    var loaded by remember(url) { mutableStateOf(false) }
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        if (!loaded || failed || url == null)
            Icon(sportIcon(sport.ifEmpty { "other" }), null, tint = Tokens.TextSecondary, modifier = Modifier.fillMaxSize())
        if (url != null && !failed) AsyncImage(
            model = remember(url, context) { ImageRequest.Builder(context).data(url).diskCachePolicy(CachePolicy.ENABLED).build() },
            contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
            onSuccess = { loaded = true; SportsDiagnostics.info("league logo loaded") },
            onError = { failed = true; SportsDiagnostics.info("league logo failed") })
    }
}

@Composable
private fun TeamBlock(side: Side, league: String, large: Boolean, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        TeamBadge(side, if (large) 56.dp else 42.dp)
        Text(SportsDisplayNames.team(league, side, short = !large), maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            style = TextStyle(color = Tokens.Text, fontSize = if (large) Tokens.HeadingSize else Tokens.CaptionSize, fontWeight = FontWeight.Medium))
    }
}

private fun eventLeague(event: EventTile) = event.board?.league ?: (event.guideArt?.league ?: event.guide?.leagueId)?.let { Leagues.byId(it) }
private fun eventCompetitionName(event: EventTile, language: String = I18n.current): String? =
    if (event.guide?.isShow == true) {
        if (language == "ru") "Передачи и обзоры" else "Sports shows and highlights"
    } else eventLeague(event)?.let { SportsDisplayNames.league(it, language) } ?: event.guideCompetition?.name(language)
private fun eventTeamLeague(event: EventTile): String = eventLeague(event)?.id ?: event.guideArt?.league.orEmpty()

@Composable
private fun MatchHeader(event: EventTile, hidden: Boolean, large: Boolean = false) {
    val board = event.board
    val sides = event.displayTeams
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(listOfNotNull(eventCompetitionName(event),
            eventStatus(event, hidden)).joinToString(" · "),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = if (event.state == GameState.LIVE) Tokens.Live else Tokens.Cyan, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.SemiBold))
        if (sides.size == 2) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TeamBlock(sides[0], eventTeamLeague(event), large, Modifier.weight(1f))
                val score = if (hidden || event.state == GameState.PRE || board == null) "VS" else
                    listOf(sides[0].score ?: "–", sides[1].score ?: "–").joinToString(" : ")
                Text(score, style = TextStyle(color = Tokens.Text, fontSize = if (large) 32.sp else 20.sp, fontWeight = FontWeight.Bold))
                TeamBlock(sides[1], eventTeamLeague(event), large, Modifier.weight(1f))
            }
        } else {
            event.guide?.channels?.firstOrNull()?.let { c ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChannelLogo(c, 32.dp)
                    SportsCaption(c.name)
                }
            }
            Text(board?.game?.let(::eventName) ?: event.name, maxLines = if (large) 4 else 3, overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = Tokens.Text, fontSize = if (large) Tokens.TitleSize else Tokens.BodySize, fontWeight = FontWeight.Medium))
        }
    }
}

/** Static, cheap stadium-inspired artwork: no full-screen bitmap, blur, animation or GPU shadow. */
@Composable
private fun Modifier.sportsAtmosphere(sport: String = ""): Modifier {
    val accent = Tokens.Cyan
    val tint = when (sport) {
        "soccer" -> Color(0xFF167456)
        "hockey" -> Color(0xFF216A9B)
        else -> accent
    }
    return drawBehind {
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, tint.copy(alpha = .14f), Color.Transparent)))
        clipRect {
            drawArc(tint.copy(alpha = .18f), 196f, 142f, false,
                topLeft = Offset(size.width * .15f, -size.height * .76f),
                size = Size(size.width * 1.18f, size.height * 1.65f), style = Stroke(width = 1.5.dp.toPx()))
            drawArc(accent.copy(alpha = .18f), 198f, 143f, false,
                topLeft = Offset(size.width * .12f, -size.height * .69f),
                size = Size(size.width * 1.20f, size.height * 1.65f), style = Stroke(width = 1.dp.toPx()))
            drawLine(tint.copy(alpha = .20f), Offset(size.width * .04f, size.height * .97f),
                Offset(size.width * .94f, size.height * .97f), 1.dp.toPx())
        }
    }
}

@Composable
private fun SportsHomeHero(modifier: Modifier, search: Boolean, query: String, onQuery: (String) -> Unit, onSearch: () -> Unit, onSettings: () -> Unit, onQueryFocus: (Boolean) -> Unit, searchModifier: Modifier, showsMode: Boolean, onMode: (Boolean) -> Unit) {
    Column(modifier.sportsAtmosphere().padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(t("Sports"), style = TextStyle(color = Tokens.Text, fontSize = 30.sp, fontWeight = FontWeight.Bold))
        Text(t("Live broadcasts, scores and favorite teams"), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            HomeChip(t("Search"), search, "sports_search", Icons.Rounded.Search, modifier = searchModifier, click = onSearch)
            HomeChip(t("Settings"), false, "sports_settings", Icons.Rounded.Settings, click = onSettings)
            HomeChip(t("Matches"), !showsMode, "sports_mode_matches", Icons.Rounded.Sports) { onMode(false) }
            HomeChip(t("Sports shows and highlights"), showsMode, "sports_mode_shows", Icons.Rounded.LiveTv) { onMode(true) }
        }
        if (search) TvTextField(t(if (showsMode) "Search shows" else "Search games"), query, onQuery, Modifier.fillMaxWidth().onFocusChanged { onQueryFocus(it.hasFocus) },
            tag = "sports_query", keyboardType = KeyboardType.Text, clearable = true)
    }
}

@Composable
private fun HomeChip(label: String, selected: Boolean, tag: String, icon: ImageVector? = null,
    modifier: Modifier = Modifier, click: () -> Unit) {
    val accent = Tokens.Cyan
    val fg = if (selected) accent else Tokens.Text
    FocusSurface(onClick = click, modifier = modifier.testTag(tag), shape = Tokens.PillShape,
        container = if (selected) Tokens.Selected else Tokens.Raised, scale = 1f) {
        Row(Modifier.border(1.dp, if (selected) accent.copy(alpha = .62f) else Tokens.Outline, Tokens.PillShape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            icon?.let { Icon(it, contentDescription = null, tint = fg, modifier = Modifier.size(15.dp)) }
            Text(label, maxLines = 1, style = TextStyle(color = fg, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.SemiBold))
        }
    }
}

@Composable
private fun HomeSectionHeading(label: String) {
    Row(Modifier.padding(top = 1.dp, bottom = 1.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.width(3.dp).height(16.dp).background(Tokens.Cyan, Tokens.PillShape))
        Text(label, style = TextStyle(color = Tokens.Text, fontSize = Tokens.HeadingSize, fontWeight = FontWeight.Bold))
    }
}

@Composable
private fun FavoriteTeamCard(favorite: FavoriteTile, selected: Boolean, modifier: Modifier = Modifier, click: () -> Unit) {
    val league = Leagues.byId(favorite.team.league)
    val sport = favorite.team.league.substringBefore('/')
    val side = favorite.side ?: Side(favorite.team.teamId, favorite.team.name, favorite.team.name, emptyList(), null, false)
    FocusSurface(onClick = click, modifier = modifier.width(178.dp).testTag("sports_favorite_${favorite.key}"),
        container = if (selected) Tokens.Selected else Tokens.Surface, scale = 1f) {
        Row(Modifier.fillMaxWidth().height(47.dp).border(1.dp, if (selected) Tokens.Cyan else Tokens.Outline, Tokens.Shape)
            .padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            TeamBadge(side, 31.dp)
            Column(Modifier.weight(1f)) {
                Text(SportsDisplayNames.team(favorite.team.league, side), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = Tokens.Text, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Bold))
                SportsCaption(t(sportFilters.firstOrNull { it.first == sport }?.second ?: league?.name ?: "Sports"))
            }
            Icon(Icons.Rounded.Star, contentDescription = null, tint = Tokens.Cyan, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun HomeMatchCard(event: EventTile, hidden: Boolean, featured: Boolean, modifier: Modifier, onOk: () -> Unit, onHold: () -> Unit) {
    val g = event.board
    val teams = event.displayTeams
    val live = event.state == GameState.LIVE && g != null
    val status = eventStatus(event, hidden)
    val league = eventCompetitionName(event) ?: t(sportFilters.firstOrNull { it.first == event.sport && it.first.isNotEmpty() }?.second ?: "TV guide")
    val channel = g?.channels?.firstOrNull()
    val broadcaster = when {
        channel != null -> channelLabel(channel) + if (event.channels.size > 1) " +${event.channels.size - 1}" else ""
        event.channels.isNotEmpty() -> event.channels.first().name
        else -> t("Not on your channels")
    }
    FocusSurface(onClick = onOk, onLongClick = onHold, modifier = modifier.fillMaxWidth(), scale = 1.015f) {
        Column(Modifier.fillMaxWidth().heightIn(min = if (featured) 132.dp else 104.dp)
            .border(1.dp, Tokens.Outline, Tokens.Shape).sportsAtmosphere(event.sport).padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LeagueBadge(event.leagueLogo, event.guideCompetition?.sport ?: event.sport, if (featured) 20.dp else 15.dp)
                Text(league, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Medium))
                if (live) {
                    Text("LIVE", Modifier.background(Color(0xFFB91C36), Tokens.SmallShape).padding(horizontal = 6.dp, vertical = 2.dp),
                        style = TextStyle(color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold))
                    if (!hidden && status != t("Live")) Text(status, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = Tokens.Text, fontSize = Tokens.CaptionSize))
                } else Text(status,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.CaptionSize))
            }
            if (teams.size == 2 && featured) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    FeaturedTeam(teams[0], eventTeamLeague(event), Modifier.weight(1f), false)
                    val score = if (hidden) "– : –" else if (event.state == GameState.PRE || g == null) "VS"
                        else listOf(teams[0].score ?: "–", teams[1].score ?: "–").joinToString(" : ")
                    Text(score, Modifier.background(Tokens.Raised, Tokens.SmallShape).padding(horizontal = 9.dp, vertical = 5.dp),
                        style = TextStyle(color = Tokens.Text, fontSize = 23.sp, fontWeight = FontWeight.Bold))
                    FeaturedTeam(teams[1], eventTeamLeague(event), Modifier.weight(1f), true)
                }
            } else if (teams.size == 2) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TeamBadge(teams[0], 24.dp); TeamBadge(teams[1], 24.dp)
                    val title = if (event.state == GameState.POST && !event.archive && !hidden)
                        "${SportsDisplayNames.team(eventTeamLeague(event), teams[0], short = true)} ${teams[0].score ?: "–"} : ${teams[1].score ?: "–"} ${SportsDisplayNames.team(eventTeamLeague(event), teams[1], short = true)}"
                        else "${SportsDisplayNames.team(eventTeamLeague(event), teams[0], short = true)} — ${SportsDisplayNames.team(eventTeamLeague(event), teams[1], short = true)}"
                    Text(title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = Tokens.Text, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Bold))
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    event.guide?.channels?.firstOrNull()?.let { ChannelLogo(it, if (featured) 38.dp else 28.dp) }
                    Text(g?.game?.let(::eventName) ?: event.name, Modifier.weight(1f), maxLines = if (featured) 3 else 2,
                        overflow = TextOverflow.Ellipsis, style = TextStyle(color = Tokens.Text,
                            fontSize = if (featured) Tokens.BodySize else Tokens.CaptionSize, fontWeight = FontWeight.SemiBold))
                }
            }
            if (event.state != GameState.POST || event.archive) {
                Text(broadcaster, Modifier.background(Tokens.Raised, Tokens.PillShape).padding(horizontal = 7.dp, vertical = 3.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(
                        color = if (event.channels.isNotEmpty()) Tokens.Cyan else Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
            }
        }
    }
}

@Composable
private fun FeaturedTeam(side: Side, league: String, modifier: Modifier, reverse: Boolean) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!reverse) TeamBadge(side, 54.dp)
        Text(SportsDisplayNames.team(league, side, short = true), Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
            textAlign = if (reverse) TextAlign.End else TextAlign.Start,
            style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize, fontWeight = FontWeight.Bold))
        if (reverse) TeamBadge(side, 54.dp)
    }
}

/** Full event page; data stays in memory and summary is fetched only when a statistics tab is opened. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SportsEventPage(event: EventTile, hidden: Boolean, modifier: Modifier, source: String,
    onBack: () -> Unit, onAction: (ChannelEntity) -> Unit, onReveal: () -> Unit, onMulti: () -> Unit, onFollow: (Side) -> Unit) {
    val graph = LocalGraph.current
    var tab by rememberSaveable { mutableStateOf("Channels") }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusSoon(first) }
    val game = event.board
    val playable = event.playable(System.currentTimeMillis())
    val canAct = event.archive || event.state != GameState.POST && (playable || (event.timeValid && event.startMs > System.currentTimeMillis()))
    val best = event.channels.firstOrNull()
    var details by remember(event.key) { mutableStateOf<GameDetails?>(null) }
    LaunchedEffect(tab, event.key) {
        if (tab != "Channels" && details == null && game != null)
            details = graph.scores.details(game.game) ?: GameDetails()
    }
    Column(modifier.fillMaxWidth().testTag("sports_event_page"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.fillMaxWidth().background(Tokens.Surface, Tokens.Shape).padding(14.dp)) { MatchHeader(event, hidden, large = true) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton(t("Back"), onBack, Modifier.focusRequester(first), tag = "sports_detail_back")
            if (best != null && canAct) ActionButton(t(if (event.archive) "Watch from beginning" else if (playable) "Watch" else "Reminder"), { onAction(best) }, primary = true, tag = "sports_detail_watch")
            if (best != null && playable) ActionButton(t("Watch in multi-view"), onMulti, tag = "sports_detail_multiview")
            if (hidden) ActionButton(t("Show score"), onReveal, tag = "sports_detail_reveal")
            game?.let { g -> sides(g).filter { it.id != null }.forEach { side ->
                ActionButton(if (side.id in g.followed) tf("Unfollow %s", SportsDisplayNames.team(g.league.id, side)) else tf("Follow %s", SportsDisplayNames.team(g.league.id, side)), { onFollow(side) })
            } }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val tabs = if (game == null || (game.game.id.startsWith("matchtv:") || game.game.id.startsWith("championat:") || game.game.id.startsWith("nhl:"))) listOf("Channels") else listOf("Channels", "Moments", "Line-ups", "Recent form", "Table")
            tabs.forEach { item -> SportChip(t(item), item == tab, "sports_detail_tab_${item.lowercase().replace(' ', '_')}") { tab = item } }
        }
        if (tab == "Channels") {
            if (event.channels.isEmpty()) SportsCaption(t("Not on your channels"))
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("sports_event_channels"), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(6.dp)) {
                items(event.channels.size, key = { i -> "${event.channels[i].playlistId}:${event.channels[i].id}" }) { i ->
                    val c = event.channels[i]
                    FocusSurface(onClick = { if (canAct) onAction(c) }, modifier = Modifier.fillMaxWidth().testTag("sports_detail_channel_$i"), scale = 1f) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            ChannelLogo(c, 40.dp)
                            Column(Modifier.weight(1f)) {
                                Text(game?.channels?.getOrNull(i)?.let(::channelLabel) ?: c.name,
                                    style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize, fontWeight = FontWeight.Medium))
                                if (source.isNotBlank()) SportsCaption(source)
                            }
                            if (canAct) SportsCaption(t(if (event.archive) "Watch from beginning" else if (playable) "Watch" else "Reminder"))
                        }
                    }
                }
            }
        } else {
            val d = details
            val lines = if (d == null) emptyList() else when (tab) {
                "Moments" -> if (hidden) emptyList() else d.moments.map { listOf(it.clock, t(it.kind), it.text).filter(String::isNotBlank).joinToString(" · ") }
                "Line-ups" -> d.lineUps.map { (team, players) -> "$team: ${players.joinToString(", ")}" }
                "Recent form" -> d.form.map { (team, results) -> "$team: $results" }
                "Table" -> if (hidden) emptyList() else d.table.map { tf("%d. %s · %d played · %d pts", it.position, it.team, it.played, it.points) }
                else -> emptyList()
            }
            when {
                hidden && tab in listOf("Moments", "Table") -> SportsCaption(t("Score hidden: the moments and the table are left out."))
                d == null -> SportsCaption(t("Loading…"))
                lines.isEmpty() -> SportsCaption(t("No details for this game yet."))
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(lines.size) { i ->
                    FocusSurface(onClick = {}, modifier = Modifier.fillMaxWidth().testTag("game_details_$i"), scale = 1f) {
                        Text(lines[i], Modifier.padding(12.dp), style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize))
                    }
                }
            }
        }
    }
}
