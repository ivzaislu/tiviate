package app.tiviate.data

import app.tiviate.core.match.GameMatcher
import app.tiviate.core.match.SportsDetector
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
    // Compact dashes can also be inside a club's name. Consider them as candidates,
    // but accept only a unique pair of complete aliases on both sides.
    private val separators = Regex("\\s+(?:[-–—/]|vs?\\.?|против|at|@)\\s+|[–—]|(?<=[\\p{L}\\p{N}])-(?=[\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
    private val ambiguousHockeyNames = setOf("динамо", "dynamo", "dinamo", "мхк динамо", "mhk dynamo", "mhc dynamo", "хк динамо")
    private val clubWords = setOf("fc", "afc", "acf", "cf", "hc", "hk", "fk", "sc", "ac", "fk", "pfc", "хк", "фк", "фкк")
    internal fun fold(text: String): String = nonWord.replace(
        marks.replace(Normalizer.normalize(text.lowercase().replace("ł", "l").replace("ß", "ss"), Normalizer.Form.NFD), ""), " ").trim()
    private fun bare(text: String): String = fold(text).split(' ').dropWhile { it in clubWords }.dropLastWhile { it in clubWords }.joinToString(" ")

    /** Names used to bridge provider-specific IDs without treating similar clubs as the same club. */
    fun aliasKeys(side: Side, leagueId: String): Set<String> {
        val l = Leagues.byId(leagueId) ?: return emptySet()
        return GameMatcher.artworkNames(side, l).flatMap { listOf(fold(it), bare(it)) }
            .filter { it.length >= 3 && it !in setOf("динамо", "dynamo", "dinamo", "united", "city") &&
                !(leagueId.startsWith("hockey/") && it in ambiguousHockeyNames) }.toSet()
    }

    private val originalHints = mapOf(
        Leagues.KHL to listOf("кхл", "khl"),
        Leagues.RPL to listOf("рпл", "мир рпл", "российская премьер лига"),
        "soccer/uefa.europa.conf" to listOf("liga konferencji uefa", "liga konferencji", "ligi konferencji uefa", "лига конференций", "uefa conference league"),
        "soccer/uefa.champions" to listOf("liga mistrzow", "лига чемпионов", "uefa champions league"),
        "soccer/uefa.europa" to listOf("liga europy", "ligi europy uefa", "лига европы", "uefa europa league"),
        "soccer/caf.champions" to listOf("caf champions league", "африканская лига чемпионов", "лига чемпионов caf", "лига чемпионов каф"),
        "soccer/afc.champions" to listOf("afc champions league elite", "afc champions league", "азиатская лига чемпионов", "афк лига чемпионов элита", "афк лига чемпионов",
            "лига чемпионов afc", "лига чемпионов афк", "afc лига чемпионов"),
        "soccer/ger.1" to listOf("бундеслига", "чемпионат германии", "german bundesliga", "bundesliga"),
        "soccer/fra.1" to listOf("чемпионат франции", "французская лига 1", "french ligue 1", "футбол лига 1"),
        "soccer/fifa.world.u17" to listOf("fifa men s u17 world cup", "fifa u17 world cup", "fifa u 17 world cup"),
        "basketball/nbl" to listOf("баскетбол австралия", "australian nbl"),
        "soccer/sco.1" to listOf("scottish premiership", "spfl", "чемпионат шотландии", "шотландская премьер лига", "liga szkocka"),
        "soccer/por.1" to listOf("primeira liga", "чемпионат португалии"),
        "basketball/nba" to listOf("нба", "nba", "puchar nba"),
        "basketball/mens-college-basketball" to listOf("ncaa men s basketball", "ncaa mens basketball"),
        "soccer/ita.1" to listOf("серия а", "чемпионат италии"),
        "soccer/eng.1" to listOf("английская премьер лига", "англия премьер лига", "english premier league", "апл", "чемпионат англии", "чемпіонат англії прем єр ліга"),
        "soccer/esp.1" to listOf("ла лига", "чемпионат испании", "футбол испания", "spanish laliga"),
        "soccer/esp.2" to listOf("сегунда"),
        "soccer/ita.2" to listOf("серия b", "серия б"),
        Leagues.VTB to listOf("баскетбол единая лига", "единая лига втб"),
        "soccer/ger.2" to listOf("вторая бундеслига", "2 бундеслига", "бундеслига 2"),
        "soccer/eng.fa" to listOf("кубок англии"),
        "soccer/usa.1" to listOf("млс"),
        "hockey/nhl" to listOf("нхл"),
        "soccer/ned.1" to listOf("чемпионат нидерландов", "эредивизи", "liga holenderska"),
        "soccer/ned.cup" to listOf("puchar holandii", "knvb beker", "кубок нидерландов"),
        "soccer/tur.1" to listOf("чемпионат турции", "турецкая суперлига", "turkish super league"),
        "soccer/aut.1" to listOf("osterreich admiral bundesliga", "admiral bundesliga", "австрийская бундеслига"),
        "soccer/eng.2" to listOf("англия чемпионшип", "английский чемпионшип", "efl championship"),
        "soccer/caf.confed" to listOf("caf confederations cup", "caf confederation cup"),
        "soccer/afc.champions_qual" to listOf("afc champions league qualifying"),
        "soccer/fifa.wworldq.uefa" to listOf("pilka nozna kobiet eliminacje mistrzostw swiata"),
        "soccer/uefa.wchampions" to listOf("женская лига чемпионов", "women s champions league"),
    )
    private val extraHints = (originalHints.keys + SportsMetadataAliases.competitions.keys).associateWith { id ->
        (originalHints[id].orEmpty() + SportsMetadataAliases.competitions[id].orEmpty()).distinct()
    }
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
    // Generic listings may still be real broadcasts. Keep them playable and avoid guessing teams.
    private val genericTeamListing = Regex("(?iu)^(?:nfl football|nfl live|nfl network|nba basketball|nba playback|basketbols[.:]? nba|hokejs[.:]? nhl|futbols[.:]? la liga|live match serie a|(?:uefa )?champions league(?: live| classics| 20[0-9]{2})?)(?:\\s*┊\\s*\\d+)?\\s*$")
    fun genericListing(title: String): Boolean =
        genericTeamListing.matches(title.trimStart { it.isWhitespace() || it in "⋗›»>" }.trim())

    private val shortUclHeading = Regex("(?iu)^\\s*[⋗›»>]?\\s*(?:футбол[.:]\\s*)?лч\\s*[:.]\\s+")
    private val prefixBoundary = Regex("[.:,;]\\s+|\\s*\\(\\s*|\\s+[-–—]\\s+")
    private val suffixBoundary = Regex("[.,;:]\\s+|\\s+\\(|\\s+[-–—]\\s+")
    // Country annotations are not club names. Keep other parentheses (cities, age groups).
    private val countrySuffix = Regex("(?iu)\\s*\\((?:турция|англия|германия|испания|италия|франция|португалия|шотландия|бельгия|нидерланды|польша|австрия|turkey|england|germany|spain|italy|france|portugal|scotland|belgium|netherlands|poland|austria|иран|узбекистан|саудовская аравия|катар|азербайджан|бразилия|аргентина|iran|uzbekistan|saudi arabia|qatar|azerbaijan|brazil|argentina|ksa|uae|qat|uzb|irn|кса|оаэ|греция|норвегия|greece|norway)\\)\\s*$")
    private val roundSuffix = Regex("(?iu)\\s+(?:etapa|spieltag|matchday|round|runde|тур)\\s*\\d{1,3}\\s*[.)]?$")
    // "Яркий матч" is an editorial prefix for a full replay, not part of a club name.
    private val presentationPrefix = Regex("(?iu)^(?:яркий матч|лучший матч|классический матч|матч дня|classic match|match of the day)\\.\\s+")
    private val nbaWrapper = Regex("(?iu)^(?:live\\s+)?nba basketball\\s*\\((.+?)\\s+\\d{1,2}\\.\\d{1,2}\\)\\s*(?:,\\s*\\d+\\s*min\\.?)?$")
    private val livePairWrapper = Regex("(?iu)^live\\s+(premier league|nfl)\\s*\\((.+?)\\s+\\d{1,2}\\.\\d{1,2}\\)\\s*(?:,\\s*\\d+\\s*min\\.?)?$")
    private val recordedDate = Regex("\\((\\d{2}\\.\\d{2}\\.\\d{4})\\)\\s*$")
    fun datedReplay(title: String, programmeStart: Long): Boolean {
        val raw = recordedDate.find(title)?.groupValues?.get(1) ?: return false
        val format = java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.ROOT).apply { isLenient = false }
        val recorded = runCatching { format.parse(raw)?.time }.getOrNull() ?: return false
        // Avoid calling midnight/time-zone differences a replay.
        return programmeStart - recorded >= 48 * 3_600_000L
    }
    private val turkishCompany = Regex("(?iu)\\s+a\\.?\\s*[şs]\\.?\\s*$")
    private val knownMatchPrefix = Regex("(?iu)^(?:mecz|матч)\\s*:\\s*")
    private val vtbCity = Regex("(?iu)\\s*\\((?:саратов|санкт-петербург)\\)\\s*$")
    private val dateSuffix = Regex("(?iu)\\s+\\(?\\d{1,2}\\.\\d{1,2}(?:\\.\\d{2,4})?\\)?(?:\\s*,\\s*\\d+\\s*min\\.?)?\\s*$")
    private val metadataSuffix = Regex("(?iu)^(?:\\(?\\d{1,3}[.]?\\s*(?:spieltag|тур|round|runde|matchday)\\b|\\d+\\s*min\\b|etapa\\s+\\d+|\\d{4}/\\d{2,4}).*")
    private data class MatcherKey(val league: String, val teams: List<Side>, val metadataGeneration: Int)
    private val matcherCache = LinkedHashMap<MatcherKey, (String) -> GuideArtwork?>(24, .75f, true)
    private val matcherLock = Any()
    private val replayWords = Regex("(?iu)(?:^|[^\\p{L}])(повтор|повторная трансляция|replay|rerun|wiederholung|powtórka|powtorka)(?:$|[^\\p{L}])")
    fun replay(title: String, subtitle: String?): Boolean = replayWords.containsMatchIn(title + " " + subtitle.orEmpty())
    private val liveWords = Regex("(?iu)(?:^|[^\\p{L}])(live|прямой эфир|прямая трансляция|na żywo|na zywo)(?:$|[^\\p{L}])")
    fun explicitlyLive(title: String, subtitle: String?): Boolean = liveWords.containsMatchIn(title + " " + subtitle.orEmpty())

    /** Prefer explicit competition metadata; only dedicated KHL channel labels are a safe fallback. */
    fun guideLeague(title: String, subtitle: String?, category: String?, channelNames: List<String>): String? {
        // Bandy is not an ice-hockey competition, even on a KHL-labelled channel.
        if (SportsDetector.isBandy(title + " " + subtitle.orEmpty()) || SportsDetector.isNonMatchProgramme(title)) return null
        if (SportsGuideCompetitions.requiresSeparateFootballCompetition(title + " " + subtitle.orEmpty() + " " + category.orEmpty())) return null
        // An explicitly named competition takes precedence over a broad EPG category.
        return league(title + " " + subtitle.orEmpty(), null)
            ?: league(title + " " + subtitle.orEmpty(), category) ?: if (
            (discipline(" " + fold(title) + " ") in setOf(null, "hockey")) &&
            league(title, null) == null && channelNames.any { fold(it).split(' ').any { word -> word == "кхл" || word == "khl" } }
        ) Leagues.KHL else null
    }

    // Explicit non-football discipline markers veto generic football competition words
    // such as Championship, Bundesliga, Serie A and Champions League.
    private val disciplineHints = listOf(
        "field-hockey" to listOf("field hockey", "хоккей на траве", "feldhockey"),
        "volleyball" to listOf("волейбол", "volleyball", "siatkowka", "volejbal", "pallavolo"),
        "handball" to listOf("гандбол", "handball", "hazena", "pilka reczna", "hadzana"),
        "basketball" to listOf("баскетбол", "basketball", "basquetebol", "koszykowka", "pallacanestro", "baschet", "basketbols", "baloncesto", "nba"),
        "hockey" to listOf("хоккей", "hockey", "hokej", "hokejs", "eishockey", "nhl", "кхл"),
        "rugby-league" to listOf("rugby league"),
        "rugby" to listOf("rugby", "регби", "ragby"),
        "football" to listOf("nfl", "american football", "американский футбол"),
        "cricket" to listOf("cricket", "крикет"),
        "futsal" to listOf("футзал", "futsal"),
        "floorball" to listOf("florbal", "floorball"),
        "racing" to listOf("formula 1", "формула 1", "f1", "nascar", "motogp"),
        "mma" to listOf("ufc", "mma", "смешанные единоборства", "бокс", "boxing", "boks", "sporty walki", "раундовый бой", "one friday fights"),
        "tennis" to listOf("tennis", "теннис", "wta", "atp", "davis cup", "laver cup"),
        "golf" to listOf("golf", "гольф"),
        "other" to listOf("timbersports", "darts", "snowboard", "short track", "padel", "fip finals", "biathlon", "биатлон", "atletika", "diamond league", "snowcross", "lyzwiarstwo szybkie", "tischtennis"),
    ).map { (sport, words) -> sport to words.map { " " + fold(it) + " " } }

    private fun discipline(text: String): String? =
        disciplineHints.firstOrNull { (_, words) -> words.any { it in text } }?.first

    internal fun explicitDiscipline(text: String): String? =
        if (SportsDetector.isBandy(text)) "bandy" else discipline(" " + fold(text) + " ")

    internal fun hasExplicitOtherDiscipline(text: String): Boolean = explicitDiscipline(text) != null

    fun individualOrOtherSport(title: String): Boolean =
        discipline(" " + fold(title) + " ") in setOf("racing", "mma", "tennis", "golf", "other")

    fun league(title: String, category: String?): String? {
        if (SportsDetector.isBandy(title + " " + category.orEmpty()) || SportsDetector.isNonMatchProgramme(title)) return null
        if (SportsGuideCompetitions.requiresSeparateFootballCompetition(title + " " + category.orEmpty())) return null
        val text = " " + fold(title + " " + category.orEmpty()) + " "
        val sport = discipline(" " + fold(title) + " ") ?: discipline(text)
        // The current German men's directory must not decorate a women's Bundesliga listing.
        if (listOf(" frauen bundesliga ", " frauenbundesliga ", " women s bundesliga ").any { it in text }) return null
        // The two-letter abbreviation is safe only as a structured title heading.
        if ((sport == null || sport == "soccer") && shortUclHeading.containsMatchIn(title)) return "soccer/uefa.champions"
        val matches = hints().filter { (id, word) ->
            (sport == null || id.substringBefore('/') == sport) && word in text &&
                // Bare Championship is not an identifier of the English second division.
                !(id == "soccer/eng.2" && word == " championship ")
        }
        // Do not mistake "2. Bundesliga" for Bundesliga or a nested name for another league.
        val specific = matches.filter { m -> matches.none { n -> n.first != m.first && m.second in n.second && n.second.length > m.second.length } }
        val ids = specific.map { it.first }.distinct()
        if (ids.size <= 1) return ids.singleOrNull()
        // The dynamic catalogue may repeat the exact words of a known league. Prefer
        // an explicit curated hint only if every other candidate shares that hint.
        val curated = specific.filter { (id, word) -> extraHints[id].orEmpty().any { " " + fold(it) + " " == word } }
        return curated.map { it.first }.distinct().singleOrNull()?.takeIf { id ->
            specific.all { candidate -> candidate.first == id || curated.any { it.second == candidate.second } }
        }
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
        val key = MatcherKey(leagueId, teams, SportsRuntimeMetadata.generation)
        synchronized(matcherLock) { matcherCache[key]?.let { return it } }
        val matcher = compileMatcher(leagueId, teams)
        synchronized(matcherLock) {
            matcherCache[key] = matcher
            while (matcherCache.size > 24) matcherCache.remove(matcherCache.keys.first())
        }
        return matcher
    }

    /** Export-only diagnostic callback, using the existing exact matcher. */
    fun diagnosticMatcher(leagueId: String, teams: List<Side>): (String) -> GuideMatchDiagnostic {
        var reason = "NO_TEAM"
        val conflicts = LinkedHashSet<String>()
        var missingCrests = emptyList<String>()
        val match = compileMatcher(leagueId, teams, diagnostic = { reason = it }, missing = { sides ->
            missingCrests = sides.filter { it.logoUrl == null }.map { "${it.name.take(80)} [${it.id?.take(64) ?: "no-id"}]" }
        }, conflict = { sides ->
            sides.take(6).forEach { side ->
                if (conflicts.size < 6) conflicts += "${side.name.take(80)} [${side.id?.take(64) ?: "no-id"}]"
            }
        })
        return { title ->
            reason = "NO_TEAM"
            conflicts.clear()
            missingCrests = emptyList()
            val art = match(title)
            GuideMatchDiagnostic(if (art != null) "MATCHED" else reason, art,
                if (art == null && reason == "AMBIGUOUS") conflicts.toList() else emptyList(),
                missingCrests)
        }
    }

    private fun compileMatcher(leagueId: String, teams: List<Side>, diagnostic: ((String) -> Unit)? = null,
        conflict: ((List<Side>) -> Unit)? = null, missing: ((List<Side>) -> Unit)? = null): (String) -> GuideArtwork? {
        val league = Leagues.byId(leagueId) ?: return { diagnostic?.invoke("NO_LEAGUE"); null }
        val names = HashMap<String, MutableList<Side>>()
        for (team in SportsArtworkIdentity.collapse(leagueId, teams)) {
            for (name in (GameMatcher.artworkNames(team, league) + SportsMetadataAliases.teamNames(leagueId, team.name) +
                SportsRuntimeMetadata.aliases(leagueId, team)).flatMap {
                val value = if (leagueId == "soccer/tur.1") turkishCompany.replaceFirst(it, "")
                    else if (leagueId == Leagues.VTB) vtbCity.replaceFirst(it, "") else it
                listOf(fold(value), bare(value))
            }.distinct()) {
                if (name.length >= 3 && !(leagueId.startsWith("hockey/") && name in ambiguousHockeyNames))
                    names.getOrPut(name) { ArrayList() }.add(team)
            }
        }
        return match@{ input ->
            val title = input.trimStart { it.isWhitespace() || it in "⋗›»>" }
            if (SportsDetector.isNonMatchProgramme(title)) { diagnostic?.invoke("NON_MATCH"); return@match null }
            if (title.length > 512) { diagnostic?.invoke("TITLE_FORMAT"); return@match null }
            if (leagueId.startsWith("hockey/") && SportsDetector.isBandy(title)) { diagnostic?.invoke("NO_LEAGUE"); return@match null }
            if (teams.isEmpty()) { diagnostic?.invoke("NO_DIRECTORY"); return@match null }
            val splits = separators.findAll(title).take(13).toList()
            if (splits.isEmpty() || splits.size > 12) { diagnostic?.invoke("TITLE_FORMAT"); return@match null }
            fun exact(raw: String): List<Side> {
                var name = countrySuffix.replaceFirst(raw.trim(), "")
                if (leagueId == "soccer/tur.1") name = turkishCompany.replaceFirst(name, "")
                if (leagueId == Leagues.VTB) name = vtbCity.replaceFirst(name, "")
                return listOf(fold(name), bare(name)).distinct()
                    .flatMap { names[it].orEmpty() }.distinctBy { it.id ?: it.name }
            }
            fun hasClub(raw: String): Boolean {
                val text = " " + fold(raw) + " "
                return names.keys.any { it.length >= 3 && (" " + it + " ") in text }
            }
            fun leagueMeta(raw: String): Boolean =
                (SportsArtwork.league(raw, null) == leagueId ||
                    leagueId == "soccer/uefa.champions" && fold(raw) in setOf("лч", "футбол лч")) && !hasClub(raw)
            fun suffixMeta(raw: String): Boolean = leagueMeta(raw) ||
                (metadataSuffix.matches(raw.trim()) && !hasClub(raw)) ||
                (fold(raw).let { it.startsWith("ligaphase ") || it.startsWith("в перерыве спорт центр") } && !hasClub(raw)) ||
                (fold(raw) in setOf("live", "прямой эфир", "прямая трансляция", "повтор", "replay",
                    "wiederholung", "na zywo", "powtorka"))
            fun leftMatches(raw: String): List<Side> {
                fun leftExact(value: String) = exact(knownMatchPrefix.replaceFirst(presentationPrefix.replaceFirst(value.trim(), ""), ""))
                val direct = leftExact(raw)
                if (direct.isNotEmpty()) return direct
                return prefixBoundary.findAll(raw).take(12).filter { leagueMeta(raw.substring(0, it.range.first)) }
                    .flatMap { leftExact(raw.substring(it.range.last + 1)).asSequence() }
                    .distinctBy { it.id ?: it.name }.toList()
            }
            fun rightMatches(raw: String): List<Side> {
                val direct = exact(raw)
                if (direct.isNotEmpty()) return direct
                val variants = mutableListOf<String>()
                roundSuffix.find(raw)?.let { variants += raw.substring(0, it.range.first) }
                dateSuffix.find(raw)?.let { variants += raw.substring(0, it.range.first) }
                suffixBoundary.findAll(raw).take(12).forEach { m ->
                    if (suffixMeta(raw.substring(m.range.last + 1))) variants += raw.substring(0, m.range.first)
                }
                // A comma before a numbered round can be left by some providers.
                return variants.flatMap { exact(it.trimEnd(' ', ',', '.')) }.distinctBy { it.id ?: it.name }
            }
            // A known NBA wrapper encloses the team pair and date. Strip only that wrapper.
            val body = if (leagueId == "basketball/nba") {
                val wrapped = nbaWrapper.matchEntire(title)
                wrapped?.groupValues?.get(1) ?: title
            } else {
                val wrapped = livePairWrapper.matchEntire(title)
                val label = wrapped?.groupValues?.get(1)?.lowercase()
                if (wrapped != null && (leagueId == "soccer/eng.1" && label == "premier league" ||
                    leagueId == "football/nfl" && label == "nfl")) wrapped.groupValues[2] else title
            }
            val candidates = LinkedHashMap<Pair<String?, String?>, Pair<Side, Side>>()
            var ambiguous = false
             for (sep in separators.findAll(body).take(12)) {
                val left = leftMatches(body.substring(0, sep.range.first))
                if (left.isEmpty() || diagnostic == null && left.size != 1) continue
                val right = rightMatches(body.substring(sep.range.last + 1))
                if (diagnostic != null && right.isNotEmpty() && (left.size > 1 || right.size > 1)) {
                    ambiguous = true
                    if (left.size > 1) conflict?.invoke(left)
                    if (right.size > 1) conflict?.invoke(right)
                }
                val a = left.singleOrNull() ?: continue
                val b = right.singleOrNull() ?: continue
                if (a.id == b.id) continue
                // Include crestless pairs in uniqueness checking; a logo is not identity evidence.
                candidates[a.id to b.id] = a to b
            }
            val pair = candidates.values.singleOrNull()
            if (pair == null) {
                if (candidates.size > 1 && conflict != null)
                    conflict(candidates.values.take(3).flatMap { listOf(it.first, it.second) })
                diagnostic?.invoke(when {
                    candidates.size > 1 || ambiguous -> "AMBIGUOUS"
                     else -> "NO_TEAM"
                })
                return@match null
            }
            val (first, second) = pair
            if (first.logoUrl == null || second.logoUrl == null) missing?.invoke(listOf(first, second))
            if (first.logoUrl == null && second.logoUrl == null) {
                diagnostic?.invoke("NO_LOGO")
                return@match null
            }
            GuideArtwork(leagueId, first.copy(score = null, winner = false), second.copy(score = null, winner = false))
        }
    }

    // Explicit, country-scoped club identities for reuse outside their current competition.
    // Unknown or ambiguous clubs are not guessed. This pool never carries results or channels.
    private data class ClubIdentity(val country: String, val aliases: List<String>)
    private val reusableClubs = listOf(
        ClubIdentity("ger", listOf("SC Freiburg", "Freiburg", "Фрайбург")),
        ClubIdentity("eng", listOf("Aston Villa", "Aston Villa FC", "Астон Вилла")),
        ClubIdentity("eng", listOf("Crystal Palace", "Crystal Palace FC", "Кристал Пэлас", "Кристал Пэлэс")),
        ClubIdentity("esp", listOf("Rayo Vallecano", "Райо Вальекано", "Райо Вальекано де Мадрид")),
        ClubIdentity("tur", listOf("Galatasaray", "Galatasaray SK", "Галатасарай")),
        ClubIdentity("eng", listOf("Manchester United", "Man United", "Man Utd", "Манчестер Юнайтед")),
        ClubIdentity("eng", listOf("Coventry City", "Coventry", "Ковентри Сити", "Ковентри")),
        ClubIdentity("ger", listOf("Eintracht Frankfurt", "Айнтрахт Франкфурт")),
        ClubIdentity("ger", listOf("Werder Bremen", "SV Werder Bremen", "Вердер Бремен")),
    )
    // Country-only presentation hints. These do not expand cross-league merging.
    private val countryClubs = reusableClubs + listOf(
        ClubIdentity("fra", listOf("Toulouse", "Toulouse FC", "Тулуза")),
        ClubIdentity("fra", listOf("Paris Saint-Germain", "Paris SG", "PSG", "Пари Сен-Жермен", "ПСЖ")),
        ClubIdentity("ita", listOf("Genoa", "Genoa CFC", "Дженоа")),
        ClubIdentity("ita", listOf("Torino", "Torino FC", "Торино")),
        ClubIdentity("ita", listOf("Fiorentina", "ACF Fiorentina", "Фиорентина")),
        ClubIdentity("ita", listOf("Cagliari", "Cagliari Calcio", "Кальяри")),
        ClubIdentity("ita", listOf("Napoli", "SSC Napoli", "Наполи")),
        ClubIdentity("ita", listOf("Lecce", "US Lecce", "Лечче")),
        ClubIdentity("esp", listOf("Sevilla", "Sevilla FC", "Севилья")),
        ClubIdentity("esp", listOf("Málaga", "Málaga CF", "Малага")),
        ClubIdentity("ger", listOf("SV Elversberg", "Elversberg", "Эльверсберг", "Эльферсберг")),
        ClubIdentity("ger", listOf("VfB Stuttgart", "Stuttgart", "Штутгарт")),
        ClubIdentity("aut", listOf("Sturm Graz", "SK Sturm Graz", "Штурм Грац")),
        ClubIdentity("aut", listOf("Austria Wien", "FK Austria Wien", "Аустрия Вена"))
    )
    fun countryOnlyAliases(league: String, side: Side): Set<String> {
        val country = nationalClubs.matchEntire(league)?.groupValues?.get(1) ?: return emptySet()
        val primary = fold(side.name)
        return countryClubs.singleOrNull { it.country == country && it.aliases.any { name -> fold(name) == primary } }
            ?.aliases?.map(::fold)?.toSet().orEmpty()
    }
    private val continentalClubs = setOf("soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf",
        "soccer/uefa.champions_qual", "soccer/uefa.europa_qual", "soccer/uefa.europa.conf_qual", "soccer/uefa.super_cup")
    private val nationalClubs = Regex("soccer/([a-z]{3})\\.[1-5]")
    fun reusableFootballLeague(league: String): Boolean =
        league in continentalClubs || nationalClubs.matches(league)
    private fun compatibleClub(league: String, club: ClubIdentity): Boolean =
        league in continentalClubs || nationalClubs.matchEntire(league)?.groupValues?.get(1) == club.country
    private fun clubIdentity(league: String, side: Side): ClubIdentity? {
        val primary = setOf(fold(side.name), bare(side.name))
        return reusableClubs.singleOrNull { club -> compatibleClub(league, club) &&
            club.aliases.any { fold(it) in primary || bare(it) in primary } }
    }
    private fun provider(id: String) = if (':' in id) id.substringBefore(':') else "espn"

    /** Only existing directories are used. Build once when the directory snapshot changes. */
    fun reusableFootballTeams(directory: Map<String, LeagueArtwork>): Map<String, List<Side>> {
        val candidates = directory.entries.asSequence().filter { reusableFootballLeague(it.key) }
            .flatMap { (league, art) -> art.teams.asSequence().mapNotNull { side ->
                if (side.id == null || side.logoUrl == null) null else clubIdentity(league, side)?.let { it to side }
            } }.toList().groupBy({ it.first }, { it.second })
        val safe = candidates.mapNotNull { (club, sides) ->
            // Multiple different IDs from one provider are evidence of an ambiguity.
            if (sides.mapNotNull { it.id }.distinct().groupBy(::provider).values.any { it.size > 1 }) return@mapNotNull null
            val side = sides.first()
            // Do not export generic provider abbreviations (e.g. "United") into other leagues.
            club to side.copy(name = club.aliases.first(), short = club.aliases.first(),
                names = club.aliases, score = null, winner = false)
        }
        return directory.keys.filter(::reusableFootballLeague).associateWith { league ->
            safe.filter { compatibleClub(league, it.first) }.map { it.second }
        } + continentalClubs.associateWith { league -> safe.filter { compatibleClub(league, it.first) }.map { it.second } } +
            reusableClubs.map { it.country }.distinct().flatMap { country -> (1..5).map { "soccer/$country.$it" } }
                .associateWith { league -> safe.filter { compatibleClub(league, it.first) }.map { it.second } }
    }

    /** Do not override a local club identity; supplement missing teams only. */
    fun footballFallback(league: String, local: List<Side>, reusable: List<Side>): List<Side> {
        val occupied = local.flatMap { aliasKeys(it, league) }.toHashSet()
        val ids = local.mapNotNull { it.id }.toHashSet()
        return local + reusable.filter { side ->
            side.id !in ids && aliasKeys(side, league).none { it in occupied }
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
