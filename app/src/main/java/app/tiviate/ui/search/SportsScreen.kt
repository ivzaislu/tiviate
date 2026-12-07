package app.tiviate.ui.search

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Side
import app.tiviate.data.*
import app.tiviate.data.db.ChannelEntity
import app.tiviate.ui.LocalGraph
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
import app.tiviate.ui.t
import app.tiviate.ui.tf
import app.tiviate.ui.theme.Tokens
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class EventTile(
    val key: String, val section: String, val sport: String, val state: GameState,
    val board: BoardGame? = null, val guide: SportsGame? = null, val guideIndex: Int = 0,
) {
    val channels: List<ChannelEntity> get() = board?.channels?.map { it.channel } ?: guide?.channels.orEmpty()
    val startMs: Long get() = board?.game?.startMs ?: guide!!.programme.startMs
    val timeValid: Boolean get() = board?.game?.timeValid ?: true
    val name: String get() = board?.game?.title ?: guide!!.programme.title
    val tag: String get() = board?.let { if (section == "My teams") "sports_mine_${it.game.id}" else "sports_game_${it.game.id}" }
        ?: if (state == GameState.LIVE) "sports_now_$guideIndex" else "sports_later_$guideIndex"
    fun playable(now: Long): Boolean {
        if (guide != null && now >= guide.programme.stopMs) return false
        return state == GameState.LIVE || (state == GameState.PRE && timeValid &&
            (board?.game?.allDay == true || startMs - now <= (if (guide != null) 0L else 10 * 60_000L)))
    }
}

private fun boardTile(game: BoardGame, section: String) = EventTile(
    "game:${game.game.league}:${game.game.id}", section, game.game.league.substringBefore('/'), game.game.state, board = game,
)

private fun guideSport(game: SportsGame): String {
    val name = (game.programme.title + " " + game.programme.category.orEmpty()).lowercase()
    return when {
        listOf("хоккей", "кхл", "hockey", "nhl", "khl").any { it in name } -> "hockey"
        listOf("баскетбол", "basketball", "nba").any { it in name } -> "basketball"
        listOf("формула", "formula 1", "f1", "nascar").any { it in name } -> "racing"
        listOf("теннис", "tennis", "atp", "wta").any { it in name } -> "tennis"
        listOf("футбол", "soccer", "bundesliga", "рпл", "premier league", "champions league").any { it in name } -> "soccer"
        else -> ""
    }
}

private data class SportsCell(val key: String, val heading: String? = null, val event: EventTile? = null)

private fun events(board: SportsBoard?, guide: SportsNow?, day: SportsDay): List<EventTile> {
    val result = ArrayList<EventTile>()
    val seen = HashSet<String>()
    fun add(tile: EventTile) { if (seen.add(tile.key)) result += tile }
    board?.mine.orEmpty().forEach { add(boardTile(it, "My teams")) }
    val leagueGames = board?.leagues.orEmpty().flatMap { it.second }
    leagueGames.filter { it.game.state == GameState.LIVE }.forEach { add(boardTile(it, "Live now")) }
    leagueGames.filter { it.game.state == GameState.PRE }.sortedBy { it.game.startMs }.forEach { add(boardTile(it, "Upcoming games")) }
    leagueGames.filter { it.game.state == GameState.POST }.sortedByDescending { it.game.startMs }.forEach { add(boardTile(it, "Finished games")) }
    if (day == SportsDay.TODAY) {
        val represented = board?.seenProgrammes.orEmpty()
        guide?.onNow.orEmpty().filter { it.programme.id !in represented }.forEachIndexed { index, g ->
            add(EventTile("guide:${g.programme.id}", "Sports on now", guideSport(g), GameState.LIVE, guide = g, guideIndex = index))
        }
        guide?.later.orEmpty().filter { it.programme.id !in represented }.forEachIndexed { index, g ->
            add(EventTile("guide:${g.programme.id}", "Sports later today", guideSport(g), GameState.PRE, guide = g, guideIndex = index))
        }
    }
    return result
}

private val sportFilters = listOf("" to "All", "soccer" to "Football", "hockey" to "Hockey", "basketball" to "Basketball",
    "racing" to "Motorsport", "tennis" to "Tennis", "football" to "American football", "baseball" to "Baseball",
    "cricket" to "Cricket", "mma" to "Fighting", "rugby" to "Rugby", "rugby-league" to "Rugby league", "golf" to "Golf")

