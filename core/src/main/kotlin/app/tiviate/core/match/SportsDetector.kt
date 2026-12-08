package app.tiviate.core.match

import java.text.Normalizer

/**
 * Tells sport from the rest of the viewer's own TV guide, offline. A category naming a sport (in many languages)
 * decides; without one, a "Team A v Team B" title or a league's name counts on a sports channel only.
 */
object SportsDetector {

    // Declared before the word lists: they are folded with these.
    private val MARKS = Regex("""\p{Mn}+""")
    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")
    private val LETTER_DIGIT = Regex("""(?<=\p{L})(?=\p{N})|(?<=\p{N})(?=\p{L})""")

    private val SPORTS = words(
        "sport", "sports", "football", "soccer", "fussball", "futbol", "calcio", "voetbal", "futebol",
        "deporte", "deportes", "esporte", "esportes", "desporto", "spor", "спорт", "футбол", "хоккей", "رياضة",
        "cricket", "tennis", "rugby", "hockey", "basketball", "baseball", "nfl", "nba", "nhl", "mlb", "motorsport", "motorsports",
        "f1", "motogp", "boxing", "mma", "ufc", "wrestling", "golf", "cycling", "darts", "snooker",
        "volleyball", "water polo", "field hockey", "lacrosse", "australian football", "handball", "biathlon", "skiing",
        "волейбол", "водное поло", "хоккей на траве", "лакросс", "регби", "баскетбол", "теннис", "бейсбол",
        "гандбол", "биатлон", "лыжи", "велоспорт", "бокс", "автоспорт", "гольф", "крикет",
    )
    private val LEAGUES = words(
        "nfl", "nba", "nhl", "mlb", "ufc", "f1", "formula 1", "motogp", "darts", "premier league", "laliga", "la liga",
        "serie a", "bundesliga", "ligue 1", "champions league", "ipl", "кхл", "khl", "рпл", "российская премьер лига",
        "вхл", "мхл", "жхл", "wnba", "pwhl", "cfl", "afl", "nll", "pll", "bellator", "pfl", "indycar", "nascar",
    )
    private val FILMS = words("film", "films", "movie", "movies", "cinema", "serie", "series", "фильм", "сериал")
    private val SERIE_A = fold("serie a")
    // "Sky Sports", "BT Sport", "TNT Sports", "Fox Sports"… are found by "sport(s)".
    private val SPORTS_CHANNELS = words("sport", "sports", "espn", "bein", "dazn", "eurosport", "tsn", "supersport", "спорт", "матч", "кхл", "khl")
    private val FILLERS = words("no event", "no events", "off air", "tba", "to be announced", "check back", "coming up", "нет трансляции", "нет события")

    // Specific non-match formats, across common guide languages. Never reject a
    // full replay merely for saying "повтор", "replay", or "Wiederholung".
    private val NON_MATCH = words(
        "мхл удивляет", "неделя кхл", "обзор", "обзоры", "лучшие моменты", "подкаст",
        "highlights", "highlightshow", "highlights show", "shot clock", "podcast",
        "recap", "season review", "match review", "goals of the week",
        "review show", "magazine", "match preview", "matchday preview", "preview show",
        "предматчевый обзор", "спортивный журнал",
        "magazin", "sport magazin", "podsumowanie", "zostrihy", "zostrih",
        "sintesi", "every goal", "goals of the season", "nba action",
        "nfl monday night countdown", "nfl gameday final", "punkt für punkt mit",
        "the rebuild inside the montreal canadiens", "brothers of the world",
        "off the pitch", "player zone u23", "uno di noi", "das herz des deutschen fußballs",
        "alle spiele alle tore", "serie a top goals", "premier league review", "premier league heroes",
        "the premier league show", "premier league stories", "premier league netbusters",
        "epl weekly review", "premier league the big interview", "premier league legends",
        "uefa champions league goals show", "uefa champions league stories of the finals",
        "nba today", "nfl fantasy", "nfl total access", "basket room nba", "огляд туру",
        "the short list top 10 nba characters", "top 50 nba circus shots",
        "микрофон на судьях мхл", "uefa champions league am dienstag vorbericht",
        "кто vs кого ударная неделя",
        "mlb plays of the week", "wacky cfl moments", "raptors in 30", "you decide", "being mario götze",
        "zusammenfassung", "zusammenfassungen", "sportmagazin", "fußball podcast",
        "souhrn", "sestřih", "sestřihy", "skróty", "skrót", "magazyn ligowy",
        "rezumat", "rezumate", "resumen", "resúmenes", "résumé", "résumés",
        "samenvatting", "samenvattingen", "hoogtepunten", "melhores momentos",
        "özet", "maç özetleri",
        // Report 2026-12-08 14:04: explicit editorial formats, not generic "show",
        // "classics", "playback", "conference" or replay (which can be real broadcasts).
        "nba showtime postgame", "the association postgame",
        "conferenza stampa", "press conference", "pressekonferenz", "конференция пресс", "пресс конференция",
        "bundesliga special", "laliga top goals", "ufc connected", "debrief dazn f1",
        "plebiscyt na sportowca roku sylwetki", "jona 99 mehr sein als schein",
    )
    private val BANDY = words("хоккей с мячом", "бенди", "bandy", "bandyhockey", "russischer hockey")
    private val SERIES_PREFIX = Regex("(?iu)^\\s*[тд]/с\\s")
    fun isNonMatchProgramme(title: String): Boolean = SERIES_PREFIX.containsMatchIn(title) || NON_MATCH.foundIn(fold(title))
    /** Editorial sports programmes, not films/series, placeholders or full match replays.
     * Generic words like magazine need a sports category or a sports channel.
     */
    fun isSportsShow(title: String, categories: List<String>, sportsChannel: Boolean): Boolean {
        val text = fold(title)
        if (SERIES_PREFIX.containsMatchIn(title) || FILLERS.foundIn(text) || !NON_MATCH.foundIn(text)) return false
        val cats = categories.map(::fold)
        return cats.none(::saysFilm) && (cats.any(::namesSport) || sportsChannel)
    }
    fun isBandy(title: String): Boolean = BANDY.foundIn(fold(title))

