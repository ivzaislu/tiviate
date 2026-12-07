package app.tiviate.data

import app.tiviate.core.sports.Game
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import java.text.SimpleDateFormat
import java.util.Calendar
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
import org.json.JSONArray
import org.json.JSONObject

internal data class MatchTvDay(val games: List<Game>, val logos: Map<String, String> = emptyMap())

/** Daily aggregate endpoint. The date is Moscow time, unlike the ESPN Eastern-day keys.
 * Never use video links, betting data or names from the user's playlist in requests.
 */
internal object MatchTvJson {
    private val season = Regex("\\s+20\\d{2}(?:[-–]\\d{2,4})?\\b.*$")
    private fun JSONObject.text(key: String) = optString(key).takeIf { it.isNotBlank() && it != "null" }
    private fun logo(url: String?): String? = SportsArtwork.httpsImage(url)?.takeIf {
        val u = runCatching { java.net.URI(it) }.getOrNull()
        u?.userInfo == null && u?.host in setOf("s-cdn.sportbox.ru", "fb-cdn.matchtv.ru")
    }
    private val shared = setOf("soccer/eng.1", "soccer/esp.1", "soccer/ita.1", "soccer/ger.1", "soccer/fra.1",
        "soccer/por.1", "soccer/ned.1", "soccer/bel.1", "soccer/tur.1", Leagues.RPL, "soccer/usa.1",
        "soccer/eng.fa", "soccer/ger.2", "soccer/esp.2", "soccer/ita.2", "soccer/uefa.champions",
        "soccer/uefa.europa", "soccer/uefa.europa.conf", Leagues.KHL, "hockey/nhl", "basketball/nba")
    fun supports(id: String): Boolean = id in shared || Leagues.matchTvOnly(id)
    /** Explicit competition names, not a generic substring such as "Динамо" or "championship". */
    fun league(sport: String, name: String): String? {
        val n = season.replace(name.lowercase(Locale.ROOT).replace('ё', 'е'), "").trim().trimEnd('.')
        return when (sport) {
            "SOCCER" -> when (n) {
                "чемпионат англии", "английская премьер-лига", "апл" -> "soccer/eng.1"
                "чемпионат испании", "ла лига" -> "soccer/esp.1"
                "чемпионат италии", "серия а" -> "soccer/ita.1"
                "чемпионат германии", "бундеслига" -> "soccer/ger.1"
                "чемпионат франции", "лига 1" -> "soccer/fra.1"
                "чемпионат португалии" -> "soccer/por.1"
                "чемпионат нидерландов" -> "soccer/ned.1"
                "чемпионат бельгии" -> "soccer/bel.1"
                "чемпионат турции" -> "soccer/tur.1"
                "чемпионат россии", "мир российская премьер-лига", "мир рпл", "российская премьер-лига", "рпл" -> Leagues.RPL
                "млс" -> "soccer/usa.1"
                "кубок англии" -> "soccer/eng.fa"
                "вторая бундеслига" -> "soccer/ger.2"
                "сегунда" -> "soccer/esp.2"
                "серия b", "серия б" -> "soccer/ita.2"
                "лига чемпионов", "лига чемпионов уефа" -> "soccer/uefa.champions"
                "лига европы", "лига европы уефа" -> "soccer/uefa.europa"
                "лига конференций", "лига конференций уефа" -> "soccer/uefa.europa.conf"
                "чемпионат польши", "экстракласса" -> Leagues.EKSTRAKLASA
                else -> null
            }
            "HOCKEY" -> when (n) {
                "фонбет чемпионат кхл", "чемпионат кхл", "кхл" -> Leagues.KHL
                "нхл" -> "hockey/nhl"
                "вхл", "олимпбет чемпионат вхл", "olimpbet чемпионат вхл" -> Leagues.VHL
                "олимпбет чемпионат мхл", "olimpbet чемпионат мхл", "мхл" -> Leagues.MHL
                "жхл" -> Leagues.WHL
                else -> null
            }
            "BASKETBALL" -> when (n) {
                "единая лига втб" -> Leagues.VTB
                "нба" -> "basketball/nba"
                else -> null
            }
            else -> null
        }
    }
    fun parse(body: String, date: String): MatchTvDay {
        val root = JSONObject(body)
        val games = LinkedHashMap<String, Game>()
        val logos = LinkedHashMap<String, String>()
        val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).apply { isLenient = false }
        val offset = Regex("([+-]\\d{2}):(\\d{2})$")
        var visited = 0
        var groups = 0
        var total = 0
        fun walk(value: Any?, depth: Int) {
            check(depth <= 8 && ++visited <= 4000) { "Unexpected Match TV response" }
            when (value) {
                is JSONObject -> {
                    val championships = value.optJSONArray("championships")
                    if (championships == null) {
                        value.keys().forEach { key -> walk(value.opt(key), depth + 1) }
                        return
                    }
                    groups++
                    check(championships.length() <= 200)
                    for (i in 0 until championships.length()) {
                        val c = championships.optJSONObject(i) ?: continue
                        val events = c.optJSONArray("events") ?: continue
                        check(events.length() <= 1000)
                        for (j in 0 until events.length()) {
                            check(++total <= 1500)
                            val e = events.optJSONObject(j) ?: continue
                            val id = e.text("id") ?: continue
                            val rawDate = e.text("startTime") ?: continue
                            // Reject a response for a different date, including an API that ignores the parameter.
                            check(rawDate.take(10).replace("-", "") == date) { "Match TV date mismatch" }
                            val league = league(e.text("sport") ?: "", c.text("name") ?: "") ?: continue
                            if (e.text("type") != "TEAM_VS_TEAM" || e.optBoolean("isTimeKnown", false).not()) continue
                            val state = when (e.text("eventState")) {
                                "FUTURE" -> GameState.PRE
                                "LIVE", "BREAK" -> GameState.LIVE
                                "END" -> GameState.POST
                                else -> continue // postponed, cancelled and unknown states are never playable games
                            }
                            val start = runCatching { time.parse(offset.replace(rawDate, "$1$2"))?.time }.getOrNull() ?: continue
                            fun side(o: JSONObject?): Side? {
                                o ?: return null
                                val pid = o.text("id") ?: return null
                                val name = o.text("name") ?: return null
                                val score = if (state == GameState.PRE) null else o.optJSONObject("score")?.text("total")
                                return Side("matchtv:$pid", name, name, listOf(name), score,
                                    state == GameState.POST && o.optBoolean("isWinner"), logo(o.text("icon")))
                            }
                            val home = side(e.optJSONObject("homeParticipant")) ?: continue
                            val away = side(e.optJSONObject("guestParticipant")) ?: continue
                            if (home.id == away.id) continue
                            logo(c.text("icon"))?.let { logos[league] = it }
                            val status = when (state) {
                                GameState.POST -> "Final"
                                GameState.LIVE -> e.text("periodText") ?: e.text("liveTime")
                                GameState.PRE -> null
                            }
                            val game = Game("matchtv:$id", league, start, null, false, state, status,
                                "${home.name} - ${away.name}", home, away, emptyList())
                            games.putIfAbsent(game.id, game)
                        }
                    }
                }
                is JSONArray -> {
                    check(value.length() <= 300)
                    for (i in 0 until value.length()) walk(value.opt(i), depth + 1)
                }
            }
        }
        walk(root, 0)
        check(groups > 0) { "No Match TV competition groups" }
        return MatchTvDay(games.values.toList(), logos)
    }
}

