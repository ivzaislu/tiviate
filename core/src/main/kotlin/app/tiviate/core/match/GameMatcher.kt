package app.tiviate.core.match

import app.tiviate.core.sports.Game
import app.tiviate.core.sports.League
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import java.text.Normalizer

/** SURE is shown as SHOWING IT; MAYBE is a guess. */
enum class Seen { SURE, MAYBE }

/**
 * Finds an ESPN game in the viewer's guide and channel names, offline and in whole words. SURE needs both sides
 * named, or for a race or tournament the series and the event; MAYBE is one side (or, for F1, UFC and tennis, the
 * series alone) with the league's name. Time windows are the caller's.
 */
object GameMatcher {

    /** How sure the programme [title] (with [subtitle]) is to show [game]; null when it doesn't. */
    fun programme(game: Game, league: League, title: String, subtitle: String?): Seen? {
        if (SportsDetector.isNonMatchProgramme(title)) return null
        val text = fold("$title ${subtitle.orEmpty()}")
        if (elsewhere(text, game, league)) return null
        val leagueWord = words(league.words).foundIn(text)
        val home = game.home
        val away = game.away
        val sure: Boolean
        val oneSide: Boolean
        if (home != null && away != null) {
            val (h, a) = named(text, home, away, league)
            sure = h && a
            oneSide = h || a
        } else {
            sure = leagueWord && eventWords(game, league).foundIn(text)
            oneSide = false
        }
        return when {
            sure -> Seen.SURE
            league.guesses && leagueWord && (oneSide || league.event) &&
                // A named matchup with only one matching club may be another fixture.
                // Keep one-club guesses only for generic listings, not "A vs B".
                !(home != null && away != null &&
                    (SportsDetector.isMatchup(title, true) || subtitle?.let { SportsDetector.isMatchup(it, true) } == true)) -> Seen.MAYBE
            else -> null
        }
    }

    /** True when a channel's own name names both sides, as providers' event channels do ("NFL 05: Saints @ Bengals"). */
    fun channelNamesGame(game: Game, channelName: String): Boolean {
        val home = game.home ?: return false
        val away = game.away ?: return false
        val text = fold(channelName)
        val league = Leagues.byId(game.league)
        return !elsewhere(text, game, league) && named(text, home, away, league).let { (h, a) -> h && a }
    }

    /** True when [channelName] is [network]'s own channel: "FOX 5 New York" for FOX, but not "Fox News", "ESPN 2" or "CBS Sports Network". */
    fun network(network: String, channelName: String): Boolean {
        val channel = fold(NameNormalizer.normalize(channelName))
        return networkTerms(network).map(::fold).any { name ->
            val next = channel.removePrefix(name).substringBefore(' ')
            channel.startsWith(name) && (next.isEmpty() || (next !in SISTERS && (name.trim() in BROADCAST || next !in CABLE_SISTERS)))
        }
    }

    /** Channel names to look for when the feed lists [network]; none for streaming apps ("ESPN+", "Peacock", "NBA League Pass"). */
    fun networkTerms(network: String): List<String> {
        val folded = fold(network)
        if (network.trim().endsWith("+") || ".com" in network.lowercase() || STREAMING.foundIn(folded)) return emptyList()
        val names = SHORT_FORMS[folded.trim()] ?: listOf(NON_WORD.replace(network.lowercase(), " ").trim())
        // The channel search keeps "ESPN2" as one word and "ESPN 2" as two: look for both.
        return names.flatMap { listOf(it, fold(it).trim()) }.distinct()
    }

    /**
     * LIKE patterns, ready to bind ("%man%city%"), for the query that finds a game's candidate programmes: each side's
     * names with and without accents, plus the league's words where they alone can match (no sides, or F1, UFC, tennis).
     */
    fun terms(game: Game, league: League): List<String> {
        val sides = listOfNotNull(game.home, game.away)
        val texts = sides.flatMap { names(it, league) } + if (league.event || sides.size < 2) league.words else emptyList()
        val patterns = texts.flatMap { name ->
            // SQLite LIKE folds ASCII only. Retain the original Cyrillic spelling and common case variants.
            val variants = if (name.any { it in 'А'..'я' || it == 'Ё' || it == 'ё' })
                listOf(name, name.lowercase(), name.uppercase(), name.lowercase().replaceFirstChar { it.titlecase() },
                    name.lowercase().split(' ').joinToString(" ") { it.replaceFirstChar { c -> c.titlecase() } }, plain(name))
            else listOf(name.lowercase(), plain(name))
            variants.map(::like)
        }.distinct()
        // "%afc%bournemouth%" finds nothing that "%bournemouth%" doesn't.
        return patterns.filter { p -> patterns.none { q -> q != p && q.trim('%') in p } }
    }

    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")
    private val MARKS = Regex("""\p{Mn}+""")

