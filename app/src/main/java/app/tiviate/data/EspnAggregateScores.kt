package app.tiviate.data

import app.tiviate.core.sports.EspnCatalogue
import app.tiviate.core.sports.EspnDays
import app.tiviate.core.sports.EspnJson
import app.tiviate.core.sports.Game
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

/** Aggregate response is shared across leagues, guide artwork and warm-up. Never treat an absent
 * league in a partial aggregate as a confirmed empty scoreboard. */
internal class EspnAggregateScores(private val http: OkHttpClient, private val clock: () -> Long, private val disk: SportsPublicCache?) {
    private data class Entry(val at: Long, val data: EspnJson.Aggregate) {
        val byLeague = data.games.groupBy { it.league }
    }
    private val entries = ConcurrentHashMap<String, Entry>()
    private val failed = ConcurrentHashMap<String, Long>()
    private val checked = ConcurrentHashMap.newKeySet<String>()
    private val lock = Mutex()
    private val numeric = ConcurrentHashMap<String, String>()
    private val conflicts = ConcurrentHashMap.newKeySet<String>()

    fun registerIdentity(league: String, id: String) {
        val sport = league.substringBefore('/')
        if (sport !in EspnCatalogue.aggregates || Leagues.byId(league) == null) return
        val key = "$sport|$id"
        val previous = numeric.putIfAbsent(key, league)
        if (previous != null && previous != league) conflicts.add(key)
    }
    private fun key(sport: String, date: String) = "${SportsEndpoints.espn}|$sport|$date"
    private fun entry(sport: String, date: String): Entry? {
        val key = key(sport, date)
        entries[key]?.let { return it.takeIf { e -> clock() - e.at in 0 until SPORTS_WEEK } }
        if (checked.add(key)) disk?.readAggregate(key)?.let { (at, data) ->
            val valid = data.copy(games = data.games.filter { it.league.substringBefore('/') == sport && Leagues.byId(it.league) != null })
            entries.putIfAbsent(key, Entry(at, valid))
        }
        return entries[key]
    }
    private fun ttl(e: Entry, date: String, today: String, open: Boolean): Long = when {
        date < today && e.data.games.none { it.state == GameState.LIVE } -> 6 * 3_600_000L
        open && date == today -> 60_000L
        else -> 30 * 60_000L
    }
    fun pending(sport: String, date: String): Boolean =
        entry(sport, date) == null && (failed[key(sport, date)]?.let { clock() - it >= 15 * 60_000L } ?: true)

    fun games(league: String, date: String): List<Game>? {
        val e = entry(league.substringBefore('/'), date) ?: return null
        val now = clock()
        return e.byLeague[league]?.filter {
            it.state == GameState.POST || now - e.at <= (if (it.allDay) 15 * 60_000L else 2 * 60_000L) ||
                (it.state == GameState.PRE && (!it.timeValid || it.startMs >= now - 2 * 60_000L))
        }?.takeIf { it.isNotEmpty() }
    }

    suspend fun refresh(sports: Set<String>, dates: List<String>, maxRequests: Int, open: Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            val now = clock()
            val today = EspnDays.covering(now, now + 1).first()
            val ordered = dates.distinct().flatMap { date ->
                sports.filter { it in EspnCatalogue.aggregates }.sortedBy { if (it == "soccer") "" else it }.map { it to date }
            }
            val batch = ordered.filter { (sport, date) ->
                val key = key(sport, date)
                (failed[key]?.let { now - it >= 15 * 60_000L } ?: true) &&
                    (entry(sport, date)?.let { now - it.at >= ttl(it, date, today, open) } ?: true)
            }.sortedWith(compareBy({ (sport, date) -> if (entry(sport, date) == null) 0 else 1 },
                { (sport, date) -> entry(sport, date)?.at ?: 0L })).take(maxRequests)
            for ((sport, date) in batch) {
                val key = key(sport, date)
                try {
                    val mapping = numeric.entries.filter { it.key.startsWith("$sport|") && it.key !in conflicts }
                        .associate { it.key.substringAfter('|') to it.value }
                    val url = "${SportsEndpoints.espn.trimEnd('/')}/$sport/all/scoreboard?dates=$date&limit=1000"
                    val data = http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                        check(r.isSuccessful) { "HTTP ${r.code}" }
                        val src = r.body.source()
                        check(!src.request(8L * 1024 * 1024 + 1)) { "ESPN aggregate too large" }
                        EspnJson.aggregate(src, sport, now, mapping)
                    }
                    entries[key] = Entry(now, data)
                    disk?.writeAggregate(key, now, data)
                    failed.remove(key)
                    SportsDiagnostics.info("ESPN aggregate $sport $date events=${data.events} games=${data.games.size} unmapped=${data.unmapped}")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { failed[key] = now; SportsDiagnostics.failure("ESPN aggregate", "$sport/$date", e) }
            }
            val floor = EspnDays.covering(now - SPORTS_WEEK - 86_400_000L, now).first()
            val ceiling = EspnDays.covering(now, now + SPORTS_WEEK + 86_400_000L).last()
            fun valid(key: String) = key.startsWith(SportsEndpoints.espn + "|") && key.substringAfterLast('|') in floor..ceiling
            entries.keys.removeAll { !valid(it) }; failed.keys.removeAll { !valid(it) }; checked.removeAll { !valid(it) }
            val oldest = entries.entries.sortedBy { it.value.at }
            var count = oldest.size
            var games = oldest.sumOf { it.value.data.games.size }
            for (e in oldest) {
                if (count <= 96 && games <= 10_000) break
                if (entries.remove(e.key, e.value)) { count--; games -= e.value.data.games.size; checked.remove(e.key) }
            }
        }
    }

    /** Logos/names from already loaded public scoreboards, with no additional team-directory call. */
    fun artwork(ids: List<String>): Map<String, LeagueArtwork> {
        val now = clock()
        val dates = EspnDays.covering(now - SPORTS_WEEK, now + SPORTS_WEEK)
        val sports = ids.map { it.substringBefore('/') }.distinct().filter { it in EspnCatalogue.aggregates }
        val all = sports.flatMap { sport -> dates.mapNotNull { date -> entry(sport, date) } }.sortedByDescending { it.at }
        return ids.mapNotNull { id ->
            val teams = all.flatMap { it.byLeague[id].orEmpty() }.flatMap { listOfNotNull(it.home, it.away) }
                .filter { it.id != null }.groupBy { it.id }.values.map { sides ->
                    val first = sides.first()
                    first.copy(names = sides.flatMap { it.names + it.name }.distinct(), score = null, winner = false,
                        logoUrl = sides.firstNotNullOfOrNull { it.logoUrl })
                }.take(500)
            if (teams.isEmpty()) null else id to LeagueArtwork(teams)
        }.toMap()
    }
}
