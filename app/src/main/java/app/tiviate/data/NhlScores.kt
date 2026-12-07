package app.tiviate.data

import app.tiviate.core.sports.Game
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Side
import java.text.SimpleDateFormat
import java.text.ParsePosition
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** NHL website JSON adapter. Not a licensed third-party API. Disabled by default.
 * Use only where authorized. No private guide, channel, device or account data is transmitted.
 * A valid empty day is distinct from a failed/incomplete response.
 */
internal object NhlJson {
    const val LEAGUE = "hockey/nhl"
    private fun text(o: JSONObject, field: String): String? =
        o.optString(field).takeIf { !o.isNull(field) && it.isNotBlank() && it != "null" }
    private fun localized(o: JSONObject, field: String): String? = o.optJSONObject(field)?.let { text(it, "default") }
        ?: if (o.opt(field) is String) text(o, field) else null
    private fun instant(value: String): Long {
        for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")) {
            val f = SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false; timeZone = TimeZone.getTimeZone("UTC")
            }
            val pos = ParsePosition(0)
            val date = f.parse(value, pos)
            if (date != null && pos.index == value.length) return date.time
        }
        error("Invalid NHL start time")
    }
    fun date(key: String): String {
        require(key.matches(Regex("[0-9]{8}")))
        val f = SimpleDateFormat("yyyyMMdd", Locale.US).apply { isLenient = false }
        check(f.format(requireNotNull(f.parse(key))) == key)
        return key.substring(0, 4) + "-" + key.substring(4, 6) + "-" + key.substring(6, 8)
    }
    private fun side(o: JSONObject, state: GameState, winner: Boolean): Side {
        val id = o.getLong("id"); check(id > 0)
        val abbrev = o.getString("abbrev"); check(abbrev.matches(Regex("[A-Z]{2,4}")))
        val common = localized(o, "commonName") ?: localized(o, "name") ?: localized(o, "teamName")
        val place = localized(o, "placeName")
        val full = if (place != null && common != null && !common.startsWith(place, true)) "$place $common" else common ?: place ?: abbrev
        val score = if (state == GameState.PRE || o.isNull("score")) null else o.optInt("score", -1).takeIf { it >= 0 }?.toString()
        return Side("nhl:$abbrev", full, common ?: abbrev, listOfNotNull(full, common, place?.let { p -> common?.let { "$p $it" } }, abbrev).distinct(),
            score, winner, SportsArtwork.httpsImage(text(o, "logo") ?: text(o, "teamLogo")))
    }

    fun games(body: String, key: String): List<Game> {
        val date = date(key)
        val root = JSONObject(body)
        check(root.optString("currentDate") == date) { "NHL returned another day" }
        val rows = root.getJSONArray("games")
        check(rows.length() <= 64)
        val ids = HashSet<Long>()
        return (0 until rows.length()).map { i ->
            val g = rows.getJSONObject(i)
            val id = g.getLong("id"); check(id > 0 && ids.add(id))
            check(g.getString("gameDate") == date) { "NHL game belongs to another day" }
            val start = instant(g.getString("startTimeUTC"))
            val eastern = TimeZone.getTimeZone("America/New_York")
            check(SportsCalendar.date(start, eastern) == key) { "NHL game outside Eastern day" }
            val schedule = g.optString("gameScheduleState", "OK")
            val postponed = schedule in setOf("PPD", "CNCL", "TBD", "SUSP")
            val state = if (postponed) GameState.PRE else when (g.getString("gameState")) {
                "FUT", "PRE" -> GameState.PRE
                "LIVE", "CRIT" -> GameState.LIVE
                "FINAL", "OFF" -> GameState.POST
                else -> error("Unknown NHL game state")
            }
            val h = g.getJSONObject("homeTeam")
            val a = g.getJSONObject("awayTeam")
            if (state != GameState.PRE) check(h.optInt("score", -1) >= 0 && a.optInt("score", -1) >= 0)
            val home = side(h, state, state == GameState.POST && h.optInt("score") > a.optInt("score"))
            val away = side(a, state, state == GameState.POST && a.optInt("score") > h.optInt("score"))
            val period = g.optJSONObject("periodDescriptor")
            val n = period?.optInt("number", 0) ?: 0
            val type = period?.optString("periodType")
            val periodLabel = when (type) { "OT" -> "OT"; "SO" -> "SO"; else -> if (n > 0) "P$n" else "" }
            val status = when {
                postponed -> schedule
                state == GameState.POST -> if (type == "OT" || type == "SO") "Final/$type" else "Final"
                state == GameState.LIVE -> {
                    val c = g.optJSONObject("clock")
                    val remaining = c?.let { text(it, "timeRemaining") }.orEmpty()
                    listOf(periodLabel, if (c?.optBoolean("inIntermission") == true) "Intermission" else remaining)
                        .filter { it.isNotBlank() }.joinToString(" ")
                }
                else -> null
            }
            val networks = g.optJSONArray("tvBroadcasts")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { row -> text(row, "network") } }.distinct().take(32)
            }.orEmpty()
            Game("nhl:$id", LEAGUE, start, null, false, state, status, "${away.name} @ ${home.name}", home, away, networks,
                timeValid = !postponed && !g.optBoolean("startTimeTBD"))
        }
    }

    fun directory(body: String): LeagueArtwork {
        val rows = JSONObject(body).getJSONArray("standings")
        check(rows.length() in 20..40)
        val teams = (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            val abbr = localized(row, "teamAbbrev") ?: error("Missing NHL abbreviation")
            check(abbr.matches(Regex("[A-Z]{2,4}")))
            val name = localized(row, "teamName") ?: error("Missing NHL team name")
            val common = localized(row, "teamCommonName") ?: name
            // A club abbreviation is shared by the standings and scoreboard; no guessed numeric IDs.
            Side("nhl:$abbr", name, common, listOf(name, common, abbr).distinct(), null, false,
                SportsArtwork.httpsImage(text(row, "teamLogo")))
        }
        check(teams.map { it.id }.distinct().size == teams.size)
        return LeagueArtwork(teams)
    }
}

