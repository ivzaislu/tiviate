package app.tiviate.data

import androidx.sqlite.db.SimpleSQLiteQuery
import app.tiviate.core.match.GameMatcher
import app.tiviate.core.match.QualityTag
import app.tiviate.core.match.Seen
import app.tiviate.core.match.SportsDetector
import app.tiviate.core.sports.EspnCatalogue
import app.tiviate.core.sports.EspnDays
import app.tiviate.core.sports.EspnJson
import app.tiviate.core.sports.Game
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.League
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.ProgrammeEntity
import app.tiviate.data.db.TiviateDatabase
import app.tiviate.data.db.chunkedIn
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** Where ESPN's public scoreboards live (tests point them at a local server). */
object SportsEndpoints {
    @Volatile var espn = "https://site.api.espn.com/apis/site/v2/sports"
    @Volatile var cricket = "https://site.web.api.espn.com/apis/site/v2/sports/cricket/scorepanel"
    @Volatile var khl = "https://khl.api.webcaster.pro/api/khl_mobile"
    @Volatile var nhl = "https://api-web.nhle.com/v1"
    @Volatile var matchTv = "https://matchtv.ru/api/v1/games/match-center"
    @Volatile var championat = "https://www.championat.com/stat/data"
    @Volatile var espnCore = "https://sports.core.api.espn.com/v2/sports"
}

/** The board's day tabs. */
enum class SportsDay(val offset: Int, override val english: String) : Labelled {
    YESTERDAY(-1, "Yesterday"), TODAY(0, "Today"), TOMORROW(1, "Tomorrow"),
}

/** A channel for a game, SHOWING IT ([Seen.SURE]) or MAYBE, and the guide programme that says so (none for a channel's own name). */
data class GameChannel(val channel: ChannelEntity, val seen: Seen, val programme: ProgrammeEntity?)

/**
 * A card: [channels] best first (at most 12), [followed] the ids of its sides the viewer follows, [dayMs] a time on its
 * local day (a game with no set time is on its US-Eastern date).
 */
data class BoardGame(val game: Game, val league: League, val channels: List<GameChannel>, val followed: Set<String>, val dayMs: Long)

/**
 * One day: My teams (their games from yesterday to tomorrow), then a row per picked league with games, live leagues
 * first. [failed]: a league's day couldn't be updated and shows its last games; [seenProgrammes]: guide programmes
 * shown as SHOWING IT, which the guide's own rows leave out.
 */
data class SportsBoard(val mine: List<BoardGame>, val leagues: List<Pair<League, List<BoardGame>>>, val failed: Boolean, val seenProgrammes: Set<Long>,
    val pending: Boolean = false)

data class FollowedTeam(val league: String, val teamId: String, val name: String) {
    /** As [AppSettings.sportsTeams] keeps it. */
    val stored: String get() = listOf(league, teamId, name).joinToString("\u001F")
}

/**
 * Scores and fixtures of the viewer's leagues from ESPN's public scoreboards, matched to the playlist's channels.
 * Off by default: until Settings → Sports turns it on nothing at all is sent. Asked only while Sports is on screen
 * (the screen calls [board]); answers stay in memory, per league and US-Eastern day, until stale (see [ttl]).
 */