    private val REPLAY = words(
        "highlights", "replay", "classic", "classics", "rewind", "review", "recap", "best of", "magazine", "encore", "repeat",
        "re air", "condensed", "extended", "goals", "match of the day", "повтор", "обзор", "лучшие моменты", "ретро",
    )
    private val LIVE = words("live", "прямой эфир", "прямая трансляция")
    private val YOUTH = words("women", "womens", "ladies", "reserves", "youth", "u18", "u19", "u20", "u21", "u23", "женщины", "молодежный", "молодёжный")
    /** Each sport's own name in guides: a programme naming only another sport is another game ("NCAA Basketball: Georgia at Kentucky"). */
    private val SPORT_NAMES = mapOf(
        "soccer" to words("football", "soccer", "futbol", "fussball", "calcio", "futebol", "voetbal", "футбол", "рпл"),
        "football" to words("football", "nfl", "ncaaf", "futbol americano"),
        "basketball" to words("basketball", "basket", "baloncesto", "nba", "нба", "баскетбол", "ncaab", "euroleague"),
        "hockey" to words("hockey", "hokejs", "eishockey", "nhl", "нхл", "khl", "хоккей", "кхл", "мхл", "вхл"),
        "baseball" to words("baseball", "beisbol", "mlb"),
        "cricket" to words("cricket"),
        "rugby" to words("rugby", "регби"),
        "rugby-league" to words("rugby", "rugby league", "регби"),
        "australian-football" to words("australian football", "afl", "австралийский футбол"),
        "field-hockey" to words("field hockey", "хоккей на траве"),
        "volleyball" to words("volleyball", "волейбол"),
        "water-polo" to words("water polo", "водное поло"),
        "lacrosse" to words("lacrosse", "лакросс"),
        "handball" to words("handball", "balonmano", "гандбол"),
    )
    /** Not part of an event's own name ("Etihad Airways Abu Dhabi Grand Prix" → etihad, dhabi). */
    private val GENERIC = setOf(
        "grand", "prix", "airways", "open", "final", "finals", "masters", "championship", "championships", "tour", "cup", "world",
        "series", "international", "presented", "fight", "night",
    )
    private val CLUB = setOf("fc", "afc", "cf", "sc", "ac", "as", "ssc", "cd", "ud", "vfb", "vfl", "fk", "sk")
    /** Guides' short forms of clubs the feed spells out. */
    private val ALIASES = mapOf(
        "manchester united" to listOf("man united", "man utd"),
        "tottenham hotspur" to listOf("tottenham"),
        "wolverhampton wanderers" to listOf("wolves"),
        "nottingham forest" to listOf("nottm forest"),
        "paris saint-germain" to listOf("paris sg", "psg"),
        "internazionale" to listOf("inter"),
        "borussia dortmund" to listOf("dortmund", "bvb"),
        "bayern munich" to listOf("bayern munchen"),
        "atletico madrid" to listOf("atleti"),
        "barcelona" to listOf("barca"),
        "west ham united" to listOf("west ham"),
        "leeds united" to listOf("leeds"),
        "newcastle united" to listOf("newcastle"),
        "sheffield united" to listOf("sheff utd"),
    ).mapKeys { fold(it.key) }

