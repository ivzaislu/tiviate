package app.tiviate.data

import app.tiviate.core.match.GameMatcher
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Game
import app.tiviate.core.sports.GameState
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
data class GuideArtwork(val league: String, val first: Side, val second: Side, val previousGameId: String? = null)

internal object SportsArtwork {
    private val marks = Regex("\\p{Mn}+")
    private val nonWord = Regex("[^\\p{L}\\p{N}]+")
    private val separators = Regex("\\s+(?:[-–—/]|vs?\\.?|против|at|@)\\s+", RegexOption.IGNORE_CASE)
    private val ambiguousHockeyNames = setOf("динамо", "dynamo", "dinamo", "мхк динамо", "mhk dynamo", "mhc dynamo", "хк динамо")
    private val clubWords = setOf("fc", "afc", "acf", "cf", "hc", "hk", "fk", "sc", "ac", "fk", "pfc", "хк", "фк", "фкк")
    private fun fold(text: String): String = nonWord.replace(
        marks.replace(Normalizer.normalize(text.lowercase().replace("ł", "l").replace("ß", "ss"), Normalizer.Form.NFD), ""), " ").trim()
    private fun bare(text: String): String = fold(text).split(' ').dropWhile { it in clubWords }.dropLastWhile { it in clubWords }.joinToString(" ")

    /** Names used to bridge provider-specific IDs without treating similar clubs as the same club. */
    fun aliasKeys(side: Side, leagueId: String): Set<String> {
        val l = Leagues.byId(leagueId) ?: return emptySet()
        return GameMatcher.artworkNames(side, l).flatMap { listOf(fold(it), bare(it)) }
            .filter { it.length >= 3 && it !in setOf("динамо", "dynamo", "dinamo", "united", "city") &&
                !(leagueId.startsWith("hockey/") && it in ambiguousHockeyNames) }.toSet()
    }

    private val extraHints = mapOf(
        Leagues.KHL to listOf("кхл", "khl"),
        Leagues.RPL to listOf("рпл", "мир рпл", "российская премьер лига"),
        "soccer/uefa.europa.conf" to listOf("liga konferencji uefa", "liga konferencji", "лига конференций", "uefa conference league"),
        "soccer/uefa.champions" to listOf("liga mistrzow", "лига чемпионов", "uefa champions league"),
        "soccer/uefa.europa" to listOf("liga europy", "лига европы", "uefa europa league"),
         "soccer/ger.1" to listOf("бундеслига"),
        "soccer/ita.1" to listOf("серия а", "чемпионат италии"),
        "soccer/eng.1" to listOf("английская премьер лига", "апл", "чемпионат англии"),
        "soccer/esp.1" to listOf("ла лига", "чемпионат испании"),
        "soccer/esp.2" to listOf("сегунда"),
        "soccer/ita.2" to listOf("серия b", "серия б"),
        "soccer/ger.2" to listOf("вторая бундеслига", "2 бундеслига"),
        "soccer/eng.fa" to listOf("кубок англии"),
        "soccer/usa.1" to listOf("млс"),
        "hockey/nhl" to listOf("нхл"),
    )
    @Volatile private var hintSource: List<app.tiviate.core.sports.League>? = null
    @Volatile private var hintsCache = emptyList<Pair<String, String>>()
    @Synchronized private fun hints(): List<Pair<String, String>> {
        val source = Leagues.ALL
        if (hintSource === source) return hintsCache
        hintsCache = source.filter { !it.event && it.id != Leagues.CRICKET_INTL }.flatMap { league ->
        (league.words + extraHints[league.id].orEmpty()).map(::fold).filter { it.length >= 3 }.distinct()
            .map { league.id to " $it " }
        }
        hintSource = source
        return hintsCache
    }
    private val prefixBoundary = Regex("[.:]\\s+")
    private val suffixBoundary = Regex("[.,;:]\\s+|\\s+\\(")
    private data class MatcherKey(val league: String, val teams: List<Side>)
    private val matcherCache = LinkedHashMap<MatcherKey, (String) -> GuideArtwork?>(24, .75f, true)
    private val matcherLock = Any()
    private val replayWords = Regex("(?iu)(?:^|[^\\p{L}])(повтор|повторная трансляция|replay|rerun|wiederholung|powtórka|powtorka)(?:$|[^\\p{L}])")
    fun replay(title: String, subtitle: String?): Boolean = replayWords.containsMatchIn(title + " " + subtitle.orEmpty())
    private val liveWords = Regex("(?iu)(?:^|[^\\p{L}])(live|прямой эфир|прямая трансляция|na żywo|na zywo)(?:$|[^\\p{L}])")
    fun explicitlyLive(title: String, subtitle: String?): Boolean = liveWords.containsMatchIn(title + " " + subtitle.orEmpty())

