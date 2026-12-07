package app.tiviate.ui.search

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import kotlinx.coroutines.flow.first
import androidx.tv.material3.Text
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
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
    val guideArt: GuideArtwork? = null, val leagueLogo: String? = null,
    val archive: Boolean = false,
) {
    val displayTeams: List<Side> get() = board?.let(::sides) ?: guideArt?.let { listOf(it.first, it.second) }.orEmpty()
    val channels: List<ChannelEntity> get() = board?.channels?.map { it.channel } ?: guide?.channels.orEmpty()
    val startMs: Long get() = board?.game?.startMs ?: guide!!.programme.startMs
    val timeValid: Boolean get() = board?.game?.timeValid ?: true
    val name: String get() = board?.game?.title ?: guide!!.programme.title
    val tag: String get() = board?.let { if (section == "My teams") "sports_mine_${it.game.id}" else "sports_game_${it.game.id}" }
        ?: if (archive) "sports_archive_$guideIndex" else if (state == GameState.LIVE) "sports_now_$guideIndex" else "sports_later_$guideIndex"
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
    game.leagueId?.let { return it.substringBefore('/') }
    val name = (game.programme.title + " " + game.programme.category.orEmpty()).lowercase()
    if (game.channels.any { it.name.split(' ', '|', ':', '-').any { word -> word.equals("KHL", true) || word.equals("КХЛ", true) } }) return "hockey"
    return when {
        listOf("хоккей на траве", "field hockey", "feldhockey").any { it in name } -> "field-hockey"
        listOf("australian football", "австралийский футбол", "aussie rules").any { it in name } -> "australian-football"
        listOf("американский футбол", "american football", "nfl", "ncaaf").any { it in name } -> "football"
        listOf("регбилиг", "rugby league").any { it in name } -> "rugby-league"
        listOf("водное поло", "water polo", "wasserball").any { it in name } -> "water-polo"
        listOf("волейбол", "volleyball", "siatkówka").any { it in name } -> "volleyball"
        listOf("лакросс", "lacrosse").any { it in name } -> "lacrosse"
        listOf("бейсбол", "baseball", "mlb").any { it in name } -> "baseball"
        listOf("регби", "rugby").any { it in name } -> "rugby"
        listOf("крикет", "cricket").any { it in name } -> "cricket"
        listOf("гольф", "golf").any { it in name } -> "golf"
        listOf("гандбол", "handball").any { it in name } -> "handball"
        listOf("биатлон", "biathlon", "skiing", "лыжи", "лыжные").any { it in name } -> "winter"
        listOf("велоспорт", "cycling", "radsport").any { it in name } -> "cycling"
        listOf("хоккей", "кхл", "hockey", "hokej", "eishockey", "nhl", "khl").any { it in name } -> "hockey"
        listOf("баскетбол", "basketball", "koszykówka", "nba").any { it in name } -> "basketball"
        listOf("формула", "formula 1", "f1", "nascar").any { it in name } -> "racing"
        listOf("теннис", "tennis", "tenis", "atp", "wta").any { it in name } -> "tennis"
        listOf("sporty walki", "mma", "ufc", "бокс", "boxing").any { it in name } -> "mma"
        listOf("футбол", "soccer", "piłka nożna", "pilka nozna", "fußball", "fussball", "bundesliga", "рпл", "premier league", "champions league", "liga konferencji").any { it in name } -> "soccer"
        else -> ""
    }
}

private data class FavoriteTile(val team: FollowedTeam, val side: Side?) {
    val key: String get() = "${Leagues.family(team.league)}:${team.teamId}"
}
private data class SportsCell(val key: String, val heading: String? = null, val event: EventTile? = null,
    val favoriteRow: Boolean = false, val featured: Boolean = false)