    /** League-scoped aliases: a football club must not inherit a hockey team's nickname. */
    // Explicit, bidirectional aliases for common European clubs. Never use across sports.
    private val SOCCER_RUSSIAN = aliasGroups(
        listOf("Arsenal", "Арсенал"), listOf("Chelsea", "Челси", "Челсі"),
        listOf("Manchester City", "Man City", "Манчестер Сити", "Манчестер Сіті"), listOf("Manchester United", "Man United", "Man Utd", "Манчестер Юнайтед"),
        listOf("Liverpool", "Ливерпуль", "Ліверпуль"), listOf("Tottenham Hotspur", "Tottenham", "Тоттенхэм", "Тоттенгем Готспур"),
        listOf("Bayern Munich", "Bayern München", "Bayern", "Бавария"),
        listOf("Borussia Dortmund", "Дортмунд", "Боруссия Дортмунд", "Боруссия Д"),
        listOf("Real Madrid", "Реал Мадрид", "Реал"), listOf("Barcelona", "Барселона"),
        listOf("Atletico Madrid", "Atlético Madrid", "Atletico de Madrid", "Atlético de Madrid", "Атлетико Мадрид", "Атлетико"),
        listOf("Fiorentina", "Фиорентина"), listOf("Raków Częstochowa", "Rakow Czestochowa", "Raków", "Ракув", "Ракув Ченстохова"),
        listOf("Juventus", "Ювентус"), listOf("Internazionale", "Inter Milan", "Inter", "Интер"),
        listOf("AC Milan", "Milan", "Милан"), listOf("Napoli", "Наполи"),
        listOf("Roma", "Рома"), listOf("Lazio", "Лацио"), listOf("Sevilla", "Севилья"),
        listOf("Málaga", "Malaga", "Малага"), listOf("Paris Saint-Germain", "PSG", "ПСЖ"),
        listOf("Ajax", "Ajax Amsterdam", "AFC Ajax Amsterdam", "Аякс"), listOf("PSV Eindhoven", "PSV", "ПСВ"), listOf("Feyenoord", "Feyenoord Rotterdam", "Фейеноорд", "Фейенорд"),
        listOf("RB Leipzig", "RasenBallsport Leipzig", "РБ Лейпциг", "Лейпциг"),
        listOf("Mainz", "Mainz 05", "1. FSV Mainz 05", "Майнц", "Майнц 05"),
        listOf("Strasbourg", "RC Strasbourg Alsace", "RC Strasbourg", "Страсбур"),
        listOf("Lorient", "FC Lorient", "Лорьян"),
        listOf("Hibernian", "FC Hibernian", "Hibernian FC", "Хиберниан"),
        listOf("Rangers", "Glasgow Rangers", "Rangers FC", "Рейнджерс", "Глазго Рейнджерс"),
        listOf("Everton", "Эвертон"), listOf("Fulham", "Фулхэм", "Фулем", "Фулгем"),
        listOf("Brentford", "Брентфорд"), listOf("Bournemouth", "AFC Bournemouth", "Борнмут"),
        listOf("Hull City", "Hull", "Халл Сити", "Галл Сіті"), listOf("Leeds United", "Leeds", "Лидс", "Лидс Юнайтед", "Лідс Юнайтед"),
        listOf("Ipswich Town", "Ipswich", "Ипсвич", "Ипсвич Таун"),
        listOf("Celta Vigo", "Celta de Vigo", "RC Celta", "Celta", "Сельта"),
        listOf("Real Betis", "Betis", "Реал Бетис", "Бетис"),
        listOf("Rayo Vallecano", "Rayo", "Райо Вальекано", "Райо Вальекано де Мадрид"),
        listOf("Monaco", "AS Monaco", "Монако"), listOf("Angers", "Angers SCO", "Анже"),
        listOf("Sporting CP", "Sporting Lisbon", "Sporting Lissabon", "Sporting Lisboa", "Спортинг Лиссабон"),
        listOf("Maritimo", "Marítimo", "Maritimo Funchal", "CS Marítimo", "Маритиму", "Маритимо"),
        listOf("Union Saint-Gilloise", "Royale Union Saint-Gilloise", "Union SG", "Union St Gilloise", "Юнион Сент-Жиллуаз", "Юнион"),
        listOf("Lech Poznan", "Lech Poznań", "Лех Познань", "Лех"),
        listOf("FC Salzburg", "Red Bull Salzburg", "RB Salzburg", "Зальцбург", "Ред Булл Зальцбург"),
        listOf("Ararat-Armenia", "FC Ararat-Armenia", "Арарат-Армения"),
        listOf("Iberia 1999", "FC Iberia 1999", "Иберия 1999"),
        listOf("Getafe", "Хетафе"),
        listOf("SC Freiburg", "Freiburg", "Фрайбург"),
        listOf("Aston Villa", "Aston Villa FC", "Астон Вилла"),
        listOf("Crystal Palace", "Crystal Palace FC", "Кристал Пэлас", "Кристал Пэлэс"),
        listOf("Galatasaray", "Galatasaray SK", "Галатасарай"),
        listOf("Coventry City", "Coventry", "Ковентри Сити", "Ковентри", "Ковентрі Сіті"),
        listOf("Eintracht Frankfurt", "Айнтрахт Франкфурт", "Айнтрахт"),
        listOf("Werder Bremen", "SV Werder Bremen", "Werder", "Вердер Бремен", "Вердер"),
        listOf("Dundee FC", "Dundee", "Данди"),
        listOf("Celtic", "Celtic FC", "Селтик"),
        listOf("Viktoria Plzen", "Viktoria Plzeň", "FC Viktoria Pilzno", "Виктория Пльзень"),
        listOf("Benfica", "SL Benfica", "Бенфика"),
        listOf("Hoffenheim", "TSG Hoffenheim", "TSG 1899 Hoffenheim", "Хоффенхайм"),
        listOf("Sturm Graz", "SK Sturm Graz", "SK Puntigamer Sturm Graz", "Штурм Грац"),
        listOf("Austria Vienna", "Austria Wien", "FK Austria Wien", "Аустрия Вена"),
        listOf("Nottingham Forest", "Nottingham", "Ноттингем Форест", "Ноттингем", "Ноттінгем Форест"),
        listOf("Brighton & Hove Albion", "Brighton and Hove Albion", "Brighton", "Брайтон", "Брайтон енд Гоув Альбіон"),
        listOf("VfB Stuttgart", "Stuttgart", "Stoccarda", "Штутгарт"),
        listOf("SV Elversberg", "Elversberg", "Эльверсберг", "Эльферсберг"),
        listOf("Toulouse", "Тулуза"),
        listOf("Marseille", "Olympique Marseille", "Olympique de Marseille", "Olympique Marsylia", "Марсель"),
        listOf("Nice", "OGC Nice", "Ницца"),
        listOf("Athletic Club", "Athletic Bilbao", "Athletic Club Bilbao", "Атлетик Бильбао", "Атлетик"),
        listOf("Union Berlin", "1. FC Union Berlin", "Унион Берлин"),
        listOf("Hamburg", "Hamburger SV", "Гамбург"),
        listOf("Olympiacos", "Olympiakos", "Olympiakos SFP", "Олимпиакос"),
        listOf("Slavia Prague", "Slavia Praha", "Slavia Prag", "Slavia Praga", "Славия Прага"),
        listOf("Bodo/Glimt", "Bodø/Glimt", "FK Bodo/Glimt", "FK Bodø/Glimt", "Будё-Глимт", "Буде-Глимт"),
        listOf("AEK Athens", "AEK Atena", "АЕК Афины", "АЕК"),
        listOf("Bayer Leverkusen", "Bayer 04 Leverkusen", "Байер Леверкузен", "Байер 04"),
        listOf("Borussia Monchengladbach", "Borussia Mönchengladbach", "Боруссия М", "Боруссия Менхенгладбах"),
        listOf("Willem II", "Willem II Tilburg"),
        listOf("TSV Hartberg", "Hartberg", "TSV Egger Glas Hartberg"),
        listOf("Grazer AK", "Grazer AK 1902", "GAK 1902"),
        listOf("Villarreal", "Villareal", "Вильярреал"),
    )
    /** Names in different languages are explicit aliases, not transliteration guesses. */
    private val NBA_ALIASES = aliasGroups(
        listOf("Atlanta Hawks", "Атланта Хоукс"), listOf("Boston Celtics", "Бостон Селтикс"),
        listOf("Brooklyn Nets", "Бруклин Нетс"), listOf("Charlotte Hornets", "Шарлотт Хорнетс"),
        listOf("Chicago Bulls", "Чикаго Буллз", "Чикаго Буллс"),
        listOf("Cleveland Cavaliers", "Кливленд Кавальерс"), listOf("Dallas Mavericks", "Даллас Маверикс"),
        listOf("Denver Nuggets", "Денвер Наггетс"), listOf("Detroit Pistons", "Детройт Пистонс"),
        listOf("Golden State Warriors", "Голден Стэйт Уорриорз", "Голден Стейт Уорриорз"),
        listOf("Houston Rockets", "Хьюстон Рокетс", "Hjūstonas Rockets"), listOf("Indiana Pacers", "Indiana", "Индиана Пэйсерс", "Индиана Пейсерс"),
        listOf("LA Clippers", "Los Angeles Clippers", "Лос-Анджелес Клипперс"),
        listOf("Los Angeles Lakers", "LA Lakers", "Лос-Анджелес Лейкерс"),
        listOf("Memphis Grizzlies", "Мемфис Гриззлис"), listOf("Miami Heat", "Miami", "Майами Хит"),
        listOf("Milwaukee Bucks", "Милуоки Бакс"), listOf("Minnesota Timberwolves", "Миннесота Тимбервулвз"),
        listOf("New Orleans Pelicans", "Нью-Орлеан Пеликанс"),
        listOf("New York Knicks", "Нью-Йорк Никс"),
        listOf("Oklahoma City Thunder", "Оклахома-Сити Тандер", "Оклахома Сити Тандер"),
        listOf("Orlando Magic", "Орландо Мэджик"),
        listOf("Philadelphia 76ers", "Филадельфия Сиксерс", "Филадельфия 76"),
        listOf("Phoenix Suns", "Финикс Санз", "Fīniksas Suns"), listOf("Portland Trail Blazers", "Портленд Трэйл Блэйзерс", "Портленд Трейл Блейзерс"),
        listOf("Sacramento Kings", "Сакраменто Кингз"), listOf("San Antonio Spurs", "Сан-Антонио Спёрс", "Сан-Антонио Сперс"),
        listOf("Toronto Raptors", "Торонто Рэпторс", "Торонто Репторс"),
        listOf("Utah Jazz", "Юта Джаз"), listOf("Washington Wizards", "Вашингтон Уизардс"),
    )
    // Only the Asian competitions: similarly named clubs in other confederations
    // are not interchangeable. Do not equate bare Al Ahli or Al Hilal globally.
    private val AFC_ALIASES = aliasGroups(
        listOf("Pakhtakor", "Pakhtakor Tashkent", "Пахтакор"),
        listOf("Tractor", "Tractor FC", "Tractor Sazi", "Трактор"),
        listOf("Al Wasl", "Al-Wasl", "Аль Васл", "Аль-Васл"),
        listOf("Al Shamal", "Al-Shamal", "Аль-Шамаль"),
        listOf("Al Qadsiah", "Al-Qadsiah", "Аль-Кадисия", "Аль-Кадисия Эль-Хубар"),
        listOf("Shabab Al Ahli", "Shabab Al-Ahli Dubai", "Шабаб Аль-Ахли"),
        listOf("Al Ain", "Al-Ain", "Аль Айн", "Аль-Айн"),
        listOf("Esteghlal", "Esteghlal Tehran", "Эстеглал"),
        listOf("Al Gharafa", "Al-Gharafa", "Аль-Гарафа", "Аль-Графа"),
    )
    private val NBL_ALIASES = aliasGroups(
        listOf("Sydney Kings", "Сидней Кингз", "Сидней Кингс"),
        listOf("Perth Wildcats", "Перт Уайлдкэтс", "Перт Уайлдкатс"),
    )
    private val NHL_ALIASES = aliasGroups(
        listOf("Montreal Canadiens", "Montréal Canadiens", "Monreālas Canadiens", "Монреаль Канадиенс"),
        listOf("Florida Panthers", "Floridas Panthers", "Флорида Пантерз", "Флорида Пантерс"),
        listOf("Colorado Avalanche", "Колорадо Эвеланш", "Колорадо Аваланш"),
        listOf("New York Islanders", "Нью-Йорк Айлендерс"),
        listOf("New York Rangers", "Нью-Йорк Рейнджерс"),
        listOf("Toronto Maple Leafs", "Торонто Мэйпл Лифс", "Торонто Мейпл Лифс"),
        listOf("Boston Bruins", "Бостон Брюинз"), listOf("Tampa Bay Lightning", "Тампа-Бэй Лайтнинг"),
        listOf("Edmonton Oilers", "Эдмонтон Ойлерз"), listOf("Washington Capitals", "Вашингтон Кэпиталз"),
        listOf("Pittsburgh Penguins", "Питтсбург Пингвинз"), listOf("Chicago Blackhawks", "Чикаго Блэкхокс"),
        listOf("Detroit Red Wings", "Детройт Ред Уингз"), listOf("Vegas Golden Knights", "Вегас Голден Найтс"),
        listOf("Anaheim Ducks", "Анахайм Дакс"), listOf("Buffalo Sabres", "Баффало Сейбрз"),
        listOf("Calgary Flames", "Калгари Флэймз", "Калгари Флэймс"), listOf("Carolina Hurricanes", "Каролина Харрикейнз"),
        listOf("Columbus Blue Jackets", "Коламбус Блю Джекетс"), listOf("Dallas Stars", "Даллас Старз"),
        listOf("Los Angeles Kings", "Лос-Анджелес Кингз"), listOf("Minnesota Wild", "Миннесота Уайлд"),
        listOf("Nashville Predators", "Нэшвилл Предаторз"), listOf("New Jersey Devils", "Нью-Джерси Девилз"),
        listOf("Ottawa Senators", "Оттава Сенаторз"), listOf("Philadelphia Flyers", "Филадельфия Флайерз"),
        listOf("San Jose Sharks", "Сан-Хосе Шаркс"), listOf("Seattle Kraken", "Сиэтл Кракен"),
        listOf("St Louis Blues", "St. Louis Blues", "Сент-Луис Блюз"), listOf("Vancouver Canucks", "Ванкувер Кэнакс"),
        listOf("Winnipeg Jets", "Виннипег Джетс"), listOf("Utah Mammoth", "Юта Маммот", "Юта Мамонт"),
    )
    private val RPL_ALIASES = aliasGroups(
        listOf("Spartak Moscow", "Spartak Moskva", "Spartak", "Спартак", "Спартак Москва"),
        listOf("Zenit St Petersburg", "Zenit Saint Petersburg", "Zenit", "Зенит", "Зенит Санкт-Петербург"),
        listOf("CSKA Moscow", "CSKA Moskva", "CSKA", "ЦСКА", "ЦСКА Москва"),
        listOf("Lokomotiv Moscow", "Lokomotiv Moskva", "Lokomotiv", "Локомотив", "Локомотив Москва"),
        listOf("Dynamo Moscow", "Dinamo Moscow", "Dinamo Moskva", "Динамо Москва", "Динамо М"),
        listOf("FC Krasnodar", "Krasnodar", "Краснодар"),
        listOf("Rubin Kazan", "Rubin", "Рубин"),
        listOf("Rostov", "FC Rostov", "Ростов"),
        listOf("Akhmat Grozny", "Akhmat", "Ахмат"),
        listOf("Krylia Sovetov", "Krylya Sovetov", "Крылья Советов"),
        listOf("Orenburg", "FC Orenburg", "Gazovik Orenburg", "Оренбург"),
        listOf("Baltika Kaliningrad", "Baltika", "Балтика"),
        listOf("Dynamo Makhachkala", "Dinamo Makhachkala", "Динамо Махачкала"),
        listOf("Nizhny Novgorod", "Pari Nizhny Novgorod", "Pari NN", "Пари НН", "Нижний Новгород"),
        listOf("Sochi", "FC Sochi", "Сочи"),
        listOf("Akron Togliatti", "Akron Tolyatti", "Akron", "Акрон"),
        listOf("Fakel Voronezh", "Fakel", "Факел"),
        listOf("Rodina Moscow", "Rodina", "Родина"),
    )
    private val KHL_ALIASES = aliasGroups(
        listOf("Ак Барс", "Ak Bars"), listOf("Авангард", "Avangard"),
        listOf("Автомобилист", "Avtomobilist"), listOf("Адмирал", "Admiral"),
        listOf("Амур", "Amur"), listOf("Барыс", "Barys"),
        listOf("Витязь", "Vityaz"), listOf("Куньлунь Ред Стар", "Kunlun Red Star"),
        listOf("Лада", "Lada"), listOf("Локомотив", "Lokomotiv"),
        listOf("Металлург", "Металлург Мг", "Metallurg Magnitogorsk", "Металлург Магнитогорск"),
        listOf("Нефтехимик", "Neftekhimik"), listOf("Салават Юлаев", "Salavat Yulaev"),
        listOf("Северсталь", "Severstal"), listOf("Сибирь", "Sibir"),
        listOf("СКА", "SKA", "SKA St Petersburg"), listOf("ЦСКА", "CSKA", "CSKA Moscow"),
        listOf("Спартак", "Spartak Moscow"), listOf("Торпедо", "Torpedo Nizhny Novgorod"),
        listOf("Трактор", "Traktor"), listOf("Сочи", "HC Sochi"),
        listOf("Динамо Москва", "Динамо М", "Dynamo Moscow", "Dinamo Moscow"),
        listOf("Динамо Минск", "Динамо Мн", "Dinamo Minsk", "Dynamo Minsk"),
        listOf("Драконы", "Шанхайские драконы", "Shanghai Dragons"),
    )

