package app.tiviate.data

import app.tiviate.core.sports.Game
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Website JSON, experimental opt-in. Use only where authorized.
 * Request dates only. Never persist raw responses, advertisements or broadcast URLs.
 */
internal object ChampionatJson {
    val moscow: TimeZone = TimeZone.getTimeZone("Europe/Moscow")
    private val round = Regex("\\.\\s*\\d+[-–]й тур$")
    private fun JSONObject.text(key: String) = optString(key).takeIf { !isNull(key) && it.isNotBlank() && it != "null" }
    private fun image(url: String?): String? = SportsArtwork.httpsImage(url)?.takeIf {
        val uri = runCatching { java.net.URI(it) }.getOrNull()
        uri != null && uri.host == "img.championat.com" && uri.userInfo == null &&
            uri.path?.contains("/nopic/") != true && uri.rawQuery == null
    }
    // Exact competition names from captured responses, not a fuzzy match on a club.
    private val mapped = mapOf(
        "football|англия — премьер-лига" to "soccer/eng.1",
        "football|англия — чемпионшип" to "soccer/eng.2",
        "football|кубок англии" to "soccer/eng.fa",
        "football|испания — ла лига" to "soccer/esp.1",
        "football|испания — сегунда" to "soccer/esp.2",
        "football|италия — серия а" to "soccer/ita.1",
        "football|италия — серия b" to "soccer/ita.2",
        "football|германия — бундеслига" to "soccer/ger.1",
        "football|германия — вторая бундеслига" to "soccer/ger.2",
        "football|франция — лига 1" to "soccer/fra.1",
        "football|португалия — примейра" to "soccer/por.1",
        "football|нидерланды — эредивизия" to "soccer/ned.1",
        "football|турция — суперлига" to "soccer/tur.1",
        "football|сша — major league soccer" to "soccer/usa.1",
        "football|шотландия — премьер-лига" to "soccer/sco.1",
        "football|альфа-банк российская премьер-лига" to Leagues.RPL,
        "football|лига чемпионов" to "soccer/uefa.champions",
        "football|польша — экстракласса" to Leagues.EKSTRAKLASA,
        "hockey|фонбет чемпионат кхл" to Leagues.KHL,
        "hockey|нхл — регулярный чемпионат" to NhlJson.LEAGUE,
        "hockey|olimpbet чемпионат россии вхл" to Leagues.VHL,
        "hockey|olimpbet мхл — регулярный чемпионат" to Leagues.MHL,
        "basketball|нба — регулярный чемпионат" to "basketball/nba",
        "basketball|единая лига втб" to Leagues.VTB,
    )
    private val supported = mapped.values.toSet()
    fun supports(id: String): Boolean = id in supported
    fun league(sport: String, name: String): String? =
        mapped[sport + "|" + round.replace(name.lowercase(Locale.ROOT).trim(), "")]?.takeIf { Leagues.byId(it) != null }
    fun parse(body: String, day: String): MatchTvDay {
        val root = JSONObject(body)
        val nav = root.getJSONObject("nav")
        check(nav.getJSONObject("prev").getString("date") == NhlJson.date(SportsCalendar.day(day, -1)) &&
            nav.getJSONObject("next").getString("date") == NhlJson.date(SportsCalendar.day(day, 1))) { "Championat day mismatch" }
        val value = root.get("matches")
        if (value is org.json.JSONArray && value.length() == 0) return MatchTvDay(emptyList())
        val sports = value as? JSONObject ?: error("Invalid Championat sports")
        val games = LinkedHashMap<String, Game>()
        val logos = LinkedHashMap<String, String>()
        val local = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = moscow }
        var count = 0
        check(sports.length() <= 64)
        for (sport in sports.keys()) {
            val group = sports.optJSONObject(sport) ?: continue
            if (group.optString("label") != sport) continue
            val tournaments = group.optJSONObject("tournaments") ?: continue
            check(tournaments.length() <= 300)
            for (key in tournaments.keys()) {
                val t = tournaments.optJSONObject(key) ?: continue
                val tournament = t.optLong("id", -1)
                if (tournament <= 0 || key != "$sport-$tournament") continue
                val league = league(sport, t.text("name_tournament") ?: t.text("name") ?: "") ?: continue
                val rows = t.optJSONArray("matches") ?: continue
                for (i in 0 until rows.length()) {
                    check(++count <= 2000)
                    val m = rows.optJSONObject(i) ?: continue
                    val id = m.optLong("id", -1)
                    if (id <= 0 || m.optString("type") != "stat") continue
                    val seconds = m.optLong("pub_date", -1)
                    if (seconds !in 946684800L..4102444800L) continue
                    val start = seconds * 1000L
                    // Source dates are Moscow-local, then partitioned by Eastern and device-local days.
                    if (SportsCalendar.date(start, moscow) != day ||
                        local.format(Date(start)) != m.optString("date") + " " + m.optString("time")) continue
                    val flags = m.optJSONObject("flags") ?: continue
                    val status = m.optJSONObject("status") ?: continue
                    val label = status.optString("label")
                    val state = when {
                        label == "fin" && flags.optInt("is_played") == 1 -> GameState.POST
                        label == "dns" && flags.optInt("live") == 0 -> GameState.PRE
                        flags.optInt("live") == 1 && label in setOf("1t", "2t", "3t", "4t", "half", "ot", "bul", "et", "pen", "live") -> GameState.LIVE
                        else -> continue
                    }
                    val teams = m.optJSONArray("teams") ?: continue
                    if (teams.length() != 2) continue
                    val score = m.optJSONObject("score")
                    fun side(index: Int, field: String): Side? {
                        val team = teams.optJSONObject(index) ?: return null
                        val teamId = team.optLong("id", -1)
                        val name = team.text("name") ?: return null
                        if (teamId <= 0 || name.length > 200) return null
                        val points = if (state == GameState.PRE) null else score?.optInt(field, -1)?.takeIf { it >= 0 }?.toString()
                        return Side("championat:$teamId", name, name, listOf(name), points,
                            state == GameState.POST && team.optInt("winner") == 1, image(team.text("icon")))
                    }
                    val home = side(0, "totalHome") ?: continue
                    val away = side(1, "totalAway") ?: continue
                    if (home.id == away.id || state != GameState.PRE && (home.score == null || away.score == null)) continue
                    val game = Game("championat:$sport:$id", league, start, null, false, state,
                        if (state == GameState.PRE) null else status.text("name")?.take(100),
                        home.name + " - " + away.name, home, away, emptyList())
                    games.putIfAbsent(game.id, game)
                    image(t.text("img"))?.let { logos[league] = it }
                }
            }
        }
        return MatchTvDay(games.values.toList(), logos)
    }
}