/** Keep the first view short, with every other game still reachable below. No synthetic fixtures. */
private fun homeCells(events: List<EventTile>, favorites: Boolean, onlyLive: Boolean, onlyUpcoming: Boolean, archiveOnly: Boolean): List<SportsCell> {
    val result = ArrayList<SportsCell>()
    fun section(label: String, games: List<EventTile>, featured: Boolean = false) {
        if (games.isEmpty()) return
        result += SportsCell("header:$label", heading = label)
        result += games.map { SportsCell(it.key, event = it, featured = featured) }
    }
    if (archiveOnly) {
        val format = java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.getDefault())
        events.sortedByDescending { it.startMs }.groupBy { format.format(java.util.Date(it.startMs)) }
            .forEach { (date, games) -> section(date, games, featured = true) }
        return result
    }
    val live = events.filter { it.state == GameState.LIVE }
        .sortedWith(compareBy<EventTile>({ it.channels.isEmpty() }, { it.board == null }))
    val upcoming = events.filter { it.state == GameState.PRE }.sortedBy { it.startMs }
    val finished = events.filter { it.state == GameState.POST }.sortedByDescending { it.startMs }
    // Guide cards describe what is scheduled on TV, not necessarily a live sporting event.
    section("Live and on air", if (onlyLive) live else live.take(2), featured = true)
    if (favorites) {
        result += SportsCell("header:Favorite teams", heading = "Favorite teams")
        result += SportsCell("favorite-teams", favoriteRow = true)
    }
    section("Starting soon", if (onlyUpcoming) upcoming else upcoming.take(4))
    if (!onlyLive) section("More on air", live.drop(2), featured = true)
    if (!onlyUpcoming) section("More upcoming games", upcoming.drop(4))
    section("Finished games", finished)
    return result
}

