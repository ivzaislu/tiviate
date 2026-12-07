package app.tiviate.data

import app.tiviate.core.match.GameMatcher
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import java.text.Normalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Presentation metadata only. Never creates a Game or claims the TV programme is live. */
data class LeagueArtwork(val teams: List<Side>, val logoUrl: String? = null)
data class GuideArtwork(val league: String, val first: Side, val second: Side)

internal object SportsArtwork {
    private val marks = Regex("\\p{Mn}+")
    private val nonWord = Regex("[^\\p{L}\\p{N}]+")
    private val separators = Regex("\\s+(?:[-–—/]|vs?\\.?|против|at|@)\\s+", RegexOption.IGNORE_CASE)
    private val clubWords = setOf("fc", "afc", "acf", "cf", "hc", "hk", "fk", "sc", "ac", "fk", "pfc", "хк", "фк", "фкк")
    private fun fold(text: String): String = nonWord.replace(
        marks.replace(Normalizer.normalize(text.lowercase().replace("ł", "l").replace("ß", "ss"), Normalizer.Form.NFD), ""), " ").trim()
    private fun bare(text: String): String = fold(text).split(' ').dropWhile { it in clubWords }.dropLastWhile { it in clubWords }.joinToString(" ")

    private val extraHints = mapOf(
        Leagues.KHL to listOf("кхл", "khl"),
        Leagues.RPL to listOf("рпл", "мир рпл", "российская премьер лига"),
        "soccer/uefa.europa.conf" to listOf("liga konferencji uefa", "liga konferencji", "лига конференций", "uefa conference league"),
        "soccer/uefa.champions" to listOf("liga mistrzow", "лига чемпионов", "uefa champions league"),
        "soccer/uefa.europa" to listOf("liga europy", "лига европы", "uefa europa league"),
        "soccer/eng.1" to listOf("английская премьер лига", "апл"),
        "soccer/ger.1" to listOf("бундеслига"),
        "soccer/ita.1" to listOf("серия а"),
        "soccer/esp.1" to listOf("ла лига"),
    )
    private val hints = Leagues.ALL.filter { !it.event && it.id != Leagues.CRICKET_INTL }.associate { league ->
        league.id to (league.words + extraHints[league.id].orEmpty()).map(::fold).filter { it.length >= 3 }.distinct()
    }
    fun league(title: String, category: String?): String? {
        val text = " " + fold(title + " " + category.orEmpty()) + " "
        val matches = hints.flatMap { (id, names) -> names.filter { " $it " in text }.map { id to it } }
        // Do not mistake "2. Bundesliga" for Bundesliga or a nested name for another league.
        val specific = matches.filter { m -> matches.none { n -> n.first != m.first && " ${m.second} " in " ${n.second} " && n.second.length > m.second.length } }
        return specific.map { it.first }.distinct().singleOrNull()
    }

    fun httpsImage(value: String?): String? = value?.trim()?.let { if (it.startsWith("//")) "https:$it" else it }
        ?.takeIf { it.startsWith("https://") && it.length <= 2048 }

    fun espnDirectory(body: String): LeagueArtwork {
        val sports = JSONObject(body).getJSONArray("sports")
        val leagues = sports.getJSONObject(0).getJSONArray("leagues")
        val league = leagues.getJSONObject(0)
        val rows = league.getJSONArray("teams")
        check(rows.length() in 1..500) { "Unexpected ESPN team directory" }
        fun logo(t: JSONObject): String? {
            val logos = t.optJSONArray("logos")
            val candidates = (0 until (logos?.length() ?: 0)).mapNotNull { logos?.optJSONObject(it) }
            return candidates.firstNotNullOfOrNull { httpsImage(it.optString("href")) } ?: httpsImage(t.optString("logo"))
        }
        fun text(t: JSONObject, key: String) = t.optString(key).takeIf { it.isNotBlank() && it != "null" }
        val sides = (0 until rows.length()).mapNotNull { i ->
            val t = rows.optJSONObject(i)?.optJSONObject("team") ?: return@mapNotNull null
            val id = text(t, "id") ?: return@mapNotNull null
            val name = text(t, "displayName") ?: text(t, "name") ?: return@mapNotNull null
            val short = text(t, "shortDisplayName") ?: name
            val names = listOfNotNull(name, short, text(t, "name"), text(t, "location")?.let { loc ->
                text(t, "name")?.let { "$loc $it" }
            }).distinct()
            Side(id, name, short, names, null, false, logo(t))
        }.distinctBy { it.id }
        check(sides.isNotEmpty())
        return LeagueArtwork(sides, logo(league))
    }