    /** Prefer explicit competition metadata; only dedicated KHL channel labels are a safe fallback. */
    fun guideLeague(title: String, subtitle: String?, category: String?, channelNames: List<String>): String? {
        // An explicitly named competition takes precedence over a broad EPG category.
        return league(title + " " + subtitle.orEmpty(), null)
            ?: league(title + " " + subtitle.orEmpty(), category) ?: if (
            league(title, null) == null && channelNames.any { fold(it).split(' ').any { word -> word == "кхл" || word == "khl" } }
        ) Leagues.KHL else null
    }

    fun league(title: String, category: String?): String? {
        val text = " " + fold(title + " " + category.orEmpty()) + " "
        val matches = hints().filter { it.second in text }
        // Do not mistake "2. Bundesliga" for Bundesliga or a nested name for another league.
        val specific = matches.filter { m -> matches.none { n -> n.first != m.first && m.second in n.second && n.second.length > m.second.length } }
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
            val dark = candidates.filter { candidate ->
                val rel = candidate.optJSONArray("rel")
                (0 until (rel?.length() ?: 0)).any { rel?.optString(it) == "dark" }
            }
            return (dark + candidates).firstNotNullOfOrNull { httpsImage(it.optString("href")) } ?: httpsImage(t.optString("logo"))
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
        val key = MatcherKey(leagueId, teams)
        synchronized(matcherLock) { matcherCache[key]?.let { return it } }
        val matcher = compileMatcher(leagueId, teams)
        synchronized(matcherLock) {
            matcherCache[key] = matcher
            while (matcherCache.size > 24) matcherCache.remove(matcherCache.keys.first())
        }
        return matcher
    }

    private fun compileMatcher(leagueId: String, teams: List<Side>): (String) -> GuideArtwork? {
        val league = Leagues.byId(leagueId) ?: return { null }
        val names = HashMap<String, MutableList<Side>>()
        for (team in teams) {
            for (name in GameMatcher.artworkNames(team, league).flatMap { listOf(fold(it), bare(it)) }.distinct()) {
                if (name.length >= 3 && !(leagueId.startsWith("hockey/") && name in ambiguousHockeyNames))
                    names.getOrPut(name) { ArrayList() }.add(team)
            }
        }
        return match@{ title ->
        // Strip explicit league prefixes and descriptive suffixes only at punctuation boundaries.
        if (title.length > 512) return@match null
        // Some guides put a league heading before a second matchup separator:
        // "Eishockey: NHL – Colorado Avalanche @ New York Islanders".
        // Strip a heading only when it names this exact league and does not itself match a club.
        val firstSep = separators.find(title) ?: return@match null
        val matchTitle = if (firstSep.next() != null) {
            val prefix = title.substring(0, firstSep.range.first)
            val folded = fold(prefix)
            if (SportsArtwork.league(prefix, null) != leagueId ||
                names.keys.any { alias -> alias.length >= 4 && " $alias " in " $folded " }) return@match null
            title.substring(firstSep.range.last + 1)
        } else title
        val sep = separators.find(matchTitle) ?: return@match null
        if (sep.next() != null) return@match null
        val left = matchTitle.substring(0, sep.range.first)
        val right = matchTitle.substring(sep.range.last + 1)
        fun unique(values: List<String>): Side? {
            val candidates = values.flatMap { raw -> listOf(fold(raw), bare(raw)).distinct().flatMap { names[it].orEmpty() } }
                .distinctBy { it.id ?: it.name }
            return candidates.singleOrNull()
        }
        val leftVariants = mutableListOf(left)
        // Only a prefix that identifies this exact league is removable.
        prefixBoundary.findAll(left).forEach { m ->
            if (SportsArtwork.league(left.substring(0, m.range.first), null) == leagueId) leftVariants += left.substring(m.range.last + 1)
        }
        val rightVariants = mutableListOf(right)
        suffixBoundary.findAll(right).forEach { m ->
            rightVariants += right.substring(0, m.range.first)
        }
        val first = unique(leftVariants) ?: return@match null
        val second = unique(rightVariants) ?: return@match null
        if (first.id == second.id || (first.logoUrl == null && second.logoUrl == null)) return@match null
        GuideArtwork(leagueId, first.copy(score = null, winner = false), second.copy(score = null, winner = false))
        }
    }