private fun events(board: SportsBoard?, guide: SportsNow?, day: SportsDay, archiveOnly: Boolean = false): List<EventTile> {
    val result = ArrayList<EventTile>()
    val seen = HashSet<String>()
    fun add(tile: EventTile) { if (seen.add(tile.key)) result += tile }
    if (archiveOnly) {
        guide?.archive.orEmpty().forEachIndexed { index, g ->
            add(EventTile("guide:${g.programme.id}", "Sports archive", guideSport(g), GameState.POST,
                guide = g, guideIndex = index, archive = true))
        }
        return result
    }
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
    "racing" to "Motorsport", "tennis" to "Tennis", "mma" to "Fighting", "football" to "American football",
    "baseball" to "Baseball", "cricket" to "Cricket", "rugby" to "Rugby", "rugby-league" to "Rugby league", "golf" to "Golf",
    "australian-football" to "Australian football", "field-hockey" to "Field hockey", "lacrosse" to "Lacrosse",
    "volleyball" to "Volleyball", "water-polo" to "Water polo", "handball" to "Handball",
    "winter" to "Winter sports", "cycling" to "Cycling")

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
    var reload by remember { mutableIntStateOf(0) }
    var board by remember(pid, day, settings.activeProfileId, settings.sportsScores, settings.sportsLeagues, settings.sportsMatchTv, settings.sportsAllLeagues) { mutableStateOf<SportsBoard?>(null) }
    val catalogue by graph.sportsCatalog.state.collectAsStateWithLifecycle()
    val snapshot = catalogue?.takeIf { it.playlistId == pid && it.profileId == settings.activeProfileId }
    DisposableEffect(screenActive) {
        graph.sportsCatalog.request()
        graph.sportsCatalog.screenOpen = screenActive
        onDispose { graph.sportsCatalog.screenOpen = false }
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(15_000) } }
    val preparedGuide by produceState<Pair<SportsCatalogSnapshot, SportsNow>?>(null, snapshot, now, settings.catchupGuess) {
        value = snapshot?.let { snap -> snap to kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { snap.at(now, settings.catchupGuess) } }
    }
    val guide = preparedGuide?.takeIf { (snap, _) ->
        snapshot != null && snap.playlistId == snapshot.playlistId && snap.profileId == snapshot.profileId && snap.visibility == snapshot.visibility
    }?.second
    var boardProblem by remember(pid, day) { mutableStateOf(false) }
    val guideLoading = pid != null && (snapshot?.complete != true || guide == null)
    val guideProblem = false
    var toast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toast) { if (toast != null) { delay(2500); toast = null } }
    // The application maintains the catalogue; opening Sports never scans the full guide.
    LifecycleStartEffect(day, listOf(pid, settings.activeProfileId, settings.sportsScores, settings.sportsLeagues, settings.sportsMatchTv, settings.sportsAllLeagues), reload) {
        val job = scope.launch {
            if (settings.sportsScores) {
                try { board = graph.scores.board(pid, day, progressive = true, cachedOnly = true) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { SportsDiagnostics.failure("board", "cache", e) }
                while (true) {
                    try {
                        board = graph.scores.board(pid, day, progressive = true,
                            priority = graph.sportsCatalog.state.value?.takeIf { it.playlistId == pid && it.profileId == settings.activeProfileId }
                                ?.games?.mapNotNull { it.leagueId }?.distinct().orEmpty()); boardProblem = false
                    }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { boardProblem = true }
                    delay(if (board?.pending == true) 1_500 else 30_000)
                }
            }
        }
        onStopOrDispose { job.cancel() }
    }
    val artworkEnabled = settings.sportsArtwork ?: settings.sportsScores
    val visibleGuide = guide.takeIf { snapshot != null }
    val rawEvents = remember(board, visibleGuide, day, artworkEnabled, archiveOnly) {
        events(board, visibleGuide, day, archiveOnly).map { event ->
            val g = event.board
            if (artworkEnabled || g == null) event else event.copy(board = g.copy(game = g.game.copy(
                home = g.game.home?.copy(logoUrl = null), away = g.game.away?.copy(logoUrl = null))))
        }
    }
    // A repeat may not be in today's scoreboard. Look up only competition directories, not programme titles.
    val guideLeagues by produceState<Map<String, String>>(emptyMap(), visibleGuide, day, artworkEnabled, archiveOnly) {
        value = if (!artworkEnabled || (day != SportsDay.TODAY && !archiveOnly)) emptyMap() else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            (if (archiveOnly) visibleGuide?.archive.orEmpty() else visibleGuide?.onNow.orEmpty() + visibleGuide?.later.orEmpty()).mapNotNull { event ->
                event.leagueId?.let { "guide:${event.programme.id}" to it }
            }.toMap()
        }
    }
    val requestedArtwork = remember(guideLeagues, rawEvents, settings.sportsTeams, sport) {
        val preferred = listOf(Leagues.KHL, Leagues.RPL).filter { it in guideLeagues.values }
        val chosen = guideLeagues.values.filter { sport.isEmpty() || it.substringBefore('/') == sport }
        (chosen + preferred + guideLeagues.values + SportsScores.followed(settings).map { it.league } +
            rawEvents.filter { sport.isEmpty() || it.sport == sport }.mapNotNull { it.board?.game?.league }.distinct().sorted()).distinct().take(96)
    }
    var directory by remember(artworkEnabled, settings.sportsLeagues, settings.sportsMatchTv, settings.sportsAllLeagues) { mutableStateOf<Map<String, LeagueArtwork>>(emptyMap()) }
    LifecycleStartEffect(artworkEnabled, Triple(settings.sportsLeagues, settings.sportsMatchTv, settings.sportsAllLeagues), requestedArtwork) {
        val job = scope.launch {
            if (artworkEnabled && requestedArtwork.isNotEmpty()) {
                try { directory = graph.scores.teamArtwork(requestedArtwork, cachedOnly = true) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { SportsDiagnostics.failure("directory", "cache", e) }
                while (true) {
                    try { directory = graph.scores.teamArtwork(requestedArtwork) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { SportsDiagnostics.failure("directory", "refresh", e) }
                    delay(if (directory.size < requestedArtwork.size) 3_000 else 30_000)
                }
            }
        }
        onStopOrDispose { job.cancel() }
    }
    val historyLeagues = remember(guideLeagues, sport) {
        (guideLeagues.values.filter { sport.isEmpty() || it.substringBefore('/') == sport } +
            listOf(Leagues.KHL, Leagues.RPL).filter { it in guideLeagues.values } + guideLeagues.values).distinct()
    }
    var history by remember(artworkEnabled, settings.sportsLeagues, settings.sportsMatchTv, settings.sportsAllLeagues, historyLeagues) {
        mutableStateOf<Map<String, List<app.tiviate.core.sports.Game>>>(emptyMap())
    }
    LifecycleStartEffect(artworkEnabled, Triple(settings.sportsLeagues, settings.sportsMatchTv, settings.sportsAllLeagues), historyLeagues) {
        val job = scope.launch {
            if (artworkEnabled && historyLeagues.isNotEmpty()) {
                try { history = graph.scores.guideHistory(historyLeagues, cachedOnly = true) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { SportsDiagnostics.failure("history", "cache", e) }
                // Let current guide cards and crest directories settle before fetching old scoreboards.
                delay(4_000)
                while (true) {
                try { history = graph.scores.guideHistory(historyLeagues) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { SportsDiagnostics.failure("history", "refresh", e) }
                delay(30_000)
                }
            }
        }
        onStopOrDispose { job.cancel() }
    }
    val decorated by produceState(emptyList<EventTile>(), rawEvents, guideLeagues, directory, history, artworkEnabled) {
        value = if (!artworkEnabled) emptyList() else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val matchers = (directory.keys + history.keys).associateWith { id ->
                SportsArtwork.guideMatcher(id, SportsArtwork.combinedTeams(directory[id]?.teams.orEmpty(), history[id].orEmpty(), id))
            }
            val byId = directory.mapValues { (_, art) -> art.teams.associateBy { it.id } }
            rawEvents.map { event ->
                val board = event.board
                if (board != null) {
                    val game = board.game
                    fun decorate(s: Side?): Side? = s?.let {
                        if (it.logoUrl != null) it else it.copy(logoUrl = byId[game.league]?.get(it.id)?.logoUrl)
                    }
                    event.copy(board = board.copy(game = game.copy(home = decorate(game.home), away = decorate(game.away))),
                        leagueLogo = directory[game.league]?.logoUrl)
                } else {
                    val league = guideLeagues[event.key]
                    val programme = event.guide?.programme
                    val art = league?.let { id ->
                        val matcher = matchers[id]
                        val titleMatch = matcher?.invoke(event.name)
                        val subtitleMatch = programme?.subtitle?.let { matcher?.invoke(it) }
                        val agreed = if (titleMatch != null && subtitleMatch != null &&
                            setOf(titleMatch.first.id, titleMatch.second.id) != setOf(subtitleMatch.first.id, subtitleMatch.second.id)) null
                            else titleMatch ?: subtitleMatch
                        agreed?.let { SportsArtwork.pastMatch(it, history[id].orEmpty(), event.startMs) }
                    }
                    event.copy(guideArt = art, leagueLogo = league?.let { directory[it]?.logoUrl })
                }
            }
        }
    }
    // Rendering of the schedule never waits for artwork. Retain the latest events if a refresh is being decorated.
    val all = remember(rawEvents, decorated, artworkEnabled, directory, history, guideLeagues, settings.sportsMatchTv) {
        if (!artworkEnabled) rawEvents else {
            val art = decorated.associateBy { it.key }
            rawEvents.map { event ->
                val d = art[event.key]
                if (event.board == null) {
                    val artLeague = d?.guideArt?.league
                    val valid = d?.name == event.name && artLeague != null && artLeague == guideLeagues[event.key] &&
                        (directory.containsKey(artLeague) || history.containsKey(artLeague))
                    val guideArt = d?.guideArt?.takeIf { valid && (settings.sportsMatchTv ||
                        listOf(it.first, it.second).none { side -> side.id?.startsWith("matchtv:") == true || side.logoUrl?.contains("sportbox.ru/") == true }) }
                    event.copy(guideArt = guideArt, leagueLogo = guideLeagues[event.key]?.let { directory[it]?.logoUrl })
                }
                else {
                    val g = event.board.game
                    val sides = listOfNotNull(d?.board?.game?.home, d?.board?.game?.away).associateBy { it.id }
                    fun decorate(s: Side?): Side? = s?.let { if (it.logoUrl != null) it else it.copy(logoUrl = sides[it.id]?.logoUrl) }
                    event.copy(board = event.board.copy(game = g.copy(home = decorate(g.home), away = decorate(g.away))),
                        leagueLogo = d?.leagueLogo)
                }
            }
        }
    }
    val diagnostics = listOf(rawEvents.count { it.guide != null }, guideLeagues.size,
        all.count { it.guideArt != null }, all.count { it.guideArt?.previousGameId != null },
        directory.values.sumOf { it.teams.size }, history.values.sumOf { it.size })
    LaunchedEffect(artworkEnabled, diagnostics) {
        SportsDiagnostics.info("artwork enabled=$artworkEnabled guide=${diagnostics[0]} recognizedLeagues=${diagnostics[1]} matchedTeams=${diagnostics[2]} historicalMatches=${diagnostics[3]} clubs=${diagnostics[4]} historicalGames=${diagnostics[5]}")
    }
    val favorites = remember(settings.sportsScores, settings.sportsMatchTv, settings.sportsTeams, all, directory) {
        if (!settings.sportsScores) emptyList() else {
            val artwork = all.flatMap { event ->
                val game = event.board?.game
                if (game == null) emptyList() else listOfNotNull(game.home, game.away).mapNotNull { side ->
                    side.id?.let { "${Leagues.family(game.league)}:$it" to side }
                }
            }.toMap()
            SportsScores.followed(settings).map { team ->
                val side = artwork["${Leagues.family(team.league)}:${team.teamId}"] ?: all.asSequence().mapNotNull { it.board?.game }
                    .flatMap { g -> listOfNotNull(g.home, g.away).filter { SportsScores.followsSide(team, g.league, it) }.asSequence() }.firstOrNull()
                val fromDirectory = directory[team.league]?.teams?.firstOrNull { SportsScores.followsSide(team, team.league, it) }
                FavoriteTile(team, if (side?.logoUrl != null) side else fromDirectory ?: side)
            }.distinctBy { it.key }
        }
    }
    LaunchedEffect(settings.sportsScores, favorites, favoriteKey) {
        if (!settings.sportsScores) { favoritesOnly = false; favoriteKey = null }
        else if (favoriteKey != null && favorites.none { it.key == favoriteKey }) favoriteKey = null
    }
    val selectedTeam = favoriteKey?.let { k -> favorites.firstOrNull { it.key == k } }
    val filtered = remember(all, sport, liveOnly, upcomingOnly, availableOnly, hideFinished, favoritesOnly, selectedTeam, query, archiveOnly) {
        all.filter { event ->
            val g = event.board
            val followsTeam = selectedTeam == null || (g != null &&
                listOfNotNull(g.game.home, g.game.away).any { SportsScores.followsSide(selectedTeam.team, g.game.league, it) })
            (sport.isEmpty() || event.sport == sport) &&
                (!liveOnly || (event.state == GameState.LIVE && event.board != null)) &&
                (!upcomingOnly || event.state == GameState.PRE) &&
                (!availableOnly || event.channels.isNotEmpty()) &&
                (archiveOnly || !hideFinished || event.state != GameState.POST) &&
                (!favoritesOnly || g?.followed?.isNotEmpty() == true) && followsTeam &&
                (query.isBlank() || (event.name + " " + g?.league?.name.orEmpty() + " " +
                    event.channels.joinToString(" ") { it.name }).contains(query.trim(), ignoreCase = true))
        }
    }
    val cells = remember(filtered, favorites.isNotEmpty(), liveOnly, upcomingOnly, archiveOnly) {
        homeCells(filtered, favorites.isNotEmpty(), liveOnly, upcomingOnly, archiveOnly)
    }
    val grid = rememberLazyGridState()
    val restoreFocus = remember { FocusRequester() }
    val todayFocus = remember { FocusRequester() }
    var restoring by remember { mutableStateOf(true) }
    var interacted by remember { mutableStateOf(false) }
    var focusedEvent by remember { mutableStateOf<String?>(null) }
    var retainedDetail by remember(pid, settings.activeProfileId) { mutableStateOf<EventTile?>(null) }
    val loading = guideLoading && !guideProblem || (settings.sportsScores && (board == null || board?.pending == true) && !boardProblem)
    val detail = all.firstOrNull { it.key == detailKey } ?: retainedDetail?.takeIf {
        it.key == detailKey && loading && !it.archive && it.channels.all { c -> c.playlistId == pid }
    }
    LaunchedEffect(detail) { if (detail != null) retainedDetail = detail }
    var menu by remember { mutableStateOf<EventTile?>(null) }
    val restoreKey = if (restoring && detailKey == null && !interacted) {
        selectedKey?.takeIf { key -> cells.any { it.key == key } } ?: cells.firstOrNull { it.event != null }?.key
    } else null
    LaunchedEffect(restoreKey, loading, detailKey, menu) {
        if (detailKey != null || menu != null || !restoring || interacted) return@LaunchedEffect
        if (loading && cells.none { it.event != null }) return@LaunchedEffect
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
        scope.launch {
            val valid = graph.sportsCatalog.visibleChannel(c) ?: return@launch
            if (valid.stableKey == current?.stableKey && valid.playlistId == current?.playlistId) fullscreen()
            else graph.player.tune(valid, graph.playlists.get(valid.playlistId)?.userAgent)
        }
    }
    fun remind(event: EventTile, c: ChannelEntity) {
        if (!event.timeValid || event.startMs <= System.currentTimeMillis() || event.board?.game?.allDay == true) return
        scope.launch {
            val set = Reminders.toggle(context, graph.settings, c, event.board?.let(::gameName) ?: event.name, event.startMs)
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
            toast = if (graph.scores.toggleFollow(game, side)) tf("Following %s", side.name) else tf("No longer following %s", side.name)
            reload++
        }
    }
    LaunchedEffect(focusedEvent, detailKey, settings.sportsPreview, screenActive, menu) {
        if (!settings.sportsPreview || !screenActive || detailKey != null || menu != null) return@LaunchedEffect
        val event = all.firstOrNull { it.key == focusedEvent && it.state == GameState.LIVE } ?: return@LaunchedEffect
        val c = event.channels.firstOrNull() ?: return@LaunchedEffect
        delay(1500)
        if (c.stableKey != current?.stableKey || c.playlistId != current?.playlistId) {
            val valid = graph.sportsCatalog.visibleChannel(c) ?: return@LaunchedEffect
            graph.player.tune(valid, graph.playlists.get(valid.playlistId)?.userAgent)
        }
    }
    BackHandler(enabled = screenActive && detailKey != null) { closeDetail() }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().backgroundWithHole(Tokens.Background, { videoRect.takeIf { current != null } })
            .imePadding().testTag("sports_screen").onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && menu == null) { interacted = true; restoring = false }
                false
            }.padding(horizontal = Tokens.SafeMargin, vertical = if (detailKey == null) 12.dp else Tokens.SafeMargin),
            verticalArrangement = Arrangement.spacedBy(if (detailKey == null) 7.dp else 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (detailKey == null) {
                    SportsHomeHero(Modifier.weight(1f), showSearch, query, { query = it },
                        onSearch = { showSearch = !showSearch; if (!showSearch) query = "" },
                        onSettings = { nav.push(Screen.Settings) })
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
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    sportFilters.forEach { (id, label) ->
                        HomeChip(t(label), sport == id, "sports_filter_${id.ifEmpty { "all" }}", sportIcon(id)) {
                            sport = id; favoriteKey = null; resetScroll()
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    if (settings.sportsScores) SportsDay.entries.forEach { d ->
                        HomeChip(d.label, d == day && !archiveOnly, "sports_day_${d.name.lowercase()}", if (d == SportsDay.TODAY) Icons.Rounded.CalendarToday else null,
                            if (d == SportsDay.TODAY) Modifier.focusRequester(todayFocus) else Modifier) {
                            dayName = d.name; archiveOnly = false; resetScroll()
                        }
                    }
                    HomeChip(t("Sports archive (7 days)"), archiveOnly, "sports_filter_archive", Icons.Rounded.History) {
                        archiveOnly = !archiveOnly; liveOnly = false; upcomingOnly = false; favoritesOnly = false
                        favoriteKey = null; dayName = SportsDay.TODAY.name; resetScroll()
                    }
                    HomeChip("LIVE", liveOnly, "sports_filter_live", Icons.Rounded.LiveTv,
                        if (!settings.sportsScores) Modifier.focusRequester(todayFocus) else Modifier) {
                        archiveOnly = false; liveOnly = !liveOnly; if (liveOnly) upcomingOnly = false; resetScroll()
                    }
                    HomeChip(t("On your channels"), availableOnly, "sports_filter_available", Icons.Rounded.Tv) { availableOnly = !availableOnly; resetScroll() }
                    if (settings.sportsScores) HomeChip(t("Favorites"), favoritesOnly || selectedTeam != null, "sports_filter_favorites", Icons.Rounded.Star) {
                        archiveOnly = false; favoritesOnly = !(favoritesOnly || selectedTeam != null); favoriteKey = null; resetScroll()
                    }
                    HomeChip(t("Starting soon"), upcomingOnly, "sports_filter_upcoming", Icons.Rounded.Schedule) {
                        archiveOnly = false; upcomingOnly = !upcomingOnly; if (upcomingOnly) liveOnly = false; resetScroll()
                    }
                    HomeChip(t("Hide finished games"), hideFinished, "sports_filter_finished") { hideFinished = !hideFinished; resetScroll() }
                }
                if (!settings.sportsScores) Text(t("For scores and every game of your leagues, turn on Settings → Sports."),
                    modifier = Modifier.testTag("sports_scores_hint"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
                if (board?.failed == true || boardProblem) Text(t("Scores couldn't be updated. Showing the last ones."),
                    modifier = Modifier.testTag("sports_scores_error"), style = TextStyle(color = Tokens.Danger, fontSize = Tokens.CaptionSize))
                if (guideProblem) SportsCaption(t("TV guide could not be loaded"))
                if (loading && filtered.isEmpty()) SportsCaption(t("Loading…"))
                else if (snapshot?.complete == false) SportsCaption(t("Updating sports catalogue"))
                if (!loading && filtered.isEmpty()) Text(t("No games match these filters."), modifier = Modifier.testTag("sports_day_empty"),
                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.BodySize))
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
                                        FavoriteTeamCard(favorite, favorite.key == favoriteKey) {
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
                                        onOk = { open(event) }, onHold = { selectedKey = event.key; menu = event })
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
    if (event.archive) return t("Catch-up") + " · " + formatTime(event.startMs)
    if (event.guide != null && event.state == GameState.LIVE) {
        val subtitle = event.guide.programme.subtitle
        return t(when {
            SportsArtwork.replay(event.name, subtitle) -> "Replay"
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
    val sides = event.displayTeams
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(listOfNotNull((board?.league?.name ?: event.guideArt?.league?.let { Leagues.byId(it)?.name })?.let(::t),
            eventStatus(event, hidden)).joinToString(" · "),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = if (event.state == GameState.LIVE) Tokens.Live else Tokens.Cyan, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.SemiBold))
        if (sides.size == 2) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TeamBlock(sides[0], large, Modifier.weight(1f))
                val score = if (hidden || event.state == GameState.PRE || board == null) "VS" else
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
private fun SportsHomeHero(modifier: Modifier, search: Boolean, query: String, onQuery: (String) -> Unit, onSearch: () -> Unit, onSettings: () -> Unit) {
    Column(modifier.sportsAtmosphere().padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(t("Sports"), style = TextStyle(color = Tokens.Text, fontSize = 30.sp, fontWeight = FontWeight.Bold))
        Text(t("Live broadcasts, scores and favorite teams"), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            HomeChip(t("Search"), search, "sports_search", Icons.Rounded.Search, click = onSearch)
            HomeChip(t("Settings"), false, "sports_settings", Icons.Rounded.Settings, click = onSettings)
        }
        if (search) TvTextField(t("Search games"), query, onQuery, Modifier.fillMaxWidth(),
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
private fun FavoriteTeamCard(favorite: FavoriteTile, selected: Boolean, click: () -> Unit) {
    val league = Leagues.byId(favorite.team.league)
    val sport = favorite.team.league.substringBefore('/')
    val side = favorite.side ?: Side(favorite.team.teamId, favorite.team.name, favorite.team.name, emptyList(), null, false)
    FocusSurface(onClick = click, modifier = Modifier.width(178.dp).testTag("sports_favorite_${favorite.key}"),
        container = if (selected) Tokens.Selected else Tokens.Surface, scale = 1f) {
        Row(Modifier.fillMaxWidth().height(47.dp).border(1.dp, if (selected) Tokens.Cyan else Tokens.Outline, Tokens.Shape)
            .padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            TeamBadge(side, 31.dp)
            Column(Modifier.weight(1f)) {
                Text(favorite.team.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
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
    val league = (g?.league?.name ?: event.guideArt?.league?.let { Leagues.byId(it)?.name })?.let(::t) ?: t(sportFilters.firstOrNull { it.first == event.sport && it.first.isNotEmpty() }?.second ?: "TV guide")
    val channel = g?.channels?.firstOrNull()
    val broadcaster = when {
        channel != null -> channelLabel(channel) + if (event.channels.size > 1) " +${event.channels.size - 1}" else ""
        event.channels.isNotEmpty() -> event.channels.first().name
        else -> t("Not on your channels")
    }
    FocusSurface(onClick = onOk, onLongClick = onHold, modifier = modifier.fillMaxWidth(), scale = 1.015f) {
        Column(Modifier.fillMaxWidth().heightIn(min = if (featured) 110.dp else 91.dp)
            .border(1.dp, Tokens.Outline, Tokens.Shape).sportsAtmosphere(event.sport).padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LeagueBadge(event.leagueLogo, event.sport, if (featured) 20.dp else 15.dp)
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
                    FeaturedTeam(teams[0], Modifier.weight(1f), false)
                    val score = if (hidden) "– : –" else if (event.state == GameState.PRE || g == null) "VS"
                        else listOf(teams[0].score ?: "–", teams[1].score ?: "–").joinToString(" : ")
                    Text(score, Modifier.background(Tokens.Raised, Tokens.SmallShape).padding(horizontal = 9.dp, vertical = 5.dp),
                        style = TextStyle(color = Tokens.Text, fontSize = 23.sp, fontWeight = FontWeight.Bold))
                    FeaturedTeam(teams[1], Modifier.weight(1f), true)
                }
            } else if (teams.size == 2) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TeamBadge(teams[0], 24.dp); TeamBadge(teams[1], 24.dp)
                    val title = if (event.state == GameState.POST && !event.archive && !hidden)
                        "${teams[0].short} ${teams[0].score ?: "–"} : ${teams[1].score ?: "–"} ${teams[1].short}"
                        else "${teams[0].short} — ${teams[1].short}"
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
private fun FeaturedTeam(side: Side, modifier: Modifier, reverse: Boolean) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!reverse) TeamBadge(side, 54.dp)
        Text(side.short, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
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
                ActionButton(if (side.id in g.followed) tf("Unfollow %s", side.name) else tf("Follow %s", side.name), { onFollow(side) })
            } }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val tabs = if (game == null || game.game.id.startsWith("matchtv:")) listOf("Channels") else listOf("Channels", "Moments", "Line-ups", "Recent form", "Table")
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