internal class NhlScores(private val http: OkHttpClient, private val clock: () -> Long,
    private val disk: SportsPublicCache? = null) {
    private data class Entry(val at: Long, val games: List<Game>)
    private val lock = Mutex()
    private val entries = LinkedHashMap<String, Entry>(32, .75f, true)
    private val failures = HashMap<String, Long>()
    private var directory: Pair<Long, LeagueArtwork>? = null
    private var directoryFailure: Long? = null
    private var endpoint = ""
    private fun reset() {
        val value = SportsEndpoints.nhl.trimEnd('/')
        if (endpoint != value) {
            endpoint = value; entries.clear(); failures.clear(); directory = null; directoryFailure = null
        }
    }
    private fun key(date: String) = "${NhlJson.LEAGUE}|nhl:$date:$endpoint"
    private fun get(path: String): String = http.newCall(Request.Builder().url("$endpoint/$path")
        .header("Accept", "application/json").build()).execute().use { r ->
        SportsDiagnostics.info("NHL ${path.substringBefore('/')} HTTP ${r.code}")
        check(r.isSuccessful) { "HTTP ${r.code}" }
        val source = r.body.source()
        check(!source.request(2L * 1024 * 1024 + 1)) { "NHL response too large" }
        source.readUtf8()
    }
    private fun ttl(e: Entry, date: String, now: Long, open: Boolean): Long = when {
        e.games.any { it.state == GameState.LIVE || it.state == GameState.PRE && it.timeValid && it.startMs - now <= 15 * 60_000L } ->
            if (open) 60_000L else 5 * 60_000L
        date < SportsCalendar.date(now, TimeZone.getTimeZone("America/New_York")) -> 6 * 3_600_000L
        else -> 30 * 60_000L
    }
    private fun restore(date: String): Entry? {
        entries[date]?.let { return it }
        return disk?.readGames(key(date))?.let { (at, games) ->
            Entry(at, games).also { entries[date] = it }
        }
    }
    /** One request per date, at most maxRequests per pass. Return only usable whole days. */
    suspend fun days(dates: List<String>, cachedOnly: Boolean, open: Boolean, maxRequests: Int = 2): Map<String, List<Game>> =
        withContext(Dispatchers.IO) {
            lock.withLock {
                reset()
                val now = clock()
                val out = LinkedHashMap<String, List<Game>>()
                var budget = if (cachedOnly) 0 else maxRequests.coerceIn(0, 2)
                for (date in dates.distinct().take(32)) {
                    var e = restore(date)
                    val fresh = e != null && now - e.at in 0 until ttl(e, date, now, open)
                    if (!fresh && budget > 0 && (failures[date]?.let { now - it >= 5 * 60_000L } != false)) {
                        budget--
                        try {
                            val games = NhlJson.games(get("score/${NhlJson.date(date)}"), date)
                            e = Entry(now, games); entries[date] = e
                            failures.remove(date); disk?.writeGames(key(date), now, games)
                            SportsDiagnostics.info("NHL day=$date games=${games.size}")
                        } catch (x: CancellationException) { throw x }
                        catch (x: Exception) { failures[date] = now; SportsDiagnostics.failure("NHL", date, x); e = null }
                    }
                    if (e != null && now - e.at in 0 until ttl(e, date, now, open)) {
                        if (directory == null) directory = disk?.readDirectory("nhl-directory:$endpoint")
                        val clubs = directory?.second?.teams.orEmpty().associateBy { it.id }
                        out[date] = if (clubs.isEmpty()) e.games else e.games.map { g ->
                            fun decorate(side: Side?): Side? = side?.let { x ->
                                clubs[x.id]?.let { c -> x.copy(name = c.name, names = (x.names + c.names + c.name).distinct(),
                                    logoUrl = x.logoUrl ?: c.logoUrl) } ?: x
                            }
                            val home = decorate(g.home); val away = decorate(g.away)
                            g.copy(home = home, away = away, title = "${away?.name} @ ${home?.name}")
                        }
                    }
                }
                while (entries.size > 40) entries.remove(entries.keys.first())
                failures.entries.removeAll { now - it.value >= 5 * 60_000L }
                out
            }
        }
    data class Clubs(val artwork: LeagueArtwork?, val requested: Boolean)
    suspend fun clubs(cachedOnly: Boolean): Clubs = withContext(Dispatchers.IO) {
        lock.withLock {
            reset()
            val now = clock()
            val key = "nhl-directory:$endpoint"
            if (directory == null) directory = disk?.readDirectory(key)
            val old = directory
            if (old != null && now - old.first in 0 until 24 * 3_600_000L) return@withLock Clubs(old.second, false)
            if (cachedOnly || directoryFailure?.let { now - it < 15 * 60_000L } == true) return@withLock Clubs(old?.second, false)
            try {
                val value = NhlJson.directory(get("standings/now"))
                directory = now to value
                disk?.writeDirectory(key, now, value)
                directoryFailure = null
                Clubs(value, true)
            } catch (x: CancellationException) { throw x }
            catch (x: Exception) { directoryFailure = now; SportsDiagnostics.failure("NHL", "directory", x); Clubs(old?.second, true) }
        }
    }
}
