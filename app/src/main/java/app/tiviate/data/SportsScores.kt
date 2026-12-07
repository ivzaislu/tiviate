package app.tiviate.data

import androidx.sqlite.db.SimpleSQLiteQuery
import app.tiviate.core.match.GameMatcher
import app.tiviate.core.match.QualityTag
import app.tiviate.core.match.Seen
import app.tiviate.core.match.SportsDetector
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
    @Volatile var matchTv = "https://matchtv.ru/api/v1/games/match-center"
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
    private val artwork = SportsArtworkDirectory(this.http, khl, clock, disk)
    private val matchTv = MatchTvScores(this.http, clock, disk)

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
        priority: List<String> = emptyList(), cachedOnly: Boolean = false): SportsBoard? = withContext(Dispatchers.IO) {
        val s = settings.settings.first()
        if (!s.sportsScores) return@withContext null
        if (cachedOnly) build(s, playlistId, day, progressive, priority, true)
        else lock.withLock { build(s, playlistId, day, progressive, priority, false) }
    }

    /** Opt-in artwork is separate from scores: no channel names, titles or playlists leave the device.
     * KHL and RPL remain experimental opt-ins; no lookups of those leagues unless explicitly selected.
     */
    suspend fun teamArtwork(leagueIds: List<String>, cachedOnly: Boolean = false, open: Boolean = true): Map<String, LeagueArtwork> {
        val s = settings.settings.first()
        if (!(s.sportsArtwork ?: s.sportsScores)) return emptyMap()
        val picked = leagues(s, country())
        val allowed = leagueIds.filter {
            Leagues.byId(it)?.event == false && it != Leagues.CRICKET_INTL &&
                (!Leagues.matchTvOnly(it) || s.sportsMatchTv) &&
                (it !in setOf(Leagues.KHL, Leagues.RPL) || it in picked)
        }.distinct().take(24)
        SportsDiagnostics.info("artwork requested=${leagueIds.size} allowed=${allowed.size} KHL=${Leagues.KHL in allowed} RPL=${Leagues.RPL in allowed}")
        if (s.sportsMatchTv && !cachedOnly && allowed.any(MatchTvJson::supports)) {
            matchTv.refresh(EspnDays.covering(clock(), clock() + 1), maxRequests = 1, open = open)
        }
        val original = artwork.load(allowed.filterNot(Leagues::matchTvOnly), cachedOnly)
        if (!s.sportsMatchTv) return original
        val extra = withContext(Dispatchers.IO) { matchTv.artwork(allowed) }
        return allowed.mapNotNull { id ->
            val a = original[id]; val b = extra[id]
            val value = when {
                a == null -> b
                b == null -> a
                else -> LeagueArtwork(SportsArtwork.mergeTeams(id, a.teams, b.teams), b.logoUrl ?: a.logoUrl)
            }
            value?.let { id to it }
        }.toMap()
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
                (!Leagues.matchTvOnly(it) || s.sportsMatchTv) &&
                (it !in setOf(Leagues.KHL, Leagues.RPL) || it in picked)
        }.take(8)
        val now = clock()
        val from = now - SPORTS_WEEK
        val dates = EspnDays.covering(from, now).reversed()
        if (s.sportsMatchTv && !cachedOnly && ids.any(MatchTvJson::supports))
            matchTv.refresh(dates, maxRequests = 2, open = open)
        val publicGames = if (s.sportsMatchTv) ids.associateWith { id ->
            if (MatchTvJson.supports(id)) dates.mapNotNull { date -> matchTv.games(id, date)?.let { date to it } }.toMap() else emptyMap()
        } else emptyMap()
        if (cachedOnly) {
            return@withContext ids.associateWith { id ->
                dates.flatMap { date ->
                    val key = "$id|$date"
                    restoreScore(key)
                    publicGames[id]?.get(date) ?: fetched[key]?.games.orEmpty()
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
                restoreScore(key)
                val live = fetched[key]
                if (live != null && live.ok && (historyCache[key]?.atMs ?: 0L) < live.atMs) historyCache[key] = live
            }
            val stale = keys.filter {
                val id = it.substringBefore('|'); val date = it.substringAfter('|')
                !Leagues.matchTvOnly(id) && publicGames[id]?.containsKey(date) != true && !fresh(historyCache[it], date)
            }.take(if (s.sportsMatchTv) 2 else 4)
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
            while (historyCache.size > 72) historyCache.remove(historyCache.keys.first())
            ids.associateWith { id -> dates.flatMap { date ->
                publicGames[id]?.get(date) ?: historyCache["$id|$date"]?.games.orEmpty()
            }.filter { it.state == GameState.POST && it.timeValid && it.startMs in from..now }.distinctBy { it.id } }
        }
    }

    /** A game's page (hold OK → Game details, an imd-tv idea): ESPN's summary, asked only now; null while scores are off or when it can't be had. */
    suspend fun details(game: Game): GameDetails? = withContext(Dispatchers.IO) {
        if (!settings.settings.first().sportsScores || game.league == Leagues.CRICKET_INTL || game.league == Leagues.KHL ||
            game.id.startsWith("matchtv:") || Leagues.matchTvOnly(game.league)) return@withContext null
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

    private suspend fun build(s: AppSettings, playlistId: Long?, day: SportsDay, progressive: Boolean, priority: List<String>, cachedOnly: Boolean): SportsBoard {
        val started = android.os.SystemClock.elapsedRealtime()
        val now = clock()
        val tz = zone()
        val picked = leagues(s, country()).let { ids -> Leagues.ALL.filter { it.id in ids } }
        val follows = followed(s).filter { s.sportsMatchTv || !Leagues.matchTvOnly(it.league) }
        fun midnight(days: Int) = Calendar.getInstance(tz).run {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_MONTH, days)
            timeInMillis
        }
        val dayDates = EspnDays.covering(midnight(day.offset), midnight(day.offset + 1))
        val allDates = EspnDays.covering(midnight(-1), midnight(2)) // My teams: yesterday to tomorrow
        val followLeagues = followLeagues(follows)
        val keys = (picked.flatMap { l -> dayDates.map { "${l.id}|$it" } } + followLeagues.flatMap { l -> allDates.map { "$l|$it" } })
            .distinct().filter { s.sportsMatchTv || !Leagues.matchTvOnly(it.substringBefore('|')) }
        val matchKeys = if (s.sportsMatchTv) keys.filter { MatchTvJson.supports(it.substringBefore('|')) } else emptyList()
        if (!cachedOnly && matchKeys.isNotEmpty()) {
            val mainDate = EspnDays.covering(now + day.offset * 24 * HOUR, now + day.offset * 24 * HOUR + 1).first()
            val requested = (listOf(mainDate).filter { it in dayDates } + dayDates + allDates.filter { follows.isNotEmpty() }).distinct()
            // A local TV day can straddle two Eastern days and three Moscow dates. Prioritize its main date.
            matchTv.refresh(requested, maxRequests = 3, open = true)
        }
        // Exactly one source per league/day; a missing/empty shared competition uses its original feed.
        // Match TV-only leagues are never sent to ESPN, even on failure.
        val supplied = matchKeys.mapNotNull { key ->
            matchTv.games(key.substringBefore('|'), key.substringAfter('|'))?.let { key to it }
        }.toMap()
        val originalKeys = keys.filter { it !in supplied && !Leagues.matchTvOnly(it.substringBefore('|')) }
        originalKeys.forEach(::restoreScore)
        val today = EspnDays.covering(now, now + 1).first()
        val ranks = (listOf(Leagues.KHL, Leagues.RPL) + priority).distinct().withIndex().associate { it.value to it.index }
        val ordered = if (!progressive) originalKeys else originalKeys.sortedWith(compareBy<String>(
            { if (fetched[it] == null) 0 else 1 },
            { ranks[it.substringBefore('|')] ?: Int.MAX_VALUE },
            { if (it.substringAfter('|') == today) 0 else 1 }))
        val batch = if (cachedOnly) emptyList() else if (!progressive) ordered else ordered.filter { k ->
            fetched[k].let { it == null || now - it.atMs >= ttl(it, k.substringAfter('|'), today, now) }
        }.take(8)
        if (!cachedOnly) refresh(batch, now)
        val missingMatchTv = keys.filter { Leagues.matchTvOnly(it.substringBefore('|')) && it !in supplied }
        val pending = progressive && (originalKeys.any { fetched[it] == null } ||
            missingMatchTv.any { !matchTv.failed(it.substringAfter('|')) })
        val failed = originalKeys.any { fetched[it]?.ok == false } ||
            missingMatchTv.any { matchTv.failed(it.substringAfter('|')) } ||
            (!progressive && !cachedOnly && originalKeys.any { fetched[it] == null })

        val local = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = tz }
        val days = SportsDay.entries.associateWith { local.format(Date(midnight(it.offset))) }
        // A game with no set time, or a tournament, is dated midnight in New York: its day is that date wherever the viewer is.
        fun dayOf(g: Game) = if (g.timeValid && !g.allDay) local.format(Date(g.startMs)) else EspnDays.covering(g.startMs, g.startMs + 1).first()
        fun on(g: Game, d: SportsDay) = dayOf(g) == days[d] || (d == SportsDay.TODAY && g.state == GameState.LIVE)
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
            .filter { g -> followedIn(g).isNotEmpty() && SportsDay.entries.any { on(g, it) } }
            .sortedWith(ORDER)
        val rows = picked.mapNotNull { l -> games(l.id, dayDates).filter { on(it, day) }.sortedWith(ORDER).takeIf { it.isNotEmpty() }?.let { l to it } }
            .sortedBy { (_, games) -> games.none { it.state == GameState.LIVE } }

        val toMatch = (mine + rows.flatMap { it.second }).distinctBy { it.id }.filter { matchable(it, now) }
        val channels = if (cachedOnly) emptyMap() else playlistId?.let { match(it, toMatch, now, s.sportsBestQuality) }.orEmpty()
        fun card(g: Game) = BoardGame(g, league(g), channels[g.id].orEmpty(), followedIn(g), local.parse(dayOf(g))!!.time + 12 * HOUR)
        SportsDiagnostics.info("board games=${mine.size + rows.sumOf { it.second.size }} requests=${batch.size} pending=$pending elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
        return SportsBoard(
            mine = mine.map(::card),
            leagues = rows.map { (l, games) -> l to games.map(::card) },
            failed = failed,
            seenProgrammes = channels.values.flatten().filter { it.seen == Seen.SURE }.mapNotNullTo(HashSet()) { it.programme?.id },
            pending = pending,
        )
    }

    /** Restore public results from a bounded disk cache without a network request. */
    private fun restoreScore(key: String) {
        if (fetched.containsKey(key)) return
        disk?.readGames(key)?.let { (at, games) -> fetched.putIfAbsent(key, Fetched(at, games, true)) }
    }

    /** At most two missing/stale scoreboards per pass; no EPG matching in the warm-up.
     * Recent and upcoming dates first, limited to selected/relevant competitions.
     */
    suspend fun warmWindow(priority: List<String>) = withContext(Dispatchers.IO) {
        val s = settings.settings.first()
        val art = s.sportsArtwork ?: s.sportsScores
        if (!s.sportsScores && !(art && s.sportsMatchTv)) return@withContext
        val picked = leagues(s, country())
        val ids = (listOf(Leagues.KHL, Leagues.RPL) + priority + picked.sorted()).distinct()
            .filter { it in picked && Leagues.byId(it) != null }.take(16)
        if (ids.isEmpty() && !(s.sportsMatchTv && priority.any(MatchTvJson::supports))) return@withContext
        lock.withLock {
            val now = clock()
            val today = EspnDays.covering(now, now + 1).first()
            val dates = EspnDays.covering(now - SPORTS_WEEK, now + SPORTS_WEEK).distinct()
            val near = EspnDays.covering(now - 86_400_000L, now + 2 * 86_400_000L).toSet()
            val orderedDates = listOf(today) + dates.filter { it in near && it != today }.sortedDescending() +
                dates.filter { it !in near }.sortedBy { kotlin.math.abs(dates.indexOf(it) - dates.indexOf(today)) }
            if (s.sportsMatchTv && (ids + priority).any(MatchTvJson::supports))
                matchTv.refresh(orderedDates, maxRequests = 2, open = false)
            if (!s.sportsScores) return@withLock
            val keys = orderedDates.flatMap { date -> ids.map { "$it|$date" } }.filter { key ->
                val id = key.substringBefore('|')
                !Leagues.matchTvOnly(id) && !(s.sportsMatchTv && MatchTvJson.supports(id) && matchTv.games(id, key.substringAfter('|')) != null)
            }
            keys.forEach(::restoreScore)
            val batch = keys.filter { k ->
                val old = fetched[k]
                old == null || now - old.atMs >= (if (!old.ok) 15 * MIN else if (k.substringAfter('|') > today) 30 * MIN else ttl(old, k.substringAfter('|'), today, now))
            }.sortedBy { if (fetched[it] == null) 0 else 1 }.take(2)
            refresh(batch, now)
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
        fetched.keys.removeAll { it.substringAfter('|') < EspnDays.covering(now - 8 * 24 * HOUR, now).first() }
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
            } else EspnJson.games(r.body.source(), league, now, if (panel) Leagues.CRICKET_CLASSES else null)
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
                if (fits) GameMatcher.programme(g, league(g), p.title, p.subtitle)?.let { hits += Triple(g, p, it) }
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
                val another = p != null && (SportsDetector.isMatchup(p.title, sportsChannel = false) || p.subtitle?.let { SportsDetector.isMatchup(it, sportsChannel = false) } == true) &&
                    GameMatcher.programme(g, league(g), p.title, p.subtitle) == null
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
        }.filter { s.sportsMatchTv || !Leagues.matchTvOnly(it.league) }.sortedBy { it.name }

        fun leagues(s: AppSettings, country: String): Set<String> =
            (s.sportsLeagues ?: Leagues.defaults(country)).filterTo(LinkedHashSet()) { s.sportsMatchTv || !Leagues.matchTvOnly(it) }

        /** IDs are exact within a source. Across sources, only a same-league exact alias may bridge a follow. */
        fun followsSide(team: FollowedTeam, leagueId: String, side: Side): Boolean {
            val id = side.id ?: return false
            if (Leagues.family(team.league) != Leagues.family(leagueId)) return false
            if (team.teamId == id) return true
            if (team.league != leagueId || team.teamId.startsWith("matchtv:") == id.startsWith("matchtv:")) return false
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
                id.startsWith("soccer/uefa.") || (id.startsWith("soccer/$country.") && !id.last().isDigit())
            }
        }.distinct().filter { Leagues.byId(it) != null }
    }
}