/** One daily response for every selected league, using the bounded public cache in a disjoint namespace. */
internal class ChampionatScores(private val http: OkHttpClient, private val clock: () -> Long,
    private val disk: SportsPublicCache? = null) {
    private data class Entry(val at: Long, val day: MatchTvDay)
    private val entries = ConcurrentHashMap<String, Entry>()
    private data class Clubs(val at: Long, val value: LeagueArtwork)
    private val clubs = ConcurrentHashMap<String, Clubs>()
    private val clubsChecked = ConcurrentHashMap.newKeySet<String>()
    private fun clubKey(id: String) = "championat|" + SportsEndpoints.championat + "|" + id
    private fun knownClubs(id: String): Clubs? {
        val k = clubKey(id)
        clubs[k]?.let { if (clock() - it.at in 0 until 30L * 86_400_000L) return it }
        if (clubsChecked.add(k)) disk?.readDirectory(k, longLived = true)?.let { (at, value) ->
            clubs.putIfAbsent(k, Clubs(at, value))
        }
        return clubs[k]?.takeIf { clock() - it.at in 0 until 30L * 86_400_000L }
    }
    private fun mergeClubs(old: LeagueArtwork?, sides: List<Side>, logo: String?): LeagueArtwork {
        val teams = (sides + old?.teams.orEmpty()).filter { it.id != null }.groupBy { it.id }.values.map { group ->
            val first = group.first()
            first.copy(names = group.flatMap { it.names + it.name + it.short }.distinct().take(24),
                logoUrl = group.firstNotNullOfOrNull { it.logoUrl }, score = null, winner = false)
        }.take(500)
        return LeagueArtwork(teams, logo ?: old?.logoUrl)
    }
    private fun rememberClubs(day: MatchTvDay, now: Long) {
        for ((id, games) in day.games.groupBy { it.league }) {
            val old = knownClubs(id)
            val value = mergeClubs(old?.value, games.flatMap { listOfNotNull(it.home, it.away) }, day.logos[id])
            // Team order may change between matches: compare by identity, not ordering.
            val same = old?.value?.let { it.logoUrl == value.logoUrl &&
                it.teams.associateBy { side -> side.id } == value.teams.associateBy { side -> side.id } } == true
            if (value.teams.isNotEmpty() && (!same || old == null || now - old.at >= 86_400_000L)) {
                clubs[clubKey(id)] = Clubs(now, value)
                disk?.writeDirectory(clubKey(id), now, value, longLived = true)
            }
        }
    }
    private val checked = ConcurrentHashMap.newKeySet<String>()
    private val failures = ConcurrentHashMap<String, Long>()
    private val lock = Mutex()
    private val eastern = TimeZone.getTimeZone("America/New_York")
    private var lastRequest: Long? = null
    @Volatile private var blockedUntil = 0L
    private var lastEndpoint = ""
    private fun key(date: String) = "championat|" + SportsEndpoints.championat + "|" + date
    private fun range(date: String): Pair<Long, Long> {
        val parser = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = eastern; isLenient = false }
        val from = requireNotNull(parser.parse(date)).time
        return from to SportsCalendar.start(from, 1, eastern)
    }
    private fun days(date: String): List<String> {
        val (from, to) = range(date)
        return listOf(SportsCalendar.date(from, ChampionatJson.moscow),
            SportsCalendar.date(to - 1, ChampionatJson.moscow)).distinct()
    }
    private fun entry(date: String): Entry? {
        val k = key(date)
        entries[k]?.let { return it.takeIf { e -> clock() - e.at in 0 until SPORTS_WEEK } }
        if (checked.add(k)) disk?.readMatchTvDay(k)?.let { (at, day) -> entries.putIfAbsent(k, Entry(at, day)) }
        return entries[k]
    }
    /** Moscow midnight must not freeze a fixture that is still in progress on the device's day. */
    private fun active(g: Game, now: Long): Boolean =
        g.state != GameState.POST && g.timeValid && g.startMs in (now - 8 * 3_600_000L)..(now + 15 * 60_000L)
    private fun activeDate(date: String, e: Entry?, now: Long): Boolean {
        val today = SportsCalendar.date(now, ChampionatJson.moscow)
        if (date == today) return true
        // Bootstrap yesterday during the midnight overlap; once loaded, only unfinished
        // matches need the short refresh interval, not all completed results.
        val overlaps = date == SportsCalendar.day(today, -1) &&
            now - SportsCalendar.start(now, 0, ChampionatJson.moscow) < 4 * 3_600_000L
        return if (e == null) overlaps else e.day.games.any { active(it, now) }
    }
    private fun ttl(date: String, now: Long, open: Boolean, e: Entry?): Long =
        when {
            activeDate(date, e, now) -> if (open) 60_000L else 5 * 60_000L
            date < SportsCalendar.date(now, ChampionatJson.moscow) -> 6 * 3_600_000L
            else -> 30 * 60_000L
        }
    /** At most one request per pass and five seconds between calls, without sleeping on UI refresh. */
    suspend fun refresh(easternDays: List<String>, open: Boolean, preferredMoscowDay: String? = null): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            val now = clock()
            val endpoint = SportsEndpoints.championat
            if (lastEndpoint != endpoint) {
                lastEndpoint = endpoint; entries.clear(); checked.clear(); failures.clear(); clubs.clear(); clubsChecked.clear()
                lastRequest = null; blockedUntil = 0L
            }
            if (now < blockedUntil || lastRequest?.let { now - it < 5_000L } == true) return@withLock false
            val today = SportsCalendar.date(now, ChampionatJson.moscow)
            val requested = easternDays.flatMap(::days).distinct().take(34)
            val ordered = requested.sortedBy { d -> when {
                d == preferredMoscowDay -> 0
                d != today && activeDate(d, entry(d), now) -> 1
                d == today -> 2
                else -> 3
            } }
            val date = ordered.firstOrNull { d ->
                failures[key(d)]?.let { now - it >= 15 * 60_000L } != false &&
                    (entry(d)?.let { now - it.at !in 0 until ttl(d, now, open, it) } ?: true)
            } ?: return@withLock false
            lastRequest = now
            val k = key(date)
            try {
                val result = http.newCall(Request.Builder().url(endpoint + "/" + NhlJson.date(date))
                    .header("Accept", "application/json").build()).execute().use { r ->
                    SportsDiagnostics.info("Championat $date HTTP " + r.code)
                    if (r.code == 403 || r.code == 429) {
                        val seconds = r.header("Retry-After")?.toLongOrNull()?.coerceIn(0, 86_400L) ?: 0L
                        blockedUntil = now + maxOf(60 * 60_000L, seconds * 1000L)
                    }
                    check(r.isSuccessful) { "HTTP " + r.code }
                    val src = r.body.source()
                    check(!src.request(4L * 1024 * 1024 + 1)) { "Championat response too large" }
                    ChampionatJson.parse(src.readUtf8(), date)
                }
                entries[k] = Entry(now, result); failures.remove(k)
                disk?.writeMatchTvDay(k, now, result)
                rememberClubs(result, now)
                SportsDiagnostics.info("Championat day=$date games=" + result.games.size + " leagues=" + result.games.map { it.league }.distinct().size)
            } catch (x: CancellationException) { throw x }
            catch (x: Exception) { failures[k] = now; SportsDiagnostics.failure("Championat", date, x) }
            val floor = SportsCalendar.day(today, -16)
            val ceiling = SportsCalendar.day(today, 16)
            fun valid(k: String) = k.startsWith("championat|$endpoint|") && k.substringAfterLast('|') in floor..ceiling
            entries.keys.removeAll { !valid(it) }; checked.removeAll { !valid(it) }; failures.keys.removeAll { !valid(it) }
            true
        }
    }
    fun failed(date: String): Boolean = clock() < blockedUntil || days(date).any {
        failures[key(it)]?.let { at -> clock() - at < 15 * 60_000L } == true
    }
    fun games(league: String, easternDay: String, open: Boolean, allowEmpty: Boolean = false): List<Game>? {
        val now = clock()
        val (from, to) = range(easternDay)
        val values = days(easternDay).map { d ->
            val e = entry(d) ?: return null
            val age = now - e.at
            // A neighbouring day with only stable fixtures does not invalidate a live day.
            // Still require both dates, and fall back when a relevant live result is stale.
            val relevant = e.day.games.filter { it.league == league && it.startMs in from until to }
            val liveLimit = if (open) 2 * 60_000L else 5 * 60_000L
            val usable = if (relevant.any { active(it, now) }) liveLimit
                else if (d < SportsCalendar.date(now, ChampionatJson.moscow)) 6 * 3_600_000L
                else 30 * 60_000L
            if (age !in 0 until usable) return null
            if (relevant.any { it.state == GameState.PRE && it.startMs < now - 2 * 60_000L && active(it, now) }) return null
            e
        }
        val out = values.flatMap { e -> e.day.games.filter { g ->
            g.league == league && g.startMs in from until to &&
                (g.state == GameState.POST ||
                    g.state == GameState.LIVE && active(g, now) && now - e.at < (if (open) 2 * 60_000L else 5 * 60_000L) ||
                    g.state == GameState.PRE && g.startMs >= now - 2 * 60_000L)
        } }.distinctBy { it.id }
        return out.takeIf { it.isNotEmpty() || allowEmpty }
    }
    /** Partial local-day view for the early card producer. An absent neighbouring date
     * must not hide valid already downloaded matches. Never claims full coverage.
     */
    fun cachedWindow(from: Long, to: Long, open: Boolean, includeLive: Boolean): List<Game> {
        val now = clock()
        val first = SportsCalendar.date(if (includeLive) minOf(from, now - 8 * 3_600_000L) else from, ChampionatJson.moscow)
        val last = SportsCalendar.date(to - 1, ChampionatJson.moscow)
        val days = generateSequence(first) { SportsCalendar.day(it, 1) }.take(4).takeWhile { it <= last }
        val liveLimit = if (open) 2 * 60_000L else 5 * 60_000L
        return days.mapNotNull(::entry).flatMap { e ->
            val age = now - e.at
            e.day.games.asSequence().filter { g ->
                val live = g.state == GameState.LIVE && active(g, now) && age in 0 until liveLimit
                (g.startMs in from until to || includeLive && live) &&
                    when (g.state) {
                        GameState.LIVE -> live
                        GameState.PRE -> g.startMs >= now - 2 * 60_000L && age in 0 until 30 * 60_000L
                        GameState.POST -> age in 0 until 6 * 3_600_000L
                    }
            }
        }.distinctBy { it.id }.toList()
    }

    fun artwork(ids: List<String>): Map<String, LeagueArtwork> {
        val today = SportsCalendar.date(clock(), ChampionatJson.moscow)
        (-1..1).forEach { entry(SportsCalendar.day(today, it)) }
        val prefix = "championat|" + SportsEndpoints.championat + "|"
        val values = entries.entries.filter { it.key.startsWith(prefix) && clock() - it.value.at in 0 until SPORTS_WEEK }
            .map { it.value }.sortedByDescending { it.at }.map { it.day }
        val byLeague = values.flatMap { it.games }.groupBy { it.league }
        return ids.mapNotNull { id ->
            if (!ChampionatJson.supports(id)) return@mapNotNull null
            val sides = byLeague[id].orEmpty().flatMap { listOfNotNull(it.home, it.away) }
            val value = mergeClubs(knownClubs(id)?.value, sides, values.firstNotNullOfOrNull { it.logos[id] })
            if (value.teams.isEmpty()) null else id to value
        }.toMap()
    }
}