    /** Merge a second feed's clubs only on a unique reciprocal alias match. Unmatched clubs keep their own IDs. */
    fun mergeTeams(league: String, primary: List<Side>, secondary: List<Side>): List<Side> {
        val a = primary.distinctBy { it.id }
        val b = secondary.distinctBy { it.id }
        val index = HashMap<String, MutableSet<Int>>()
        for ((i, x) in a.withIndex()) for (key in aliasKeys(x, league) + "id:${x.id}")
            index.getOrPut(key) { LinkedHashSet() }.add(i)
        val pairs = b.indices.associateWith { j -> (aliasKeys(b[j], league) + "id:${b[j].id}")
            .flatMap { index[it].orEmpty() }.distinct() }
        val counts = pairs.values.flatten().groupingBy { it }.eachCount()
        val joined = HashMap<Int, Side>()
        val used = HashSet<Int>()
        for ((j, candidates) in pairs) {
            val i = candidates.singleOrNull() ?: continue
            if (counts[i] != 1) continue
            val x = a[i]; val y = b[j]
            joined[i] = x.copy(names = (x.names + y.names + y.name + y.short).distinct(), logoUrl = x.logoUrl ?: y.logoUrl)
            used += j
        }
        // Ambiguous aliases must not create false positives. Do not silently merge same-name teams.
        return a.mapIndexed { i, x -> joined[i] ?: x } + b.filterIndexed { j, _ -> j !in used }
    }

    /** Historic teams can restore crests absent from a current-season directory. Never carry scores into EPG. */
    fun combinedTeams(directory: List<Side>, history: List<Game>, leagueId: String? = history.firstOrNull()?.league): List<Side> {
        val teams = (directory + history.flatMap { listOfNotNull(it.home, it.away) })
            .filter { it.id != null }.groupBy { it.id }.values.map { sides ->
                val first = sides.first()
                first.copy(names = sides.flatMap { it.names + it.name + it.short }.distinct(),
                    score = null, winner = false, logoUrl = sides.firstNotNullOfOrNull { it.logoUrl })
            }
        if (leagueId == null) return teams
        val (champ, rest) = teams.partition { it.id?.startsWith("championat:") == true }
        val (native, others) = rest.partition { it.id?.startsWith("nhl:") == true }
        val (matchTv, espn) = others.partition { it.id?.startsWith("matchtv:") == true }
        val primary = if (native.isEmpty()) espn else mergeTeams(leagueId, native, espn)
        return mergeTeams(leagueId, mergeTeams(leagueId, primary, matchTv), champ)
    }