    /** Match both complete names around a separator in one known league. An ambiguous alias is never assigned a crest. */
    fun guide(title: String, leagueId: String, teams: List<Side>): GuideArtwork? =
        guideMatcher(leagueId, teams)(title)

    fun guideMatcher(leagueId: String, teams: List<Side>): (String) -> GuideArtwork? {
        val league = Leagues.byId(leagueId) ?: return { null }
        val names = HashMap<String, MutableList<Side>>()
        for (team in teams) {
            for (name in GameMatcher.artworkNames(team, league).flatMap { listOf(fold(it), bare(it)) }.distinct()) {
                if (name.length >= 3 && !(leagueId == Leagues.KHL && name in setOf("динамо", "dynamo", "dinamo")))
                    names.getOrPut(name) { ArrayList() }.add(team)
            }
        }
        return match@{ title ->
        // Strip explicit league prefixes and descriptive suffixes only at punctuation boundaries.
        val split = separators.findAll(title).toList()
        if (split.size != 1 || title.length > 512) return@match null
        val sep = split.single()
        val left = title.substring(0, sep.range.first)
        val right = title.substring(sep.range.last + 1)
        fun unique(values: List<String>): Side? {
            val candidates = values.flatMap { raw -> listOf(fold(raw), bare(raw)).distinct().flatMap { names[it].orEmpty() } }
                .distinctBy { it.id ?: it.name }
            return candidates.singleOrNull()
        }
        val leftVariants = mutableListOf(left)
        // Only a prefix that identifies this exact league is removable.
        Regex("[.:]\\s+").findAll(left).forEach { m ->
            if (SportsArtwork.league(left.substring(0, m.range.first), null) == leagueId) leftVariants += left.substring(m.range.last + 1)
        }
        val rightVariants = mutableListOf(right)
        Regex("[.,;:]\\s+").findAll(right).forEach { m ->
            rightVariants += right.substring(0, m.range.first)
        }
        val first = unique(leftVariants) ?: return@match null
        val second = unique(rightVariants) ?: return@match null
        if (first.id == second.id || (first.logoUrl == null && second.logoUrl == null)) return@match null
        GuideArtwork(leagueId, first, second)
        }
    }
}

/** A small, process-local directory cache. Separate from score refresh and no per-title search. */
internal class SportsArtworkDirectory(private val http: OkHttpClient, private val khl: KhlScores, private val clock: () -> Long) {
    private data class Entry(val at: Long, val value: LeagueArtwork?, val ok: Boolean)
    private val lock = Mutex()
    private val cache = LinkedHashMap<String, Entry>(32, .75f, true)
    private var endpointKey = ""
    suspend fun load(ids: List<String>): Map<String, LeagueArtwork> = withContext(Dispatchers.IO) {
        lock.withLock {
            val endpoints = SportsEndpoints.espn + "|" + SportsEndpoints.khl
            if (endpointKey != endpoints) { cache.clear(); endpointKey = endpoints }
            val requested = ids.distinct().take(24)
            val now = clock()
            val stale = requested.filter { id ->
                cache[id]?.let { now - it.at >= (if (it.ok) 24 * 3_600_000L else 15 * 60_000L) } ?: true
            }.take(4)
            for (batch in stale.chunked(2)) {
                val results = coroutineScope { batch.map { id -> async {
                    id to try { fetch(id, now) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { null }
                } }.awaitAll() }
                for ((id, value) in results) cache[id] = Entry(now, value ?: cache[id]?.value, value != null)
            }
            while (cache.size > 24) cache.remove(cache.keys.first())
            requested.mapNotNull { id -> cache[id]?.value?.let { id to it } }.toMap()
        }
    }

    private fun fetch(id: String, now: Long): LeagueArtwork {
        if (id == Leagues.KHL) return LeagueArtwork(khl.teams(now))
        val url = "${SportsEndpoints.espn.trimEnd('/')}/$id/teams?limit=500"
        return http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            check(r.isSuccessful) { "Team directory HTTP ${r.code}" }
            val source = r.body.source()
            check(!source.request(2L * 1024 * 1024 + 1)) { "Team directory too large" }
            SportsArtwork.espnDirectory(source.readUtf8())
        }
    }
}