/** Dedicated TV sports centre. SearchScreen keeps its independent phone/search implementation. */
@Composable
fun SportsScreen() {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val phone = usesBottomSheets()
    val screenActive = LocalScreenActive.current
    val settings by graph.settings.screenSettings.collectAsStateWithLifecycle(graph.settings.latest)
    val playlists by graph.playlists.playlists.collectAsStateWithLifecycle(emptyList())
    val pid = settings.activePlaylistId
    val current by graph.player.current.collectAsStateWithLifecycle()
    var videoRect by remember { mutableStateOf<Rect?>(null) }
    var dayName by rememberSaveable { mutableStateOf(SportsDay.TODAY.name) }
    val day = SportsDay.valueOf(dayName)
    var sport by rememberSaveable { mutableStateOf("") }
    var liveOnly by rememberSaveable { mutableStateOf(false) }
    var availableOnly by rememberSaveable { mutableStateOf(false) }
    var hideFinished by rememberSaveable { mutableStateOf(false) }
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var detailKey by rememberSaveable { mutableStateOf<String?>(null) }
    var revealedKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val revealed = revealedKeys.toSet()
    var reload by remember { mutableIntStateOf(0) }
    var board by remember(pid, day, settings.sportsScores, settings.sportsLeagues) { mutableStateOf<SportsBoard?>(null) }
    var guide by remember(pid) { mutableStateOf<SportsNow?>(null) }
    var boardProblem by remember(pid, day) { mutableStateOf(false) }
    var guideProblem by remember(pid) { mutableStateOf(false) }
    var toast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toast) { if (toast != null) { delay(2500); toast = null } }
    // Guide and internet scores load independently. A slow external service cannot delay local EPG cards.
    LifecycleStartEffect(pid, reload) {
        val job = scope.launch {
            while (true) {
                try { guide = pid?.let { graph.channels.sports(it) } ?: SportsNow(emptyList(), emptyList()); guideProblem = false }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { guideProblem = true }
                delay(30_000)
            }
        }
        onStopOrDispose { job.cancel() }
    }
    LifecycleStartEffect(day, Triple(pid, settings.sportsScores, settings.sportsLeagues), reload) {
        val job = scope.launch {
            if (settings.sportsScores) while (true) {
                try { board = graph.scores.board(pid, day); boardProblem = false }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { boardProblem = true }
                delay(30_000)
            }
        }
        onStopOrDispose { job.cancel() }
    }
    val all = remember(board, guide, day) { events(board, guide, day) }
    val filtered = remember(all, sport, liveOnly, availableOnly, hideFinished, query) {
        all.filter { event ->
            (sport.isEmpty() || event.sport == sport) &&
                (!liveOnly || event.state == GameState.LIVE) &&
                (!availableOnly || event.channels.isNotEmpty()) &&
                (!hideFinished || event.state != GameState.POST) &&
                (query.isBlank() || (event.name + " " + event.board?.league?.name.orEmpty() + " " +
                    event.channels.joinToString(" ") { it.name }).contains(query.trim(), ignoreCase = true))
        }
    }
    val cells = remember(filtered) {
        filtered.groupBy { it.section }.flatMap { (section, games) ->
            listOf(SportsCell("header:$section", heading = section)) + games.map { SportsCell(it.key, event = it) }
        }
    }
    val grid = rememberLazyGridState()
    val restoreFocus = remember { FocusRequester() }
    val todayFocus = remember { FocusRequester() }
    var restoring by remember { mutableStateOf(true) }
    var interacted by remember { mutableStateOf(false) }
    var focusedEvent by remember { mutableStateOf<String?>(null) }
    var retainedDetail by remember { mutableStateOf<EventTile?>(null) }
    val loading = guide == null && !guideProblem || (settings.sportsScores && board == null && !boardProblem)
    val detail = all.firstOrNull { it.key == detailKey } ?: retainedDetail?.takeIf { it.key == detailKey && loading }
    LaunchedEffect(detail) { if (detail != null) retainedDetail = detail }
    var menu by remember { mutableStateOf<EventTile?>(null) }
    val restoreKey = if (restoring && detailKey == null && !interacted) {
        selectedKey?.takeIf { key -> cells.any { it.key == key } } ?: filtered.firstOrNull()?.key
    } else null
    LaunchedEffect(restoreKey, loading, detailKey, menu) {
        if (detailKey != null || menu != null || !restoring || interacted) return@LaunchedEffect
        if (loading && selectedKey == null && settings.sportsScores) return@LaunchedEffect
        val index = cells.indexOfFirst { it.key == restoreKey && it.event != null }
        if (index >= 0) {
            if (grid.layoutInfo.visibleItemsInfo.none { it.index == index }) grid.scrollToItem(index)
            withFrameNanos { }
            focusSoon(restoreFocus)
        } else if (!loading) { restoring = false; focusSoon(todayFocus) }
    }
    fun restore() { interacted = false; restoring = true }
    fun open(event: EventTile) { selectedKey = event.key; retainedDetail = event; detailKey = event.key; focusedEvent = null }
    fun closeDetail() { detailKey = null; restore() }
    fun hidden(event: EventTile): Boolean = event.board?.let { scoreHidden(it, settings.sportsHideScores, revealed) } ?: false
    fun reveal(event: EventTile) { event.board?.game?.id?.let { if (it !in revealedKeys) revealedKeys = ArrayList(revealedKeys + it) } }
    fun fullscreen() = nav.replaceAll(Screen.Player)
    fun play(c: ChannelEntity) {
        if (c.stableKey == current?.stableKey && c.playlistId == current?.playlistId) fullscreen()
        else scope.launch { graph.player.tune(c, graph.playlists.get(c.playlistId)?.userAgent) }
    }
    fun remind(event: EventTile, c: ChannelEntity) {
        if (!event.timeValid || event.startMs <= System.currentTimeMillis() || event.board?.game?.allDay == true) return
        scope.launch {
            val set = Reminders.toggle(context, graph.settings, c, event.board?.let(::gameName) ?: event.name, event.startMs)
            toast = if (set) tf("Reminder set for %s", android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(event.startMs))) else t("Reminder cancelled")
        }
    }
    fun action(event: EventTile, c: ChannelEntity) {
        if (event.playable(System.currentTimeMillis())) play(c)
        else if (event.state == GameState.PRE) remind(event, c)
    }
    fun multi(event: EventTile) {
        val c = event.channels.firstOrNull() ?: return
        if (!event.playable(System.currentTimeMillis())) return
        graph.multiViewExtra.value = c
        nav.push(Screen.MultiView)
    }
    fun follow(event: EventTile, side: Side) {
        val game = event.board?.game ?: return
        scope.launch {
            toast = if (graph.scores.toggleFollow(game, side)) tf("Following %s", side.name) else tf("No longer following %s", side.name)
            reload++
        }
    }
    LaunchedEffect(focusedEvent, detailKey, settings.sportsPreview, screenActive, menu) {
        if (!settings.sportsPreview || !screenActive || detailKey != null || menu != null) return@LaunchedEffect
        val event = all.firstOrNull { it.key == focusedEvent && it.state == GameState.LIVE } ?: return@LaunchedEffect
        val c = event.channels.firstOrNull() ?: return@LaunchedEffect
        delay(1500)
        if (c.stableKey != current?.stableKey || c.playlistId != current?.playlistId)
            graph.player.tune(c, graph.playlists.get(c.playlistId)?.userAgent)
    }
    BackHandler(enabled = screenActive && detailKey != null) { closeDetail() }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().backgroundWithHole(Tokens.Background, { videoRect.takeIf { current != null } })
            .imePadding().testTag("sports_screen").onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && menu == null) { interacted = true; restoring = false }
                false
            }.padding(Tokens.SafeMargin), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(t("Sports"), style = TextStyle(color = Tokens.Text, fontSize = Tokens.TitleSize, fontWeight = FontWeight.SemiBold))
                    if (detailKey == null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ActionButton(t("Search"), { showSearch = !showSearch; if (!showSearch) query = "" }, tag = "sports_search")
                            ActionButton(t("Settings"), { nav.push(Screen.Settings) }, tag = "sports_settings")
                        }
                        if (showSearch) TvTextField(t("Search games"), query, { query = it }, Modifier.fillMaxWidth(),
                            tag = "sports_query", keyboardType = KeyboardType.Text, clearable = true)
                    }
                }
                if (!phone && current != null) {
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val previewWidth = if (detailKey != null) 176.dp else 240.dp
                        FocusSurface(onClick = ::fullscreen, modifier = Modifier.width(previewWidth).aspectRatio(16f / 9f).testTag("search_video_full"),
                            container = Color.Transparent, focusedContainer = Color.Transparent, scale = 1f) {
                            VideoSlot(DisplayMode.FIT, 100, Modifier.fillMaxSize().testTag("search_video")) { videoRect = it }
                        }
                        Text(current?.name.orEmpty(), modifier = Modifier.width(previewWidth).testTag("search_video_channel"),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
                    }
                }
            }
            if (phone && current != null) VideoSlot(DisplayMode.FIT, 100, Modifier.fillMaxWidth().heightIn(max = 180.dp)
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
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    sportFilters.forEach { (id, label) ->
                        SportChip(t(label), sport == id, "sports_filter_${id.ifEmpty { "all" }}") {
                            sport = id; scope.launch { grid.scrollToItem(0) }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (settings.sportsScores) SportsDay.entries.forEach { d ->
                        SportChip(d.label, d == day, "sports_day_${d.name.lowercase()}",
                            if (d == SportsDay.TODAY) Modifier.focusRequester(todayFocus) else Modifier) {
                            dayName = d.name; scope.launch { grid.scrollToItem(0) }
                        }
                    }
                    SportChip(t("Live"), liveOnly, "sports_filter_live", if (!settings.sportsScores) Modifier.focusRequester(todayFocus) else Modifier) {
                        liveOnly = !liveOnly; scope.launch { grid.scrollToItem(0) }
                    }
                    SportChip(t("On your channels"), availableOnly, "sports_filter_available") { availableOnly = !availableOnly; scope.launch { grid.scrollToItem(0) } }
                    SportChip(t("Hide finished games"), hideFinished, "sports_filter_finished") { hideFinished = !hideFinished; scope.launch { grid.scrollToItem(0) } }
                }
                if (!settings.sportsScores) Text(t("For scores and every game of your leagues, turn on Settings → Sports."),
                    modifier = Modifier.testTag("sports_scores_hint"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
                if (board?.failed == true || boardProblem) Text(t("Scores couldn't be updated. Showing the last ones."),
                    modifier = Modifier.testTag("sports_scores_error"), style = TextStyle(color = Tokens.Danger, fontSize = Tokens.CaptionSize))
                if (guideProblem) SportsCaption(t("TV guide could not be loaded"))
                if (loading) SportsCaption(t("Loading…"))
                if (!loading && filtered.isEmpty()) Text(t("No games match these filters."), modifier = Modifier.testTag("sports_day_empty"),
                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.BodySize))
                LazyVerticalGrid(columns = GridCells.Adaptive(if (phone) 220.dp else 250.dp), state = grid,
                    modifier = Modifier.weight(1f).fillMaxWidth().testTag("sports_grid"),
                    contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    cells.forEach { cell ->
                        if (cell.heading != null) item(key = cell.key, span = { GridItemSpan(maxLineSpan) }) {
                            Text(t(cell.heading), style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.HeadingSize, fontWeight = FontWeight.SemiBold))
                        } else cell.event?.let { event ->
                            item(key = cell.key) {
                                EventCard(event, hidden(event),
                                    (if (restoreKey == event.key) Modifier.focusRequester(restoreFocus) else Modifier)
                                        .onFocusChanged {
                                            if (it.isFocused) { selectedKey = event.key; focusedEvent = event.key; restoring = false }
                                            else if (focusedEvent == event.key) focusedEvent = null
                                        }.testTag(event.tag),
                                    onOk = { open(event) }, onHold = { selectedKey = event.key; menu = event })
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
    }
    menu?.let { event ->
        val game = event.board
        fun close() { menu = null; restore() }
        ChoiceDialog(game?.let(::gameName) ?: event.name,
            (if (hidden(event)) listOf(Choice(t("Show score"), false) { reveal(event); close() }) else emptyList()) +
                game?.let { sides(it).filter { s -> s.id != null }.map { s ->
                    Choice(if (s.id in it.followed) tf("Unfollow %s", s.name) else tf("Follow %s", s.name), false) { close(); follow(event, s) }
                } }.orEmpty() +
                listOf(Choice(t("Game details"), false) { menu = null; open(event) }) +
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
    Box(Modifier.size(size).background(Tokens.Raised, Tokens.SmallShape), contentAlignment = Alignment.Center) {
        val url = side.logoUrl
        if (url == null) Text(side.short.take(3).uppercase(), style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Bold))
        else {
            var failed by remember(url) { mutableStateOf(false) }
            if (failed) Text(side.short.take(3).uppercase(), style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Bold))
            else AsyncImage(
                model = remember(url, context) { ImageRequest.Builder(context).data(url).diskCachePolicy(CachePolicy.DISABLED).build() },
                contentDescription = null, modifier = Modifier.fillMaxSize().padding(3.dp), contentScale = ContentScale.Fit,
                onError = { failed = true })
        }
    }
}

@Composable
private fun TeamBlock(side: Side, large: Boolean, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        TeamBadge(side, if (large) 56.dp else 42.dp)
        Text(if (large) side.name else side.short, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            style = TextStyle(color = Tokens.Text, fontSize = if (large) Tokens.HeadingSize else Tokens.CaptionSize, fontWeight = FontWeight.Medium))
    }
}

@Composable
private fun MatchHeader(event: EventTile, hidden: Boolean, large: Boolean = false) {
    val board = event.board
    val sides = board?.let(::sides).orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(listOfNotNull(board?.league?.name?.let(::t), eventStatus(event, hidden)).joinToString(" · "),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = if (event.state == GameState.LIVE) Tokens.Live else Tokens.Cyan, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.SemiBold))
        if (sides.size == 2) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TeamBlock(sides[0], large, Modifier.weight(1f))
                val score = if (hidden || event.state == GameState.PRE) "VS" else
                    listOf(sides[0].score ?: "–", sides[1].score ?: "–").joinToString(" : ")
                Text(score, style = TextStyle(color = Tokens.Text, fontSize = if (large) 32.sp else 20.sp, fontWeight = FontWeight.Bold))
                TeamBlock(sides[1], large, Modifier.weight(1f))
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

@Composable
private fun EventCard(event: EventTile, hidden: Boolean, modifier: Modifier, onOk: () -> Unit, onHold: () -> Unit) {
    FocusSurface(onClick = onOk, onLongClick = onHold, modifier = modifier.fillMaxWidth(), scale = 1.02f) {
        Column(Modifier.fillMaxWidth().heightIn(min = 132.dp).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            MatchHeader(event, hidden)
            if (event.state != GameState.POST) {
                val channel = event.board?.channels?.firstOrNull()
                val label = when {
                    channel != null -> channelLabel(channel) + if (event.channels.size > 1) " +${event.channels.size - 1}" else ""
                    event.channels.isNotEmpty() -> event.channels.first().name
                    else -> t("Not on your channels")
                }
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = if (event.channels.isNotEmpty()) Tokens.Cyan else Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
            }
        }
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
    val canAct = event.state != GameState.POST && (playable || (event.timeValid && event.startMs > System.currentTimeMillis()))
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
            if (best != null && canAct) ActionButton(t(if (playable) "Watch" else "Reminder"), { onAction(best) }, primary = true, tag = "sports_detail_watch")
            if (best != null && playable) ActionButton(t("Watch in multi-view"), onMulti, tag = "sports_detail_multiview")
            if (hidden) ActionButton(t("Show score"), onReveal, tag = "sports_detail_reveal")
            game?.let { g -> sides(g).filter { it.id != null }.forEach { side ->
                ActionButton(if (side.id in g.followed) tf("Unfollow %s", side.name) else tf("Follow %s", side.name), { onFollow(side) })
            } }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val tabs = if (game == null) listOf("Channels") else listOf("Channels", "Moments", "Line-ups", "Recent form", "Table")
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
                            if (canAct) SportsCaption(t(if (playable) "Watch" else "Reminder"))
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