internal class MatchTvScores(private val http: OkHttpClient, private val clock: () -> Long, private val disk: SportsPublicCache?) {
    private data class Entry(val at: Long, val day: MatchTvDay)
    private val entries = ConcurrentHashMap<String, Entry>()
    private data class Clubs(val at: Long, val value: LeagueArtwork)
    private val clubs = ConcurrentHashMap<String, Clubs>()
    private val checkedClubs = ConcurrentHashMap.newKeySet<String>()
    private fun clubKey(id: String) = SportsEndpoints.matchTv + "|" + id
    private fun knownClubs(id: String): Clubs? {
        val k = clubKey(id)
        clubs[k]?.takeIf { clock() - it.at in 0 until 30L * 86_400_000L }?.let { return it }
        if (checkedClubs.add(k)) disk?.readDirectory(k, matchTv = true)?.let { (at, value) ->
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
    @Synchronized private fun rememberClubs(id: String, sides: List<Side>, logo: String?, now: Long) {
        val old = knownClubs(id)
        val value = mergeClubs(old?.value, sides, logo)
        val same = old?.value?.let { it.logoUrl == value.logoUrl &&
            it.teams.associateBy { side -> side.id } == value.teams.associateBy { side -> side.id } } == true
        if (value.teams.isNotEmpty() && (!same || old == null || now - old.at >= 86_400_000L)) {
            clubs[clubKey(id)] = Clubs(now, value)
            disk?.writeDirectory(clubKey(id), now, value, matchTv = true)
        }
    }
    private val failures = ConcurrentHashMap<String, Long>()
    private val checkedDisk = ConcurrentHashMap.newKeySet<String>()
    private val lock = Mutex()
    private val moscow = TimeZone.getTimeZone("Europe/Moscow")
    private val eastern = TimeZone.getTimeZone("America/New_York")
    private fun day(ms: Long, tz: TimeZone = moscow) =
        SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = tz }.format(Date(ms))
    private fun dateRange(easternDay: String): Pair<Long, Long> {
        val format = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = eastern; isLenient = false }
        val from = requireNotNull(format.parse(easternDay)).time
        val to = Calendar.getInstance(eastern).apply { timeInMillis = from; add(Calendar.DAY_OF_MONTH, 1) }.timeInMillis
        return from to to
    }
    private fun dates(easternDay: String): List<String> {
        val (from, to) = dateRange(easternDay)
        return listOf(day(from), day(to - 1)).distinct()
    }
    private fun entry(date: String): Entry? {
        val key = "${SportsEndpoints.matchTv}|$date"
        entries[key]?.let { return it.takeIf { e -> clock() - e.at in 0 until SPORTS_WEEK } }
        if (checkedDisk.add(key)) disk?.readMatchTvDay(key)?.let { (at, value) ->
            val e = Entry(at, value); entries.putIfAbsent(key, e)
        }
        return entries[key]
    }
    private fun ttl(date: String, today: String, open: Boolean): Long =
        if (date < today) 6 * 3_600_000L else if (date == today && open) 60_000L else 30 * 60_000L

