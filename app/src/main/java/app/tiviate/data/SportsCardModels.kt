package app.tiviate.data

import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import app.tiviate.data.db.ChannelEntity

internal data class EventTile(
    val key: String, val section: String, val sport: String, val state: GameState,
    val board: BoardGame? = null, val guide: SportsGame? = null, val guideIndex: Int = 0,
    val guideArt: GuideArtwork? = null, val leagueLogo: String? = null,
    val archive: Boolean = false,
) {
    // Lazy on restored pages as well; labels never become provider league IDs.
    val guideCompetition: SportsGuideCompetitions.Label? by lazy {
        guide?.takeIf { it.leagueId == null && !it.isShow }?.programme?.let { SportsGuideCompetitions.find(it.title, it.subtitle, it.category) }
    }
    val displayTeams: List<Side> get() = board?.let { g -> listOfNotNull(g.game.home, g.game.away).let { if (g.league.homeFirst) it else it.reversed() } } ?: guideArt?.let { listOf(it.first, it.second) }.orEmpty()
    val channels: List<ChannelEntity> get() = board?.channels?.map { it.channel } ?: guide?.channels.orEmpty()
    val startMs: Long get() = board?.game?.startMs ?: guide!!.programme.startMs
    val timeValid: Boolean get() = board?.game?.timeValid ?: true
    val knownReplay: Boolean get() = guide != null && (SportsArtwork.replay(name, guide.programme.subtitle) ||
        SportsArtwork.datedReplay(name, startMs))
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
    if (game.isShow) return "shows"
    game.leagueId?.let { return it.substringBefore('/') }
    val programme = game.programme
    SportsGuideCompetitions.find(programme.title, programme.subtitle, programme.category)?.let { return it.sport }
    SportsArtwork.explicitDiscipline(programme.title + " " + programme.category.orEmpty())?.let {
        if (it in setOf("bandy", "futsal", "floorball")) return it
    }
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

internal data class FavoriteTile(val team: FollowedTeam, val side: Side?) {
    val key: String get() = "${Leagues.family(team.league)}:${team.teamId}"
}
internal fun sportsEvents(board: SportsBoard?, guide: SportsNow?, day: Int, archiveOnly: Boolean = false): List<EventTile> {
    val result = ArrayList<EventTile>()
    val seen = HashSet<String>()
    fun add(tile: EventTile) {
        if (seen.add(tile.key)) result += tile
    }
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
    run {
        val represented = board?.seenProgrammes.orEmpty()
        guide?.onNow.orEmpty().filter { it.programme.id !in represented }.forEachIndexed { index, g ->
            add(EventTile("guide:${g.programme.id}", "Sports on now", guideSport(g), GameState.LIVE, guide = g, guideIndex = index))
        }
        guide?.later.orEmpty().filter { it.programme.id !in represented }.forEachIndexed { index, g ->
            add(EventTile("guide:${g.programme.id}", "Sports later today", guideSport(g), GameState.PRE, guide = g, guideIndex = index))
        }
        guide?.archive.orEmpty().forEachIndexed { index, g ->
            add(EventTile("guide:${g.programme.id}", "Sports archive", guideSport(g), GameState.POST,
                guide = g, guideIndex = index, archive = true))
        }
    }
    return result
}


internal data class PreparedSportsPage(
    val events: List<EventTile>,
    val favorites: List<FavoriteTile>,
    val pending: Boolean = false,
    val failed: Boolean = false,
)

/** Only fields that affect the prepared cards; unrelated settings do not rebuild them. */
internal data class SportsCardKey(
    val playlist: Long?, val profile: Long?, val scores: Boolean, val artwork: Boolean,
    val matchTv: Boolean, val allLeagues: Boolean, val leagues: List<String>?, val teams: List<String>,
    val bestQuality: Boolean, val catchupGuess: Boolean, val locale: String, val zone: String,
    val pastDays: Int, val futureDays: Int, val nhl: Boolean, val championat: Boolean, val khl: Boolean = true,
) {
    companion object {
        fun of(s: AppSettings) = SportsCardKey(s.activePlaylistId, s.activeProfileId, s.sportsScores,
            s.sportsArtwork ?: s.sportsScores, s.sportsMatchTv, s.sportsAllLeagues,
            s.sportsLeagues?.sorted(), s.sportsTeams.sorted(), s.sportsBestQuality, s.catchupGuess,
            java.util.Locale.getDefault().toLanguageTag(), java.util.TimeZone.getDefault().id,
            s.sportsPastDays.coerceIn(1, 14), s.sportsFutureDays.coerceIn(1, 14), s.sportsNhl, s.sportsChampionat, s.sportsKhl)
    }
}

internal data class SportsCardsState(
    val key: SportsCardKey, val stamp: String, val date: String,
    val pages: Map<String, PreparedSportsPage> = emptyMap(),
) {
    fun page(day: Int, archive: Boolean) = pages[if (archive) SportsCalendar.ARCHIVE else SportsCalendar.day(date, day)]
}

/** A hidden/stale source must never survive restoration or publication of a card. API-only fixtures remain results. */
internal fun EventTile.visibleSources(channels: Map<Long, ChannelEntity>, now: Long, guess: Boolean, pastDays: Int = 7): EventTile? {
    fun visible(c: ChannelEntity) = channels[c.id]?.takeIf { it.stableKey == c.stableKey }
    val g = guide
    if (g != null) {
        val p = g.programme
        val sources = g.channels.mapNotNull(::visible).filter {
            !archive || sportsArchiveAvailable(it, p.startMs, p.stopMs, now, guess, pastDays)
        }
        if (sources.isEmpty() || (!archive && p.stopMs <= now)) return null
        val status = if (archive) GameState.POST else if (p.startMs <= now) GameState.LIVE else GameState.PRE
        return copy(guide = g.copy(channels = sources), state = status)
    }
    return copy(board = board?.let { b -> b.copy(channels = b.channels.mapNotNull { c ->
        visible(c.channel)?.let { c.copy(channel = it) }
    }) })
}

internal class SportsCardBuilder {
    // Per-page memo: only cards affected by changed inputs are enriched again.
    private data class Memo(val input: EventTile, val art: LeagueArtwork?, val history: List<app.tiviate.core.sports.Game>,
        val enabled: Boolean, val matchTv: Boolean, val championat: Boolean, val fallbackVersion: Long, val output: EventTile)
    private val pages = LinkedHashMap<String, Map<String, Memo>>(8, .75f, true)
    private var fallbackDirectory = emptyMap<String, LeagueArtwork>()
    private var footballPool = emptyMap<String, List<Side>>()
    private var footballVersion = 0L
    private var countryArtwork = SportsCountryArtwork(emptyMap())
    private var countryVersion = 0L

    fun build(s: AppSettings, day: Int, archive: Boolean, guide: SportsNow,
        board: SportsBoard?, directory: Map<String, LeagueArtwork>,
        history: Map<String, List<app.tiviate.core.sports.Game>>, pending: Boolean, failed: Boolean): PreparedSportsPage {
        return decorate(s, if (archive) SportsCalendar.ARCHIVE else day.toString(),
            PreparedSportsPage(sportsEvents(board, guide, day, archive), emptyList(), pending, failed), directory, history)
    }

    /** Enrich an existing materialized page without rebuilding its schedule or removing known API results. */
    fun decorate(s: AppSettings, page: String, data: PreparedSportsPage,
        directory: Map<String, LeagueArtwork>, history: Map<String, List<app.tiviate.core.sports.Game>>): PreparedSportsPage {
        val artwork = s.sportsArtwork ?: s.sportsScores
        val raw = data.events
        if (artwork && fallbackDirectory != directory) {
            fallbackDirectory = directory
            countryArtwork = SportsCountryArtwork(directory)
            countryVersion++
            val next = SportsArtwork.reusableFootballTeams(directory)
            if (next != footballPool) { footballPool = next; footballVersion++ }
        }
        val previous = pages[page].orEmpty()
        val updated = HashMap<String, Memo>()
        val matchers = HashMap<String, (String) -> GuideArtwork?>()
        val fallbackMatchers = HashMap<String, (String) -> GuideArtwork?>()
        val localTeams = HashMap<String, List<Side>>()
        val byId = HashMap<String, Map<String?, Side>>()
        val cards = raw.map { event ->
            val b = event.board
            val leagueId = b?.game?.league ?: event.guide?.leagueId
            val art = if (artwork) leagueId?.let(directory::get) else null
            val past = if (artwork && b == null) leagueId?.let(history::get).orEmpty() else emptyList()
            val version = when {
                !artwork || b != null -> 0L
                leagueId == null -> countryVersion
                SportsArtwork.reusableFootballLeague(leagueId) -> footballVersion
                else -> 0L
            }
            val old = previous[event.key]
            if (old != null && old.input == event && old.art == art && old.history == past &&
                old.enabled == artwork && old.matchTv == s.sportsMatchTv && old.championat == s.sportsChampionat &&
                old.fallbackVersion == version) {
                updated[event.key] = old
                return@map old.output
            }
            val result = if (event.guide?.isShow == true) {
                event.copy(sport = "shows", guideArt = null, leagueLogo = null)
            } else if (b != null) {
                val g = b.game
                fun decorate(side: Side?): Side? = side?.let {
                    if (!artwork) it.copy(logoUrl = null)
                    else if (it.logoUrl != null) it else it.copy(logoUrl = byId.getOrPut(g.league) { directory[g.league]?.teams.orEmpty().associateBy { team -> team.id } }[it.id]?.logoUrl)
                }
                event.copy(board = b.copy(game = g.copy(home = decorate(g.home), away = decorate(g.away))),
                    leagueLogo = if (artwork) directory[g.league]?.logoUrl ?: event.leagueLogo else null)
            } else if (artwork) {
                val league = event.guide?.leagueId
                val art = (league?.let { id ->
                    val local = localTeams.getOrPut(id) { SportsArtwork.combinedTeams(directory[id]?.teams.orEmpty(), history[id].orEmpty(), id) }
                    val matcher = matchers.getOrPut(id) { SportsArtwork.guideMatcher(id, local) }
                    fun agreed(m: (String) -> GuideArtwork?): GuideArtwork? {
                        val title = m(event.name)
                        val subtitle = event.guide?.programme?.subtitle?.let(m)
                        return if (title != null && subtitle != null &&
                            setOf(title.first.id, title.second.id) != setOf(subtitle.first.id, subtitle.second.id)) null else title ?: subtitle
                    }
                    val direct = agreed(matcher)
                    if (direct != null) SportsArtwork.pastMatch(direct, history[id].orEmpty(), event.startMs)
                    else if (footballPool[id].orEmpty().isNotEmpty()) {
                        val fallback = fallbackMatchers.getOrPut(id) {
                            SportsArtwork.guideMatcher(id, SportsArtwork.footballFallback(id, local, footballPool[id].orEmpty()))
                        }
                        // Club-only fallback must never link a historical fixture or a score.
                        agreed(fallback)
                    } else null
                } ?: if (league == null) event.guide?.programme?.let { p -> countryArtwork.match(p.title, p.subtitle, p.category) } else null)
                    ?.takeIf { candidate -> listOf(candidate.first, candidate.second).none { side ->
                    (!s.sportsMatchTv && (side.id?.startsWith("matchtv:") == true || side.logoUrl?.contains("sportbox.ru/") == true)) ||
                        (!s.sportsChampionat && (side.id?.startsWith("championat:") == true || side.logoUrl?.contains("img.championat.com/") == true))
                } }
                event.copy(guideArt = art ?: event.guideArt?.takeIf { it.league == league && league != null && directory[league] == null && history[league].isNullOrEmpty() },
                    sport = if (art?.league == SportsCountryArtwork.UNKNOWN_COMPETITION) "soccer" else event.sport,
                    leagueLogo = if (league == null) null else directory[league]?.logoUrl ?: event.leagueLogo)
            } else if (event.guideArt?.league == SportsCountryArtwork.UNKNOWN_COMPETITION) event.copy(guideArt = null) else event
            updated[event.key] = Memo(event, art, past, artwork, s.sportsMatchTv, s.sportsChampionat, version, result)
            result
        }
        pages[page] = updated
        while (pages.size > 5) pages.remove(pages.keys.first())
        val favorites = if (!s.sportsScores) emptyList() else {
            val sides = cards.flatMap { event ->
                val game = event.board?.game
                if (game == null) emptyList() else listOfNotNull(game.home, game.away).mapNotNull { side ->
                    side.id?.let { Leagues.family(game.league) + ":" + it to side }
                }
            }.toMap()
            SportsScores.followed(s).map { team ->
                val side = sides[Leagues.family(team.league) + ":" + team.teamId] ?: cards.asSequence()
                    .mapNotNull { it.board?.game }.flatMap { g ->
                        listOfNotNull(g.home, g.away).filter { SportsScores.followsSide(team, g.league, it) }.asSequence()
                    }.firstOrNull()
                val fromDirectory = directory[team.league]?.teams?.firstOrNull { SportsScores.followsSide(team, team.league, it) }
                FavoriteTile(team, if (side?.logoUrl != null) side else fromDirectory ?: side)
            }.distinctBy { it.key }
        }
        return data.copy(events = cards, favorites = favorites)
    }
}

/** Request real on-air competitions first, then upcoming/other cards; no additional EPG scan. */
internal fun sportsStartupLeagues(events: List<EventTile>): List<String> =
    events.asSequence().sortedBy { when {
        it.state == GameState.LIVE && it.channels.isNotEmpty() -> 0
        it.state == GameState.PRE && it.channels.isNotEmpty() -> 1
        it.state == GameState.LIVE -> 2
        else -> 3
    } }.mapNotNull { it.guide?.leagueId ?: it.board?.game?.league }.distinct().take(96).toList()