    /** Only one completed matchup with these identities in the seven-day window may be linked.
     * Do not turn the guide card into a scored event: EPG can be a replay, a preview, or a different fixture.
     */
    fun pastMatch(art: GuideArtwork, history: List<Game>, programmeStart: Long): GuideArtwork {
        val ids = setOf(art.first.id, art.second.id)
        fun same(a: Side, b: Side?): Boolean = b != null && (a.id == b.id ||
            (a.id?.substringBefore(':') != b.id?.substringBefore(':') &&
                listOf(a.id, b.id).any { id -> id?.startsWith("championat:") == true || id?.startsWith("matchtv:") == true || id?.startsWith("nhl:") == true } &&
                aliasKeys(a, art.league).any { it in aliasKeys(b, art.league) }))
        val matches = history.filter { it.league == art.league && it.state == GameState.POST &&
            it.startMs <= programmeStart - 3 * 3_600_000L &&
            it.startMs >= programmeStart - 7 * 24 * 3_600_000L &&
            (setOf(it.home?.id, it.away?.id) == ids ||
                (same(art.first, it.home) && same(art.second, it.away)) ||
                (same(art.first, it.away) && same(art.second, it.home))) }.distinctBy { it.id }
        return art.copy(previousGameId = matches.singleOrNull()?.id)
    }
}

/** A small, process-local directory cache. Separate from score refresh and no per-title search. */
internal class SportsArtworkDirectory(private val http: OkHttpClient, private val khl: KhlScores, private val clock: () -> Long,
    private val disk: SportsPublicCache? = null) {
    private data class Entry(val at: Long, val value: LeagueArtwork?, val ok: Boolean)
    private val lock = Mutex()
    private val cache = LinkedHashMap<String, Entry>(32, .75f, true)
    private var endpointKey = ""
    @Volatile private var published = emptyMap<String, LeagueArtwork>()
    suspend fun load(ids: List<String>, cachedOnly: Boolean = false, maxRequests: Int = 2): Map<String, LeagueArtwork> = withContext(Dispatchers.IO) {
        if (cachedOnly) return@withContext ids.distinct().take(96).mapNotNull { id ->
            (published[id] ?: disk?.readDirectory(id)?.second)?.let { id to it }
        }.toMap()
        lock.withLock {
            val endpoints = SportsEndpoints.espn + "|" + SportsEndpoints.khl
            if (endpointKey != endpoints) { cache.clear(); published = emptyMap(); endpointKey = endpoints }
            val requested = ids.distinct().take(96)
            val now = clock()
            for (id in requested) if (cache[id] == null) disk?.readDirectory(id)?.let { (at, value) ->
                cache[id] = Entry(at, value, true)
            }
            val stale = if (cachedOnly) emptyList() else requested.filter { id ->
                cache[id]?.let { now - it.at >= (if (it.ok) 24 * 3_600_000L else 15 * 60_000L) } ?: true
            }.take(maxRequests.coerceIn(0, 2))
            for (batch in stale.chunked(2)) {
                val results = coroutineScope { batch.map { id -> async {
                    id to try { fetch(id, now) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { SportsDiagnostics.failure("directory", id, e); null }
                } }.awaitAll() }
                for ((id, value) in results) {
                    cache[id] = Entry(now, value ?: cache[id]?.value, value != null)
                    if (value != null) {
                        disk?.writeDirectory(id, now, value)
                        SportsDiagnostics.info("directory $id teams=${value.teams.size} logos=${value.teams.count { it.logoUrl != null }}")
                    }
                }
            }
            while (cache.size > 96) cache.remove(cache.keys.first())
            published = cache.mapNotNull { (id, entry) -> entry.value?.let { id to it } }.toMap()
            requested.mapNotNull { id -> cache[id]?.value?.let { id to it } }.toMap()
        }
    }

    private fun fetch(id: String, now: Long): LeagueArtwork {
        if (id == Leagues.KHL) return LeagueArtwork(khl.teams(now))
        val url = "${SportsEndpoints.espn.trimEnd('/')}/$id/teams?limit=500"
        return http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            SportsDiagnostics.info("directory $id HTTP ${r.code}")
            check(r.isSuccessful) { "Team directory HTTP ${r.code}" }
            val source = r.body.source()
            check(!source.request(2L * 1024 * 1024 + 1)) { "Team directory too large" }
            SportsArtwork.espnDirectory(source.readUtf8())
        }
    }
}