    /** Youth clubs are not their parent KHL clubs. City abbreviations are scoped to MHL. */
    private val MHL_ALIASES = aliasGroups(
        listOf("МХК Динамо М", "МХК Динамо Москва", "МХК Динамо (Москва)", "МХК Динамо (М)", "MHK Dynamo Moscow", "MHC Dynamo Moscow"),
        listOf("МХК Динамо СПб", "МХК Динамо Санкт-Петербург", "МХК Динамо (Санкт-Петербург)", "МХК Динамо (СПб)", "MHK Dynamo St Petersburg", "MHC Dynamo St Petersburg"),
        listOf("Стальные Лисы", "Stalnye Lisy", "Steel Foxes"),
    )
    private val nonEuropeanChampions = words(
        "afc champions league", "лига чемпионов afc", "лига чемпионов афк",
        "афк лига чемпионов", "afc лига чемпионов", "азиатская лига чемпионов",
        "caf champions league", "лига чемпионов caf", "лига чемпионов каф", "африканская лига чемпионов",
    )
    private val hockeyCompetitions = mapOf(
        Leagues.KHL to words("кхл", "khl"),
        Leagues.MHL to words("мхл", "mhl"),
        Leagues.VHL to words("вхл", "vhl"),
        Leagues.WHL to words("жхл", "whl"),
        "hockey/nhl" to words("нхл", "nhl"),
    )