    private val VERSUS = Regex("""\S\s+(?:vs?\.?|@|at|x|против)\s+\S""", RegexOption.IGNORE_CASE)
    private val DASH = Regex("""\S\s+[-–—/]\s+\S""")
    /** Words that only say "against" or "live", left out of [gameKey]. */
    private val KEY_NOISE = setOf("v", "vs", "at", "x", "live")

    /**
     * True for sport. A placeholder title ("No event", "TBA"…) never is, nor anything a category calls a film or series.
     * Without a sport category: a matchup or a league in the title, on a channel whose name or group is a sports one.
     */
    fun isSport(title: String, categories: List<String>, channelName: String?, groupName: String?): Boolean = when (verdict(title, categories)) {
        Verdict.NO -> false
        Verdict.YES -> true
        Verdict.ON_SPORTS_CHANNEL -> isSportsChannel(channelName, groupName)
    }

    /** What a programme says by itself, read once for all the channels it is on ([isSport] in two steps). */
    enum class Verdict { NO, YES, ON_SPORTS_CHANNEL }

    fun verdict(title: String, categories: List<String>): Verdict {
        val words = fold(title)
        if (FILLERS.foundIn(words) || NON_MATCH.foundIn(words) || SERIES_PREFIX.containsMatchIn(title)) return Verdict.NO
        val folded = categories.map(::fold)
        if (folded.any(::saysFilm)) return Verdict.NO
        if (folded.any(::namesSport)) return Verdict.YES
        return if (isMatchup(title, sportsChannel = true) || LEAGUES.foundIn(words)) Verdict.ON_SPORTS_CHANNEL else Verdict.NO
    }

    /** A sports channel by its name or group ("Sky Sports", "ESPN2", a "beIN" group). */
    fun isSportsChannel(channelName: String?, groupName: String?): Boolean =
        SPORTS_CHANNELS.foundIn(fold("${channelName.orEmpty()} ${groupName.orEmpty()}"))

    /** True when one programme's [categories] name a sport and none says film or series. */
    fun isSportCategory(categories: List<String>): Boolean = categories.map(::fold).let { c -> c.none(::saysFilm) && c.any(::namesSport) }

    /** "A v B", "A vs. B", "A @ B", "A at B", "A x B"; on a sports channel also "A - B", "A – B" and "A / B". */
    fun isMatchup(title: String, sportsChannel: Boolean): Boolean =
        VERSUS.containsMatchIn(title) || (sportsChannel && DASH.containsMatchIn(title))

    /** The same for one game however a guide writes it: "LIVE: Arsenal vs. Chelsea" → "arsenal chelsea". */
    fun gameKey(title: String): String = NameNormalizer.normalize(title).split(' ').filterNot { it in KEY_NOISE }.joinToString(" ")

    private fun namesSport(category: String) = SPORTS.foundIn(category) || LEAGUES.foundIn(category)

    // "Serie A" is a league, not a series.
    private fun saysFilm(category: String) = FILMS.foundIn(category.replace(SERIE_A, " "))

    /** " espn 2 fussball ": lower case, no accents, ß as ss, digits apart from letters, spaced for whole-word checks. */
    internal fun fold(text: String): String {
        val plain = MARKS.replace(Normalizer.normalize(text.lowercase().replace("ß", "ss"), Normalizer.Form.NFD), "")
        return " " + LETTER_DIGIT.replace(NON_WORD.replace(plain, " ").trim(), " ") + " "
    }

    private fun words(vararg list: String) = list.map(::fold)

    private fun List<String>.foundIn(folded: String) = any { folded.contains(it) }
}