    /** Shared across league callers; one HTTP request per Moscow day per refresh window. */
    suspend fun refresh(easternDays: List<String>, maxRequests: Int, open: Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            val now = clock()
            val today = day(now)
            val requested = easternDays.flatMap(::dates).distinct()
            val stale = requested.filter { d ->
                val key = "${SportsEndpoints.matchTv}|$d"
                val failed = failures[key]
                (failed == null || now - failed >= 15 * 60_000L) &&
                    (entry(d)?.let { now - it.at >= ttl(d, today, open) } ?: true)
            }.take(maxRequests)
            for (d in stale) {
                val key = "${SportsEndpoints.matchTv}|$d"
                try {
                    val endpoint = SportsEndpoints.matchTv + "?date=$d"
                    val data = http.newCall(Request.Builder().url(endpoint).build()).execute().use { r ->
                        SportsDiagnostics.info("MatchTV $d HTTP ${r.code}")
                        check(r.isSuccessful) { "HTTP ${r.code}" }
                        val src = r.body.source()
                        check(!src.request(2L * 1024 * 1024 + 1)) { "Match TV response too large" }
                        MatchTvJson.parse(src.readUtf8(), d)
                    }
                    entries[key] = Entry(now, data)
                    failures.remove(key)
                    disk?.writeMatchTvDay(key, now, data)
                    for ((id, games) in data.games.groupBy { it.league }) {
                        rememberClubs(id, games.flatMap { listOfNotNull(it.home, it.away) }, data.logos[id], now)
                    }
                    SportsDiagnostics.info("MatchTV $d games=${data.games.size} leagues=${data.games.map { it.league }.distinct().size}")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { failures[key] = now; SportsDiagnostics.failure("MatchTV", d, e) }
            }
            val floor = day(now - 15 * 86_400_000L)
            val ceiling = day(now + 15 * 86_400_000L)
            val prefix = SportsEndpoints.matchTv + "|"
            fun valid(key: String) = key.startsWith(prefix) && key.substringAfterLast('|') in floor..ceiling
            entries.keys.removeAll { !valid(it) }; failures.keys.removeAll { !valid(it) }; checkedDisk.removeAll { !valid(it) }
        }
    }

    fun failed(easternDay: String): Boolean = dates(easternDay).any {
        val at = failures["${SportsEndpoints.matchTv}|$it"]
        at != null && clock() - at < 15 * 60_000L
    }

    /** Both Moscow days must be present for one Eastern day. An empty shared league falls back to its original feed. */
    fun games(league: String, easternDay: String): List<Game>? {
        val (from, to) = dateRange(easternDay)
        val dates = dates(easternDay)
        val values = dates.map { entry(it) ?: return null }
        val now = clock()
        val out = values.flatMap { e -> e.day.games.filter { g ->
            g.league == league && g.startMs in from until to &&
                (g.state == GameState.POST || now - e.at <= 2 * 60_000L ||
                    (g.state == GameState.PRE && g.startMs >= now))
        } }.distinctBy { it.id }
        return out.takeIf { it.isNotEmpty() || Leagues.matchTvOnly(league) }
    }

    fun artwork(ids: List<String>): Map<String, LeagueArtwork> {
        val now = clock()
        val dates = (-7..7).map { day(now + it * 86_400_000L) }.distinct()
        val values = dates.mapNotNull(::entry).sortedByDescending { it.at }.map { it.day }
        val games = values.flatMap { it.games }.groupBy { it.league }
        return ids.mapNotNull { id ->
            if (!MatchTvJson.supports(id)) return@mapNotNull null
            val sides = games[id].orEmpty().flatMap { listOfNotNull(it.home, it.away) }
            val logo = values.firstNotNullOfOrNull { it.logos[id] }
            val value = mergeClubs(knownClubs(id)?.value, sides, logo)
            if (sides.isNotEmpty()) rememberClubs(id, sides, logo, now)
            if (value.teams.isEmpty()) null else id to value
        }.toMap()
    }
}