    private fun aliasGroups(vararg groups: List<String>): Map<String, List<String>> =
        groups.flatMap { group -> group.map { fold(it) to group } }.toMap()

    /** Exact artwork aliases, used only inside an identified competition, not to infer a game or score. */
    fun artworkNames(side: Side, league: League): List<String> = (names(side, league) + side.names).distinct()

    /** Additional channel-index terms for these two opt-in leagues only. */
    fun russianChannelTerms(side: Side, league: League): List<String> =
        if (league.id == Leagues.RPL || league.id == Leagues.KHL) {
            names(side, league).sortedBy { it.length }
                .groupBy { it.any { c -> c in 'А'..'я' || c == 'Ё' || c == 'ё' } }
                .values.flatMap { it.take(2) }
        } else emptyList()

    /** ESPN's short network names, as channels are called. */
    private val SHORT_FORMS = mapOf(
        "usa net" to listOf("usa network"),
        "nhl net" to listOf("nhl network"),
        "nfl net" to listOf("nfl network"),
        "mlb net" to listOf("mlb network"),
        "fs1" to listOf("fox sports 1", "fs1"),
        "fs2" to listOf("fox sports 2", "fs2"),
        "cbssn" to listOf("cbs sports network"),
        "btn" to listOf("big ten network"),
        "accn" to listOf("acc network"),
        "secn" to listOf("sec network"),
        "tele" to listOf("telemundo"),
    ).mapKeys { fold(it.key).trim() }
    private val STREAMING = words(
        "app", "league pass", "season pass", "peacock", "apple tv", "prime video", "amazon", "dazn", "netflix", "max", "hulu",
        "youtube", "fubo", "sling", "ppv", "pay per view",
    )
    /** The word after a network's name that makes it a sister channel ("Fox News", "CBS Reality"). */
    private val SISTERS = setOf(
        "news", "business", "deportes", "sports", "sport", "kids", "life", "music", "movies", "film", "plus", "extra", "xtra",
        "reality", "crime", "brasil", "serie", "series", "tv", "weather", "classic",
    )
    /** "ESPN 2" is a sister, but "CBS 2 New York" is CBS's own local station. */
    private val CABLE_SISTERS = setOf("2", "3", "u")
    private val BROADCAST = setOf("abc", "cbs", "nbc", "fox", "cw", "the cw", "pbs", "telemundo", "univision", "unimas", "ion")