class SportsScores(
    private val db: TiviateDatabase,
    http: OkHttpClient,
    private val settings: SettingsStore,
    private val guideVersion: suspend () -> Long,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> TimeZone = TimeZone::getDefault,
    private val country: () -> String = { Locale.getDefault().country },
    cacheDir: java.io.File? = null,
) {
    // An unreachable ESPN must not keep Sports on "Loading…" for long.
    private val http = http.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
    private val khl = KhlScores(this.http)
    private val disk = cacheDir?.let { SportsPublicCache(it, clock) }
    private val nhl = NhlScores(this.http, clock, disk)
    private val artwork = SportsArtworkDirectory(this.http, khl, clock, disk)
    private val clubIndex = SportsClubIndex(disk, clock)
    private val matchTv = MatchTvScores(this.http, clock, disk)
    private val championat = ChampionatScores(this.http, clock, disk)
    private val discovery = EspnDiscovery(this.http, clock, cacheDir)
    private val aggregate = EspnAggregateScores(this.http, clock, disk)
    val catalogueRevision = discovery.revision
    suspend fun refreshCatalogue() {
        val s = settings.settings.first()
        if (s.sportsScores || s.sportsArtwork == true) discovery.refreshOne()
    }

    private class Fetched(val atMs: Long, val games: List<Game>, val ok: Boolean)
    private class Matched(val atMs: Long, val channels: List<GameChannel>)

    /** By "league|yyyyMMdd". */
    private val fetched = ConcurrentHashMap<String, Fetched>()
    /** By "gameId|state", for [matchedFor] (playlist, guide version). */
    private val matched = HashMap<String, Matched>()
    private var matchedFor: Triple<Long, Long, Boolean>? = null
    // One board at a time, so two refreshes never ask for the same days.
    private val lock = Mutex()
    // History has its own lock/cache: it never holds up today's board or club directories.
    private val historyLock = Mutex()
    private val historyCache = LinkedHashMap<String, Fetched>(64, .75f, true)
    private var historyEndpoints = ""

    /** The board for [day], or null while scores are off (then nothing is asked). Without [playlistId] no channels are looked up. */
    suspend fun board(playlistId: Long?, day: SportsDay, progressive: Boolean = false,
        priority: List<String> = emptyList(), cachedOnly: Boolean = false, open: Boolean = true): SportsBoard? =
        boardForOffset(playlistId, day.offset, progressive, priority, cachedOnly, open, catalogueOnly = false)

    internal suspend fun boardForOffset(playlistId: Long?, day: Int, progressive: Boolean = true,
        priority: List<String> = emptyList(), cachedOnly: Boolean = false, open: Boolean = true,
        catalogueOnly: Boolean = true): SportsBoard? = withContext(Dispatchers.IO) {
        val s = settings.settings.first()
        if (!s.sportsScores) return@withContext null
        if (cachedOnly) build(s, playlistId, day, progressive, priority, true, open, catalogueOnly)
        else lock.withLock { build(s, playlistId, day, progressive, priority, false, open, catalogueOnly) }
    }

    /** Opt-in artwork is separate from scores: no channel names, titles or playlists leave the device.
     * KHL and RPL remain experimental opt-ins; no lookups of those leagues unless explicitly selected.
     */
    suspend fun teamArtwork(leagueIds: List<String>, cachedOnly: Boolean = false, open: Boolean = true,
        directoryOnly: Boolean = false, maxDirectoryRequests: Int = 2): Map<String, LeagueArtwork> {
        val s = settings.settings.first()
        if (!(s.sportsArtwork ?: s.sportsScores)) return emptyMap()
        val picked = leagues(s, country())
        val allowed = leagueIds.filter {
            Leagues.byId(it)?.event == false && it != Leagues.CRICKET_INTL &&
                providerLeagueEnabled(s, it) &&
                (it !in setOf(Leagues.KHL, Leagues.RPL) || it in picked)
        }.distinct().take(96)
        SportsDiagnostics.info("artwork requested=${leagueIds.size} allowed=${allowed.size} KHL=${Leagues.KHL in allowed} RPL=${Leagues.RPL in allowed}")
        val nativeResult = if (s.sportsNhl && NhlJson.LEAGUE in allowed) nhl.clubs(cachedOnly || maxDirectoryRequests <= 0) else null
        val native = nativeResult?.artwork
        val other = allowed.filterNot { it == NhlJson.LEAGUE && native != null }
        var budget = if (nativeResult?.requested == true) (maxDirectoryRequests - 1).coerceAtLeast(0) else maxDirectoryRequests
        val nativeMap = if (native != null) mapOf(NhlJson.LEAGUE to native) else emptyMap()
        if (s.sportsChampionat && !cachedOnly && budget > 0 && allowed.any(ChampionatJson::supports) &&
            championat.refresh(EspnDays.covering(clock(), clock() + 1), open)) budget--
        val russian = if (s.sportsChampionat) withContext(Dispatchers.IO) { championat.artwork(allowed) } else emptyMap()
        fun mergeRussian(base: Map<String, LeagueArtwork>): Map<String, LeagueArtwork> =
            (base.keys + russian.keys).associateWith { id ->
                val a = base[id]; val b = russian[id]
                when {
                    a == null -> b!!
                    b == null -> a
                    else -> LeagueArtwork(SportsArtwork.mergeTeams(id, a.teams, b.teams), a.logoUrl ?: b.logoUrl)
                }
            }
        // Fast cold-start path: team directories and the current daily cache, no history.
        if (directoryOnly) {
            val base = artwork.load(other.filterNot(Leagues::matchTvOnly), cachedOnly, budget) + nativeMap
            val tv = if (s.sportsMatchTv) withContext(Dispatchers.IO) { matchTv.artwork(allowed) } else emptyMap()
            val merged = (base.keys + tv.keys).associateWith { id ->
                val a = base[id]; val b = tv[id]
                when {
                    a == null -> b!!
                    b == null -> a
                    else -> LeagueArtwork(SportsArtwork.mergeTeams(id, a.teams, b.teams), a.logoUrl ?: b.logoUrl)
                }
            }
            return withContext(Dispatchers.IO) { clubIndex.enrich(s, allowed, mergeRussian(merged), cachedOnly) }
        }
        if (s.sportsMatchTv && !cachedOnly && allowed.any(MatchTvJson::supports)) {
            matchTv.refresh(EspnDays.covering(clock(), clock() + 1), maxRequests = 1, open = open)
        }
        val original = artwork.load(other.filterNot(Leagues::matchTvOnly), cachedOnly, budget) + nativeMap
        val aggregateTeams = withContext(Dispatchers.IO) { aggregate.artwork(allowed) }
        val extra = if (s.sportsMatchTv) withContext(Dispatchers.IO) { matchTv.artwork(allowed) } else emptyMap()
        val combined = mergeRussian(allowed.mapNotNull { id ->
            if (id == NhlJson.LEAGUE && native != null) return@mapNotNull id to native
            val base = original[id]
            val fromGames = aggregateTeams[id]
            val a = when {
                base == null -> fromGames
                fromGames == null -> base
                else -> LeagueArtwork(SportsArtwork.mergeTeams(id, base.teams, fromGames.teams), base.logoUrl ?: fromGames.logoUrl)
            }
            val b = extra[id]
            val value = when {
                a == null -> b
                b == null -> a
                else -> LeagueArtwork(SportsArtwork.mergeTeams(id, a.teams, b.teams), b.logoUrl ?: a.logoUrl)
            }
            value?.let { id to it }
        }.toMap())
        return withContext(Dispatchers.IO) { clubIndex.enrich(s, allowed, combined, cachedOnly) }
    }

    /** Recent results used only to enrich guide artwork; never promoted to live playback events.
     * Four date requests per call, newest first, bounded to eight relevant competitions and seven days.
     */
    suspend fun guideHistory(leagueIds: List<String>, cachedOnly: Boolean = false, open: Boolean = true): Map<String, List<Game>> = withContext(Dispatchers.IO) {
        val s = settings.settings.first()
        if (!(s.sportsArtwork ?: s.sportsScores)) return@withContext emptyMap()
        val picked = leagues(s, country())
        val ids = leagueIds.distinct().filter {
            Leagues.byId(it)?.event == false && it != Leagues.CRICKET_INTL &&
                providerLeagueEnabled(s, it) &&
                (it !in setOf(Leagues.KHL, Leagues.RPL) || it in picked)
        }.take(64)
        val now = clock()
        val from = SportsCalendar.start(now, -s.sportsPastDays.coerceIn(1, 14))
        val dates = EspnDays.covering(from, now).reversed()
        if (s.sportsMatchTv && !cachedOnly && ids.any(MatchTvJson::supports))
            matchTv.refresh(dates, maxRequests = 2, open = open)
        val nhlHistory = if (s.sportsNhl && NhlJson.LEAGUE in ids) nhl.days(dates, cachedOnly, open, maxRequests = 1) else emptyMap()
        val publicGames = if (s.sportsMatchTv) ids.associateWith { id ->
            if (MatchTvJson.supports(id)) dates.mapNotNull { date -> matchTv.games(id, date)?.let { date to it } }.toMap() else emptyMap()
        } else emptyMap()
        if (s.sportsChampionat && !cachedOnly && ids.any(ChampionatJson::supports))
            championat.refresh(dates, open)
        val preferredGames = ids.associateWith { id ->
            val extra = if (s.sportsChampionat && ChampionatJson.supports(id)) dates.mapNotNull { date ->
                championat.games(id, date, open)?.let { date to it }
            }.toMap() else emptyMap()
            publicGames[id].orEmpty() + extra + (if (id == NhlJson.LEAGUE) nhlHistory else emptyMap())
        }
        val aggregateSports = aggregateSports(s, ids.toSet())
        if (!cachedOnly && aggregateSports.isNotEmpty())
            aggregate.refresh(aggregateSports, dates, maxRequests = 1, open = open)
        val aggregateHistory = ids.associateWith { id ->
            dates.mapNotNull { date -> if (id.substringBefore('/') in aggregateSports)
                aggregate.games(id, date)?.let { date to it } else null }.toMap()
        }
        if (cachedOnly) {
            return@withContext ids.associateWith { id ->
                dates.flatMap { date ->
                    val key = "$id|$date"
                    restoreScore(key)
                    preferredGames[id]?.get(date) ?: aggregateHistory[id]?.get(date) ?: fetched[key]?.games.orEmpty()
                }.filter { it.state == GameState.POST && it.timeValid && it.startMs in from..now }.distinctBy { it.id }
            }
        }
        historyLock.withLock {
            val endpoints = SportsEndpoints.espn + "|" + SportsEndpoints.khl
            if (historyEndpoints != endpoints) { historyCache.clear(); historyEndpoints = endpoints }
            // Recent completed dates first, especially for KHL/RPL repeats. Keep today's date too.
            val preferred = ids.filter { it == Leagues.KHL || it == Leagues.RPL }
            val keys = (dates.take(2).flatMap { date -> preferred.map { "$it|$date" } } +
                dates.flatMap { date -> ids.map { "$it|$date" } }).distinct()
            val today = dates.firstOrNull().orEmpty()
            fun fresh(f: Fetched?, date: String) = f != null && now - f.atMs < (if (!f.ok) 15 * MIN else ttl(f, date, today, now))
            for (key in keys) {
                if (preferredGames[key.substringBefore('|')]?.containsKey(key.substringAfter('|')) == true ||
                    aggregateHistory[key.substringBefore('|')]?.containsKey(key.substringAfter('|')) == true) continue
                restoreScore(key)
                val live = fetched[key]
                if (live != null && live.ok && (historyCache[key]?.atMs ?: 0L) < live.atMs) historyCache[key] = live
            }
            val stale = keys.filter {
                val id = it.substringBefore('|'); val date = it.substringAfter('|')
                !Leagues.matchTvOnly(id) && preferredGames[id]?.containsKey(date) != true &&
                    aggregateHistory[id]?.containsKey(date) != true && !fresh(historyCache[it], date)
            }.sortedBy { historyCache[it]?.atMs ?: 0L }.take(if (s.sportsMatchTv) 2 else 4)
            for (key in stale) {
                val result = runCatching { fetch(key, now) }
                result.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                historyCache[key] = Fetched(now, result.getOrNull() ?: historyCache[key]?.games.orEmpty(), result.isSuccess)
                result.getOrNull()?.let { games ->
                    disk?.writeGames(key, now, games)
                    fetched.compute(key) { _, old -> if (old == null || old.atMs <= now) Fetched(now, games, true) else old }
                }
                SportsDiagnostics.fetch("history", key, result)
            }
            historyCache.keys.retainAll(keys.toSet())
            var retainedGames = historyCache.values.sumOf { it.games.size }
            while (historyCache.size > 512 || retainedGames > 8000) {
                historyCache.remove(historyCache.keys.first())?.let { retainedGames -= it.games.size }
            }
            ids.associateWith { id -> dates.flatMap { date ->
                preferredGames[id]?.get(date) ?: aggregateHistory[id]?.get(date) ?: historyCache["$id|$date"]?.games.orEmpty()
            }.filter { it.state == GameState.POST && it.timeValid && it.startMs in from..now }.distinctBy { it.id } }
        }
    }

    /** A game's page (hold OK → Game details, an imd-tv idea): ESPN's summary, asked only now; null while scores are off or when it can't be had. */
    suspend fun details(game: Game): GameDetails? = withContext(Dispatchers.IO) {
        if (!settings.settings.first().sportsScores || game.league == Leagues.CRICKET_INTL || game.league == Leagues.KHL ||
            (game.id.startsWith("matchtv:") || game.id.startsWith("championat:") || game.id.startsWith("nhl:")) || Leagues.matchTvOnly(game.league)) return@withContext null
        runCatching {
            http.newCall(Request.Builder().url("${SportsEndpoints.espn}/${game.league}/summary?event=${game.id}").build()).execute().use { r ->
                check(r.isSuccessful) { "HTTP ${r.code}" }
                GameDetails.parse(r.body.string())
            }
        }.getOrNull()
    }

    /** Follows [side] of [game] in every competition of its family ([Leagues.family]), or stops; true when it is now followed. */
    suspend fun toggleFollow(game: Game, side: Side): Boolean {
        val id = side.id ?: return false
        var following = false
        settings.update { s ->
            val same = followed(s).filter { followsSide(it, game.league, side) }.mapTo(HashSet()) { it.stored }
            following = same.isEmpty()
            s.copy(sportsTeams = if (following) s.sportsTeams + FollowedTeam(game.league, id, side.name).stored else s.sportsTeams - same)
        }
        return following
    }

    private suspend fun build(s: AppSettings, playlistId: Long?, day: Int, progressive: Boolean, priority: List<String>, cachedOnly: Boolean, open: Boolean, catalogueOnly: Boolean): SportsBoard {
        val started = android.os.SystemClock.elapsedRealtime()
        val now = clock()
        val tz = zone()
        val picked = leagues(s, country()).let { ids -> Leagues.ALL.filter { it.id in ids } }
        val follows = followed(s).filter { providerLeagueEnabled(s, it.league) }
        fun midnight(days: Int) = Calendar.getInstance(tz).run {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_MONTH, days)
            timeInMillis
        }
        val dayDates = EspnDays.covering(midnight(day), midnight(day + 1))
        val allDates = if (day in -1..1) EspnDays.covering(midnight(-1), midnight(2)) else dayDates
        val followLeagues = followLeagues(follows)
        val keys = (picked.flatMap { l -> dayDates.map { "${l.id}|$it" } } + followLeagues.flatMap { l -> allDates.map { "$l|$it" } })
            .distinct().filter { providerLeagueEnabled(s, it.substringBefore('|')) }
        val nhlDates = if (s.sportsNhl) keys.filter { it.substringBefore('|') == NhlJson.LEAGUE }
            .map { it.substringAfter('|') } else emptyList()
        val native = if (nhlDates.isEmpty()) emptyMap() else nhl.days(
            (dayDates.filter { it in nhlDates } + nhlDates).distinct(), cachedOnly, open)
            .mapKeys { (date, _) -> "${NhlJson.LEAGUE}|$date" }
        val champKeys = if (s.sportsChampionat) keys.filter { it !in native && ChampionatJson.supports(it.substringBefore('|')) } else emptyList()
        if (!cachedOnly && champKeys.isNotEmpty()) {
            val center = midnight(day) + (midnight(day + 1) - midnight(day)) / 2
            val preferred = SportsCalendar.date(center, ChampionatJson.moscow)
            championat.refresh((dayDates + allDates.filter { follows.isNotEmpty() }).distinct(), open, preferred)
        }
        val champ = champKeys.mapNotNull { key ->
            val id = key.substringBefore('|')
            championat.games(id, key.substringAfter('|'), open, allowEmpty = Leagues.matchTvOnly(id) && !s.sportsMatchTv)
                ?.let { key to it }
        }.toMap()
        val matchKeys = if (s.sportsMatchTv) keys.filter { it !in native && it !in champ && MatchTvJson.supports(it.substringBefore('|')) } else emptyList()
        if (!cachedOnly && matchKeys.isNotEmpty()) {
            val center = midnight(day) + (midnight(day + 1) - midnight(day)) / 2
            val mainDate = EspnDays.covering(center, center + 1).first()
            val requested = (listOf(mainDate).filter { it in dayDates } + dayDates + allDates.filter { follows.isNotEmpty() }).distinct()
            // A local TV day can straddle two Eastern days and three Moscow dates. Prioritize its main date.
            matchTv.refresh(requested, maxRequests = 3, open = open)
        }
        // Exactly one source per league/day; a missing/empty shared competition uses its original feed.
        // Match TV-only leagues are never sent to ESPN, even on failure.
        val supplied = matchKeys.mapNotNull { key ->
            matchTv.games(key.substringBefore('|'), key.substringAfter('|'))?.let { key to it }
        }.toMap().toMutableMap()
        supplied.putAll(champ)
        supplied.putAll(native)
        val groups = aggregateSports(s, picked.mapTo(HashSet()) { it.id } + followLeagues)
        if (!cachedOnly && groups.isNotEmpty()) aggregate.refresh(groups, dayDates, maxRequests = 2, open = open)
        for (key in keys) {
            val id = key.substringBefore('|')
            if (key !in supplied && id.substringBefore('/') in groups && !Leagues.matchTvOnly(id) && id != Leagues.KHL)
                aggregate.games(id, key.substringAfter('|'))?.let { supplied[key] = it }
        }
        // In the all-leagues mode, the broad board is driven by aggregated results and relevant leagues.
        // Missing competition-days are not claimed empty; the background queue probes them gradually.
        val unsupplied = keys.filter { it !in supplied && !Leagues.matchTvOnly(it.substringBefore('|')) }
        val priorityIds = (priority + followLeagues + Leagues.defaults(country()) + Leagues.KHL + Leagues.RPL).toSet()
        unsupplied.forEach(::restoreScore)
        val bulk = s.sportsAllLeagues || keys.size > 48
        val originalKeys = if (!bulk) unsupplied else unsupplied.filter { it.substringBefore('|') in priorityIds }
        val today = EspnDays.covering(now, now + 1).first()
        val ranks = (listOf(Leagues.KHL, Leagues.RPL) + priority).distinct().withIndex().associate { it.value to it.index }
        val ordered = if (!progressive) originalKeys else originalKeys.sortedWith(compareBy<String>(
            { if (fetched[it] == null) 0 else 1 },
            { ranks[it.substringBefore('|')] ?: Int.MAX_VALUE },
            { if (it.substringAfter('|') == today) 0 else 1 }))
        fun stale(k: String) = fetched[k].let { it == null || now - it.atMs >= ttl(it, k.substringAfter('|'), today, now) }
        val firstBatch = if (cachedOnly) emptyList() else if (!progressive && !bulk) ordered else ordered.filter(::stale).take(if (bulk) 4 else 8)
        val extraBatch = if (!cachedOnly && bulk) unsupplied.asSequence().filter { it !in firstBatch && it.substringBefore('|') !in priorityIds }
            .filter(::stale).sortedBy { fetched[it]?.atMs ?: 0L }.take(2).toList() else emptyList()
        val batch = firstBatch + extraBatch
        if (!cachedOnly) refresh(batch, now)
        val missingMatchTv = keys.filter { Leagues.matchTvOnly(it.substringBefore('|')) && it !in supplied }
        fun extraFailed(key: String): Boolean =
            (!s.sportsMatchTv || matchTv.failed(key.substringAfter('|'))) &&
                (!s.sportsChampionat || !ChampionatJson.supports(key.substringBefore('|')) || championat.failed(key.substringAfter('|')))
        val pending = progressive && (originalKeys.any { fetched[it] == null } ||
            groups.any { sport -> dayDates.any { date -> aggregate.pending(sport, date) } } ||
            missingMatchTv.any { !extraFailed(it) })
        val failed = originalKeys.any { fetched[it]?.ok == false } ||
            missingMatchTv.any(::extraFailed) ||
            (!progressive && !cachedOnly && originalKeys.any { fetched[it] == null })

        val local = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = tz }
        val days = (-14..14).associateWith { local.format(Date(midnight(it))) }
        // A game with no set time, or a tournament, is dated midnight in New York: its day is that date wherever the viewer is.
        fun dayOf(g: Game) = if (g.timeValid && !g.allDay) local.format(Date(g.startMs)) else EspnDays.covering(g.startMs, g.startMs + 1).first()
        fun on(g: Game, d: Int) = dayOf(g) == days[d] || (d == 0 && g.state == GameState.LIVE)
        // A Test or a race weekend comes back for every date it spans: once, as last told.
        fun games(league: String, dates: List<String>) =
            dates.sortedByDescending { date -> fetched["$league|$date"]?.atMs ?: 0L }.flatMap { date ->
                val key = "$league|$date"
                supplied[key] ?: fetched[key]?.let { entry ->
                    entry.games.filter { game -> game.state == GameState.POST ||
                        now - entry.atMs <= (if (game.allDay) 15 * MIN else 2 * MIN) ||
                        (game.state == GameState.PRE && (!game.timeValid || game.startMs >= now - 2 * MIN)) }
                }.orEmpty()
            }.distinctBy { it.id }

        fun followedIn(g: Game) = listOfNotNull(g.home, g.away).filter { side ->
            follows.any { followsSide(it, g.league, side) }
        }.mapNotNullTo(LinkedHashSet()) { it.id }
        val mine = if (follows.isEmpty()) emptyList() else (picked.map { it.id } + followLeagues).distinct()
            .flatMap { games(it, allDates) }.distinctBy { it.id }
            .filter { g -> followedIn(g).isNotEmpty() && (if (day in -1..1) (-1..1).any { on(g, it) } else on(g, day)) }
            .sortedWith(ORDER)
        val rows = picked.mapNotNull { l -> games(l.id, dayDates).filter { on(it, day) }.sortedWith(ORDER).takeIf { it.isNotEmpty() }?.let { l to it } }
            .sortedBy { (_, games) -> games.none { it.state == GameState.LIVE } }

        val horizon = SportsCalendar.start(now, s.sportsFutureDays.coerceIn(1, 14) + 1, tz)
        val toMatch = (mine + rows.flatMap { it.second }).distinctBy { it.id }.filter {
            if (catalogueOnly) it.timeValid && (it.state == GameState.LIVE ||
                it.state == GameState.PRE && it.startMs >= now - 2 * MIN && it.startMs < horizon)
            else matchable(it, now)
        }
        val channels = if (cachedOnly) emptyMap() else playlistId?.let {
            // In broad mode, match against the already prepared EPG catalogue first; do not launch
            // hundreds of new SQL guide searches in a single board refresh.
            if (bulk || catalogueOnly) matchCatalogue(it, toMatch, now, s.sportsBestQuality)
            else match(it, toMatch, now, s.sportsBestQuality)
        }.orEmpty()
        fun card(g: Game) = BoardGame(g, league(g), channels[g.id].orEmpty(), followedIn(g), local.parse(dayOf(g))!!.time + 12 * HOUR)
        SportsDiagnostics.info("board games=${mine.size + rows.sumOf { it.second.size }} requests=${batch.size} pending=$pending elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
        if (s.sportsChampionat && !cachedOnly) {
            val shown = (mine + rows.flatMap { it.second }).distinctBy { it.id }
            val selected = shown.filter { it.id.startsWith("championat:") }
            SportsDiagnostics.info("Championat board day=${days[day]} candidates=${champKeys.size} suppliedKeys=${champ.size} cards=${selected.size} linked=${selected.count { channels[it.id].orEmpty().isNotEmpty() }} total=${shown.size}")
        }
        return SportsBoard(
            mine = mine.map(::card),
            leagues = rows.map { (l, games) -> l to games.map(::card) },
            failed = failed,
            seenProgrammes = channels.values.flatten().filter { it.seen == Seen.SURE }.mapNotNullTo(HashSet()) { it.programme?.id },
            pending = pending,
        )
    }

    /** Lightweight early path: no ESPN requests, no EPG queries or history scan.
     * The current partial guide is enough to match channels; public fixtures may be shown
     * without a channel until the complete catalogue is ready.
     */
    internal suspend fun earlyChampionatBoard(playlistId: Long, day: Int, open: Boolean, refresh: Boolean = false): SportsBoard? =
        withContext(Dispatchers.IO) {
            val s = settings.settings.first()
            if (!s.sportsScores || !s.sportsChampionat || s.activePlaylistId != playlistId) return@withContext null
            lock.withLock {
                val now = clock()
                val tz = zone()
                val from = SportsCalendar.start(now, day, tz)
                val to = SportsCalendar.start(now, day + 1, tz)
                if (refresh) {
                    val dates = EspnDays.covering(if (day == 0) minOf(from, now - 8 * HOUR) else from, to)
                    championat.refresh(dates, open, SportsCalendar.date(from + (to - from) / 2, ChampionatJson.moscow))
                }
                val ids = leagues(s, country())
                val follows = followed(s)
                val games = championat.cachedWindow(from, to, open, includeLive = day == 0)
                    .filter { it.league in ids || follows.any { f -> f.league == it.league } }
                    .sortedWith(ORDER)
                val channels = matchCatalogue(playlistId, games.filter {
                    it.timeValid && (it.state == GameState.LIVE || it.state == GameState.PRE)
                }, now, s.sportsBestQuality)
                fun card(g: Game): BoardGame {
                    val followedIds = listOfNotNull(g.home, g.away).filter { side ->
                        follows.any { followsSide(it, g.league, side) }
                    }.mapNotNullTo(LinkedHashSet()) { it.id }
                    val date = SportsCalendar.start(g.startMs, 0, tz) + 12 * HOUR
                    return BoardGame(g, league(g), channels[g.id].orEmpty(), followedIds, date)
                }
                val cards = games.map(::card)
                val rows = cards.filter { it.game.league in ids }.groupBy { it.league }.map { it.key to it.value }
                SportsDiagnostics.info("Championat early board day=" + SportsCalendar.date(from, tz) +
                    " cards=" + cards.size + " linked=" + cards.count { it.channels.isNotEmpty() } + " refresh=$refresh")
                SportsBoard(cards.filter { it.followed.isNotEmpty() }, rows, false,
                    channels.values.flatten().filter { it.seen == Seen.SURE }.mapNotNullTo(HashSet()) { it.programme?.id },
                    pending = true)
            }
        }

    @Volatile internal var catalogueSnapshot: SportsCatalogSnapshot? = null
    private data class CatalogueMatchKey(val id: String, val league: String, val start: Long, val state: GameState,
        val title: String, val home: List<String>, val away: List<String>, val quality: Boolean, val minute: Long)
    private val catalogueMatches = LinkedHashMap<CatalogueMatchKey, List<GameChannel>>(128, .75f, true)
    private var indexedCatalogue: SportsCatalogSnapshot? = null
    private var indexedGuide: Map<String?, List<SportsGame>> = emptyMap()
    private var indexedUnknown: Map<Long, List<SportsGame>> = emptyMap()
    private suspend fun matchCatalogue(pid: Long, games: List<Game>, now: Long, bestQuality: Boolean): Map<String, List<GameChannel>> {
        val s = settings.settings.first()
        val snapshot = catalogueSnapshot?.takeIf { it.playlistId == pid && it.profileId == s.activeProfileId } ?: return emptyMap()
        if (indexedCatalogue !== snapshot) {
            indexedCatalogue = snapshot
            catalogueMatches.clear()
            indexedGuide = snapshot.games.filterNot { it.isShow }.groupBy { it.leagueId }
            indexedUnknown = indexedGuide[null].orEmpty().groupBy { it.programme.startMs / HOUR }
        }
        val byLeague = indexedGuide
        val out = LinkedHashMap<String, List<GameChannel>>()
        val unknownHours = indexedUnknown
        for (g in games) {
            val key = CatalogueMatchKey(g.id, g.league, g.startMs, g.state, g.title,
                g.home?.let { listOf(it.name, it.short) + it.names }.orEmpty(),
                g.away?.let { listOf(it.name, it.short) + it.names }.orEmpty(),
                bestQuality, if (g.state == GameState.LIVE) now / MIN else 0L)
            val cached = catalogueMatches[key]
            if (cached != null) {
                if (cached.isNotEmpty()) out[g.id] = cached
                continue
            }
            val l = league(g)
            val fromHour = (if (g.state == GameState.LIVE) now - 12 * HOUR else g.startMs - 120 * MIN) / HOUR
            val toHour = (if (g.state == GameState.LIVE) now else g.startMs + l.lateMin * MIN) / HOUR
            val candidates = (fromHour..toHour).flatMap { unknownHours[it].orEmpty() }
            val hits = (byLeague[g.league].orEmpty() + candidates).asSequence().filter { item ->
                val p = item.programme
                if (g.state == GameState.LIVE) p.startMs <= now && p.stopMs > now
                else p.startMs in g.startMs - 120 * MIN..g.startMs + l.lateMin * MIN && p.stopMs > g.startMs + 20 * MIN
            }.mapNotNull { item ->
                val p = item.programme
                if (SportsArtwork.datedReplay(p.title, p.startMs)) null
                else GameMatcher.programme(g, l, p.title, p.subtitle)?.let { seen -> item.channels.map { GameChannel(it, seen, p) } }
            }.flatten().distinctBy { it.channel.id }.sortedWith(compareBy(
                { it.seen != Seen.SURE }, { if (bestQuality) -QualityTag.rank(it.channel.name) else 0 }, { it.channel.sortIndex })).take(12).toList()
            catalogueMatches[key] = hits
            while (catalogueMatches.size > 2_500) catalogueMatches.remove(catalogueMatches.keys.first())
            if (hits.isNotEmpty()) out[g.id] = hits
        }
        return out
    }

    private fun aggregateSports(s: AppSettings, ids: Set<String>): Set<String> =
        ids.filter { !Leagues.matchTvOnly(it) && it != Leagues.KHL }.groupingBy { it.substringBefore('/') }.eachCount()
            .filter { (sport, count) -> sport in EspnCatalogue.aggregates && (s.sportsAllLeagues || count >= 12) }.keys

    /** Restore public results from a bounded disk cache without a network request. */
    private val diskChecked = ConcurrentHashMap.newKeySet<String>()
    private fun restoreScore(key: String) {
        if (fetched.containsKey(key) || !diskChecked.add(key)) return
        disk?.readGames(key)?.let { (at, games) -> fetched.putIfAbsent(key, Fetched(at, games, true)) }
    }

    /** At most two missing/stale scoreboards per pass; no EPG matching in the warm-up.
     * Recent and upcoming dates first, limited to selected/relevant competitions.
     */
    private var warmCursor = 0
    suspend fun warmWindow(priority: List<String>) = withContext(Dispatchers.IO) {
        val s = settings.settings.first()
        val art = s.sportsArtwork ?: s.sportsScores
        if (!s.sportsScores && !(art && (s.sportsMatchTv || s.sportsChampionat))) return@withContext
        val picked = leagues(s, country())
        val ids = (listOf(Leagues.KHL, Leagues.RPL) + priority + picked.sorted()).distinct()
            .filter { it in picked && Leagues.byId(it) != null }
        if (ids.isEmpty() && !(s.sportsMatchTv && priority.any(MatchTvJson::supports)) &&
            !(s.sportsChampionat && priority.any(ChampionatJson::supports))) return@withContext
        lock.withLock {
            val now = clock()
            val today = EspnDays.covering(now, now + 1).first()
            val dates = EspnDays.covering(SportsCalendar.start(now, -s.sportsPastDays.coerceIn(1, 14)),
                SportsCalendar.start(now, s.sportsFutureDays.coerceIn(1, 14) + 1)).distinct()
            val near = EspnDays.covering(now - 86_400_000L, now + 2 * 86_400_000L).toSet()
            val orderedDates = listOf(today) + dates.filter { it in near && it != today }.sortedDescending() +
                dates.filter { it !in near }.sortedBy { kotlin.math.abs(dates.indexOf(it) - dates.indexOf(today)) }
            if (s.sportsChampionat && (ids + priority).any(ChampionatJson::supports))
                championat.refresh(orderedDates, open = false)
            if (s.sportsMatchTv && (ids + priority).any(MatchTvJson::supports))
                matchTv.refresh(orderedDates, maxRequests = 2, open = false)
            if (!s.sportsScores) return@withLock
            val groups = aggregateSports(s, picked)
            if (groups.isNotEmpty()) aggregate.refresh(groups, orderedDates, maxRequests = 1, open = false)
            val nativeDates = if (s.sportsNhl && NhlJson.LEAGUE in ids)
                nhl.days(orderedDates, cachedOnly = false, open = false, maxRequests = 1).keys else emptySet()
            val keys = orderedDates.flatMap { date -> ids.map { "$it|$date" } }
            // Round-robin across all league/date pairs, while refreshing guide-relevant items first.
            // A fixed .take(16) permanently excluded later leagues.
            if (keys.isEmpty()) return@withLock
            val important = (priority + followed(s).map { it.league } + listOf(Leagues.KHL, Leagues.RPL)).toSet()
            fun eligible(k: String): Boolean {
                val id = k.substringBefore('|'); val date = k.substringAfter('|')
                if (Leagues.matchTvOnly(id) || id == NhlJson.LEAGUE && date in nativeDates) return false
                if (s.sportsChampionat && ChampionatJson.supports(id) && championat.games(id, date, false) != null) return false
                if (s.sportsMatchTv && MatchTvJson.supports(id) && matchTv.games(id, date) != null) return false
                if (id.substringBefore('/') in groups && aggregate.games(id, date) != null) return false
                restoreScore(k)
                val old = fetched[k]
                return old == null || now - old.atMs >= (if (!old.ok) 15 * MIN else if (date > today) 30 * MIN else if (date == today) 30 * MIN else ttl(old, date, today, now))
            }
            val fast = keys.asSequence().filter { it.substringBefore('|') in important }.firstOrNull(::eligible)
            var slow: String? = null
            repeat(minOf(keys.size, 96)) {
                if (slow == null) {
                    val key = keys[Math.floorMod(warmCursor++, keys.size)]
                    if (key != fast && eligible(key)) slow = key
                }
            }
            refresh(listOfNotNull(fast, slow), now)
        }
    }

    /** Asks for the stale ones of [keys] ("league|yyyyMMdd"), 4 at a time. True when one of [keys] couldn't be updated. */
    private suspend fun refresh(keys: List<String>, now: Long): Boolean {
        val today = EspnDays.covering(now, now + 1).first()
        val stale = keys.filter { k -> fetched[k].let { it == null || now - it.atMs >= ttl(it, k.substringAfter('|'), today, now) } }
        // Each experimental source is isolated from ESPN: a failed request cannot stop the other leagues.
        val (khlKeys, other) = stale.partition { it.substringBefore('|') == Leagues.KHL }
        val (rplKeys, espnKeys) = other.partition { it.substringBefore('|') == Leagues.RPL }
        coroutineScope {
            listOf(espnKeys, rplKeys, khlKeys).map { sourceKeys ->
                async {
                    for (batch in sourceKeys.chunked(if (sourceKeys === khlKeys) 1 else 4)) {
                        val results = coroutineScope { batch.map { k -> async {
                            val result = runCatching { fetch(k, now) }
                            result.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                            k to result
                        } }.awaitAll() }
                        for ((k, r) in results) {
                            fetched[k] = Fetched(now, r.getOrNull() ?: fetched[k]?.games.orEmpty(), r.isSuccess)
                            r.getOrNull()?.let { disk?.writeGames(k, now, it) }
                            SportsDiagnostics.fetch("scoreboard", k, r)
                        }
                        if (results.any { it.second.exceptionOrNull() is IOException }) {
                            // Defer unasked dates after a transport failure instead of retrying immediately.
                            for (key in sourceKeys) if (fetched[key] == null) fetched[key] = Fetched(now, emptyList(), false)
                            break
                        }
                    }
                }
            }.awaitAll()
        }
        // A long-running process must not retain old seasons or an unbounded number of scoreboards.
        val floor = EspnDays.covering(now - 15 * 24 * HOUR, now).first()
        fetched.keys.removeAll { it.substringAfter('|') < floor }
        diskChecked.removeAll { it.substringAfter('|') < floor }
        // Keep RAM bounded even with every competition selected. Empty responses cost only a small entry.
        val memoryEntries = fetched.entries.sortedBy { it.value.atMs }
        var entries = memoryEntries.size
        var gameCount = memoryEntries.sumOf { it.value.games.size }
        for (e in memoryEntries) {
            if (entries <= 1800 && gameCount <= 14_000) break
            if (fetched.remove(e.key, e.value)) { entries--; gameCount -= e.value.games.size; diskChecked.remove(e.key) }
        }
        return keys.any { fetched[it]?.ok != true }
    }

    /**
     * A league's day is asked again after a minute when its last request failed or a game is on (or about to start),
     * after 6 hours once past, else after 15 minutes. A tournament on all week has nothing to update by the minute.
     */
    private fun ttl(f: Fetched, date: String, today: String, now: Long): Long = when {
        !f.ok -> MIN
        f.games.any { (it.state == GameState.LIVE && !it.allDay) || (it.state == GameState.PRE && it.timeValid && it.startMs - now <= 15 * MIN) } -> MIN
        date < today -> 6 * HOUR
        else -> 15 * MIN
    }

    private fun fetch(key: String, now: Long): List<Game> {
        val league = key.substringBefore('|')
        val date = key.substringAfter('|')
        check(!Leagues.matchTvOnly(league)) { "Match TV-only league must not use ESPN" }
        if (league == Leagues.KHL) return khl.fetch(date, now)
        val panel = league == Leagues.CRICKET_INTL
        // limit=1000 cuts a college football day to 25 games; 300 keeps them all.
        val url = if (panel) "${SportsEndpoints.cricket}?dates=$date"
            else if (league == Leagues.RPL) "${SportsEndpoints.espn}/$league/scoreboard?dates=$date"
            else "${SportsEndpoints.espn}/$league/scoreboard?dates=$date&limit=300${Leagues.byId(league)?.query.orEmpty()}"
        return http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            SportsDiagnostics.info("scoreboard $league $date HTTP ${r.code}")
            check(r.isSuccessful) { "HTTP ${r.code}" }
            if (league == Leagues.RPL) {
                // A missing/unsupported scoreboard is a failed source, not a successful empty match day.
                val body = r.body.string()
                check(org.json.JSONObject(body).optJSONArray("events") != null) { "Invalid RPL scoreboard" }
                EspnJson.games(okio.Buffer().writeUtf8(body), league, now)
            } else {
                val source = r.body.source()
                check(!source.request(8L * 1024 * 1024 + 1)) { "Scoreboard response too large" }
                if (!panel && league.substringBefore('/') in EspnCatalogue.aggregates)
                    EspnJson.leagueIdentity(source.peek(), league)?.let { aggregate.registerIdentity(league, it) }
                EspnJson.games(source, league, now, if (panel) Leagues.CRICKET_CLASSES else null)
            }
        }
    }

    /** The channels for each of [games] (by id): kept 10 minutes per game and state, while the playlist, guide and order stay the same. */
    private suspend fun match(playlistId: Long, games: List<Game>, now: Long, bestQuality: Boolean): Map<String, List<GameChannel>> {
        val version = guideVersion()
        if (matchedFor != Triple(playlistId, version, bestQuality)) {
            matched.clear()
            matchedFor = Triple(playlistId, version, bestQuality)
        }
        matched.values.removeAll { now - it.atMs >= 10 * MIN }
        val todo = games.filter { "${it.id}|${it.state}" !in matched }
        if (todo.isNotEmpty()) {
            val found = channelsFor(playlistId, todo, now, bestQuality)
            for (g in todo) matched["${g.id}|${g.state}"] = Matched(now, found[g.id].orEmpty())
        }
        return games.associate { it.id to matched.getValue("${it.id}|${it.state}").channels }
    }

    /**
     * The guide, providers' event channels and the feed's networks, merged: one entry per guide channel, SHOWING IT first
     * ([bestQuality]: then 4K before FHD, HD and SD, so the best copy of a guide channel is the one kept), at most 12.
     */
    private suspend fun channelsFor(playlistId: Long, games: List<Game>, now: Long, bestQuality: Boolean): Map<String, List<GameChannel>> {
        val found = HashMap<String, MutableList<GameChannel>>()
        fun add(g: Game, c: ChannelEntity, seen: Seen, p: ProgrammeEntity? = null) {
            found.getOrPut(g.id) { ArrayList() } += GameChannel(c, seen, p)
        }

        // The guide: what is on now for live games; for later ones (a query per half-hour of kick-off) what starts around it.
        val hits = ArrayList<Triple<Game, ProgrammeEntity, Seen>>()
        val (live, later) = games.partition { it.state == GameState.LIVE }
        for (group in listOf(live).filter { it.isNotEmpty() } + later.groupBy { it.startMs / (30 * MIN) }.values) {
            val onNow = group.first().state == GameState.LIVE
            val from = if (onNow) now - 12 * HOUR else group.minOf { it.startMs } - 120 * MIN
            val to = if (onNow) now else group.maxOf { it.startMs + league(it).lateMin * MIN }
            val until = if (onNow) now else group.minOf { it.startMs } + 20 * MIN
            val terms = group.flatMap { GameMatcher.terms(it, league(it)) }.distinct()
            // 400 terms (800 arguments) stay under SQLite's 999 on Fire OS 7.
            val rows = terms.chunked(400).flatMap { db.epg().programmesRaw(guide(playlistId, from, to, until, it)) }.distinctBy { it.id }
            for (p in rows) for (g in group) {
                val fits = onNow || (p.startMs in g.startMs - 120 * MIN..g.startMs + league(g).lateMin * MIN && p.stopMs > g.startMs + 20 * MIN)
                if (fits && !SportsArtwork.datedReplay(p.title, p.startMs))
                    GameMatcher.programme(g, league(g), p.title, p.subtitle)?.let { hits += Triple(g, p, it) }
            }
        }
        val byRef = chunkedIn(hits.map { it.second.epgRef }.distinct()) { db.channels().byEpgRefs(playlistId, it) }.groupBy { it.epgRef }
        for ((g, p, seen) in hits) byRef[p.epgRef].orEmpty().forEach { add(g, it, seen, p) }

        // Providers' event channels named after the game ("NFL 05: Saints @ Bengals"): live, or starting within 6 hours.
        for (g in games) {
            if (g.state != GameState.LIVE && g.startMs - now > 6 * HOUR) continue
            for (side in listOfNotNull(g.home, g.away)) {
                // A college team's shortest name is its mascot ("Bulldogs"), which other schools share: its own name instead.
                val pool = if (league(g).guesses) side.names else listOf(side.short)
                val terms = GameMatcher.russianChannelTerms(side, league(g)).ifEmpty {
                    listOfNotNull(pool.filter { n -> n.count(Char::isLetter) >= 3 }.minByOrNull { it.length })
                }
                for (fts in terms.mapNotNull(ChannelRepository::ftsQuery).distinct()) {
                    db.channels().search(playlistId, fts, limit = 50).filter { GameMatcher.channelNamesGame(g, it.name) }.forEach { add(g, it, Seen.SURE) }
                }
            }
        }

        // The feed's networks: their own channels are a guess, left out when their guide has another game then (CBS and FOX are regional).
        val byNetwork = HashMap<String, List<ChannelEntity>>()
        for (g in games) for (network in g.networks) {
            val candidates = byNetwork.getOrPut(network) {
                GameMatcher.networkTerms(network).mapNotNull(ChannelRepository::ftsQuery).distinct()
                    .flatMap { db.channels().searchShortest(playlistId, it) }.distinctBy { it.id }
                    .filter { GameMatcher.network(network, it.name) }
            }
            if (candidates.isEmpty()) continue
            val at = if (g.state == GameState.LIVE) now else g.startMs + 20 * MIN
            val onAt = chunkedIn(candidates.mapNotNull { it.epgRef }.distinct()) { db.epg().programmesFor(it, at, at + 1) }.associateBy { it.epgRef }
            for (c in candidates) {
                val p = c.epgRef?.let(onAt::get)
                val another = p != null && (SportsArtwork.datedReplay(p.title, p.startMs) ||
                    SportsDetector.isNonMatchProgramme(p.title) ||
                    (SportsDetector.isMatchup(p.title, sportsChannel = false) || p.subtitle?.let { SportsDetector.isMatchup(it, sportsChannel = false) } == true) &&
                    GameMatcher.programme(g, league(g), p.title, p.subtitle) == null)
                if (!another) add(g, c, Seen.MAYBE)
            }
        }

        val favorites = db.favorites().observeKeys(playlistId).first().toSet()
        return found.mapValues { (_, list) ->
            list.sortedWith(
                compareBy({ it.seen != Seen.SURE }, { if (bestQuality) -QualityTag.rank(it.channel.name) else 0 }, { it.channel.stableKey !in favorites }, { it.channel.sortIndex }),
            )
                .distinctBy { it.channel.epgRef ?: "#${it.channel.id}" }.take(12)
        }
    }

    /** Programmes on the playlist's visible channels that start in [[from], [to]], are still on at [until] and name one of [terms]. */
    private fun guide(playlistId: Long, from: Long, to: Long, until: Long, terms: List<String>) = SimpleSQLiteQuery(
        """SELECT p.* FROM
           (SELECT DISTINCT c.epgRef FROM channel c WHERE c.playlistId = ? AND c.epgRef IS NOT NULL AND ${ChannelQuery.VISIBLE}) refs
           CROSS JOIN programme p INDEXED BY index_programme_epgRef_startMs
           JOIN epg_source s ON s.id = p.sourceId AND p.generation = s.activeGeneration
           WHERE p.epgRef = refs.epgRef AND p.startMs >= ? AND p.startMs <= ? AND p.stopMs > ?
             AND (${terms.joinToString(" OR ") { "p.title LIKE ? OR p.subtitle LIKE ?" }})""",
        (listOf<Any>(playlistId, from, to, until) + terms.flatMap { listOf(it, it) }).toTypedArray(),
    )

    companion object {
        private const val SEP = "\u001F"
        private const val MIN = 60_000L
        private const val HOUR = 3_600_000L
        /** Live, then coming up, then finished; each by start. */
        private val ORDER = compareBy<Game>({ if (it.state == GameState.LIVE) 0 else if (it.state == GameState.PRE) 1 else 2 }, { it.startMs })

        fun followed(s: AppSettings): List<FollowedTeam> = s.sportsTeams.mapNotNull { e ->
            e.split(SEP).takeIf { it.size == 3 }?.let { (league, id, name) -> FollowedTeam(league, id, name) }
        }.filter { providerLeagueEnabled(s, it.league) }.sortedBy { it.name }

        fun providerLeagueEnabled(s: AppSettings, id: String): Boolean =
            (id != Leagues.KHL || s.sportsKhl) &&
                (!Leagues.matchTvOnly(id) || s.sportsMatchTv || s.sportsChampionat && ChampionatJson.supports(id))

        /** Turn the KHL source off without changing All leagues or other saved choices. */
        fun toggleKhl(s: AppSettings, country: String): AppSettings {
            val enabled = Leagues.KHL in leagues(s, country)
            if (enabled) return s.copy(sportsKhl = false)
            return s.copy(sportsKhl = true, sportsLeagues = if (s.sportsAllLeagues) s.sportsLeagues
                else (s.sportsLeagues ?: Leagues.defaults(country)) + Leagues.KHL)
        }

        fun leagues(s: AppSettings, country: String): Set<String> =
            (if (s.sportsAllLeagues) Leagues.ALL.map { it.id } else s.sportsLeagues ?: Leagues.defaults(country))
                .filterTo(LinkedHashSet()) { providerLeagueEnabled(s, it) }

        /** IDs are exact within a source. Across sources, only a same-league exact alias may bridge a follow. */
        fun followsSide(team: FollowedTeam, leagueId: String, side: Side): Boolean {
            val id = side.id ?: return false
            if (Leagues.family(team.league) != Leagues.family(leagueId)) return false
            if (team.teamId == id) return true
            fun source(id: String) = when {
                id.startsWith("nhl:") -> "nhl"
                id.startsWith("matchtv:") -> "matchtv"
                id.startsWith("championat:") -> "championat"
                else -> "default"
            }
            if (team.league != leagueId || source(team.teamId) == source(id)) return false
            val saved = Side(team.teamId, team.name, team.name, listOf(team.name), null, false)
            val aliases = SportsArtwork.aliasKeys(saved, leagueId)
            return aliases.any { it in SportsArtwork.aliasKeys(side, leagueId) }
        }

        private fun league(g: Game) = Leagues.byId(g.league)!!

        /** Live, or later within 48 hours (the Tomorrow tab reaches that far); never by a made-up time ("TBD"). */
        private fun matchable(g: Game, now: Long) = g.timeValid && (g.state == GameState.LIVE || (g.state == GameState.PRE && g.startMs - now <= 48 * HOUR))

        /**
         * A club is fetched in its league, its country's cups and Europe (ESPN keeps its id in all of them); another team in its league.
         * shortcut: a club followed from a European game is fetched in Europe (and the leagues picked) only, as its own league isn't
         * known; keep the club's home league with the follow if viewers miss its league games.
         */
        private fun followLeagues(follows: List<FollowedTeam>): List<String> = follows.flatMap { f ->
            val country = f.league.substringAfter('/').substringBefore('.')
            listOf(f.league) + if (Leagues.family(f.league) != "soccer") emptyList() else Leagues.ALL.map { it.id }.filter { id ->
                id in Leagues.originalIds && (id.startsWith("soccer/uefa.") || (id.startsWith("soccer/$country.") && !id.last().isDigit()))
            }
        }.distinct().filter { Leagues.byId(it) != null }
    }
}