    /** A replay, another series or sport, or a women's or youth game when [game] isn't one. */
    private fun elsewhere(text: String, game: Game, league: League?): Boolean {
        if (REPLAY.foundIn(text) && !LIVE.foundIn(text)) return true
        if (game.league.startsWith("hockey/") && SportsDetector.isBandy(text)) return true
        if (league != null && words(league.notWords).foundIn(text)) return true
        // Explicit continental identifiers must never bind a programme to the
        // similarly named UEFA competition, even if a club name happens to match.
        if (game.league == "soccer/uefa.champions" && nonEuropeanChampions.foundIn(text)) return true
        if (game.league in hockeyCompetitions) {
            val explicit = hockeyCompetitions.filterValues { it.foundIn(text) }.keys
            if (explicit.isNotEmpty() && game.league !in explicit) return true
        }
        if (league?.event != true && YOUTH.any { it in text && it !in own(game) }) return true
        val sport = SPORT_NAMES[game.league.substringBefore('/')] ?: return false
        return !sport.foundIn(text) && SPORT_NAMES.values.any { it.foundIn(text) }
    }

    private fun own(game: Game) =
        fold((listOf(game.title) + listOfNotNull(game.home, game.away).flatMap { names(it, Leagues.byId(game.league)) }).joinToString(" "))

    /** Which sides [text] names. Longer names go first and are blanked out, so "Michigan" isn't found inside "Michigan State". */
    private fun named(text: String, home: Side, away: Side, league: League?): Pair<Boolean, Boolean> {
        var rest = text
        var h = false
        var a = false
        val all = names(home, league).map { fold(it) to true } + names(away, league).map { fold(it) to false }
        for ((name, isHome) in all.sortedByDescending { it.first.length }) {
            if (name !in rest) continue
            rest = rest.replace(name, " ")
            if (isHome) h = true else a = true
        }
        return h to a
    }

    /**
     * A side's names of 3+ letters: the feed's, the same without club letters ("AFC Bournemouth" → "Bournemouth"), and
     * [ALIASES]. College teams leave out the bare mascot ("Bulldogs"): many schools share one.
     */
    private fun names(side: Side, league: League?): List<String> {
        val feed = (listOf(side.name, side.short) + if (league?.guesses == false) emptyList() else side.names).distinct()
        val bare = feed.map { name -> name.split(' ').dropWhile { fold(it).trim() in CLUB }.dropLastWhile { fold(it).trim() in CLUB }.joinToString(" ") }
        val all = (feed + bare).distinct()
        val regional = when (league?.id) {
            Leagues.RPL -> RPL_ALIASES
            Leagues.KHL -> KHL_ALIASES
            Leagues.MHL -> MHL_ALIASES
            "basketball/nba" -> NBA_ALIASES
            "basketball/nbl" -> NBL_ALIASES
            "soccer/afc.champions", "soccer/afc.champions_qual" -> AFC_ALIASES
            "hockey/nhl" -> NHL_ALIASES
            else -> if (league?.id?.startsWith("soccer/") == true) SOCCER_RUSSIAN else emptyMap()
        }
        return (all + all.flatMap { ALIASES[fold(it)].orEmpty() + regional[fold(it)].orEmpty() })
            .filter { fold(it).count(Char::isLetter) >= 3 }.distinct()
    }

    /** The 4+-letter words of a race's or tournament's own name, without the session ("· Race"), generic words and the league's. */
    private fun eventWords(game: Game, league: League): List<String> {
        val leagueWords = league.words.flatMap { fold(it).trim().split(' ') }.toSet()
        return fold(game.title.substringBefore(" · ")).trim().split(' ')
            .filter { it.length >= 4 && it.all(Char::isLetter) && it !in GENERIC && it !in leagueWords }
            .map { " $it " }
    }

    private fun like(text: String) = "%" + NON_WORD.replace(text, "%").trim('%') + "%"

    private fun plain(text: String) = MARKS.replace(Normalizer.normalize(text.lowercase().replace("ß", "ss"), Normalizer.Form.NFD), "")

    private fun fold(text: String) = SportsDetector.fold(text)

    private fun words(vararg list: String) = list.map(::fold)

    private fun words(list: List<String>) = list.map(::fold)

    private fun List<String>.foundIn(text: String) = any { it in text }
}
