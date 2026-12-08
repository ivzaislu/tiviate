package app.tiviate.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SportsArtworkTest {
    private val conference = "soccer/uefa.europa.conf"
    private val directoryJson = """{"sports":[{"leagues":[{"logos":[{"href":"https://example.test/league.png"}],"teams":[
        {"team":{"id":"a","displayName":"Fiorentina","shortDisplayName":"Fiorentina","logos":[{"href":"https://example.test/fio.png"}]}},
        {"team":{"id":"b","displayName":"Raków Częstochowa","shortDisplayName":"Raków","logos":[{"href":"https://example.test/rakow.png"}]}}
    ]}]}]}"""

    @Test fun polishGuideRepeatUsesClubCrestsNotAFabricatedScore() {
        val title = "ACF Fiorentina – Raków Częstochowa. Piłka nożna: Liga Konferencji UEFA, mecz 1/16 finału"
        assertEquals(conference, SportsArtwork.league(title, null))
        val directory = SportsArtwork.espnDirectory(directoryJson)
        assertEquals("https://example.test/league.png", directory.logoUrl)
        val match = SportsArtwork.guide(title, conference, directory.teams)!!
        assertEquals("https://example.test/fio.png", match.first.logoUrl)
        assertEquals("https://example.test/rakow.png", match.second.logoUrl)
        assertNull(match.first.score)
        assertNull(match.second.score)
        assertNull(SportsArtwork.guide("Fiorentina – Unknown. Liga Konferencji UEFA", conference, directory.teams))
    }

    @Test fun countryArtworkUsesCachedDomesticTeamsButNeverAssignsCompetition() {
        fun team(id: String, name: String) = Side(id, name, name, emptyList(), "3", true, "https://example.test/$id.png")
        val a = team("101", "Eintracht Frankfurt")
        val b = team("102", "Werder Bremen")
        val matcher = SportsCountryArtwork(mapOf("soccer/ger.1" to LeagueArtwork(listOf(a)),
            "soccer/ger.2" to LeagueArtwork(listOf(b, a))))
        val match = matcher.match("Футбол. Германия. Айнтрахт Франкфурт – Вердер Бремен", null, null)!!
        assertEquals(SportsCountryArtwork.UNKNOWN_COMPETITION, match.league)
        assertEquals(a.id, match.first.id)
        assertEquals(b.id, match.second.id)
        assertNull(match.first.score)
        assertFalse(match.second.winner)
        assertNull(match.previousGameId)
        assertNotNull(matcher.match("Deutschland: Eintracht Frankfurt – Werder Bremen", null, "Football"))
        assertNull(matcher.match("Deutschland: Eintracht Frankfurt – Werder Bremen", null, null))
        assertNull(matcher.match("Футбол. Италия. Eintracht Frankfurt – Werder Bremen", null, null))
        assertNull(matcher.match("Футбол. Германия. Eintracht Frankfurt – Werder Bremen", null, "Basketball"))
        assertNull(matcher.match("Футбол. Германия. Eintracht Frankfurt – Werder Bremen", null, "Women's Football"))
        assertNull(matcher.match("Футбол. Германия. Eintracht Frankfurt U21 – Werder Bremen", null, null))
        assertNull(matcher.match("Футбол. Германия. Eintracht Frankfurt – Werder Bremen", "Футбол. Австрия. Eintracht Frankfurt – Werder Bremen", null))
        val duplicate = SportsCountryArtwork(mapOf("soccer/ger.1" to LeagueArtwork(listOf(a, b)),
            "soccer/ger.2" to LeagueArtwork(listOf(a.copy(id = "999", logoUrl = null)))))
        assertNull(duplicate.match("Футбол. Германия. Eintracht Frankfurt – Werder Bremen", null, null))
        val otherProvider = SportsCountryArtwork(mapOf("soccer/ger.1" to LeagueArtwork(listOf(a, b.copy(id = "matchtv:102")))))
        assertNull(otherProvider.match("Футбол. Германия. Eintracht Frankfurt – Werder Bremen", null, null))
    }

    @Test fun countryArtworkUsesPresentationAliasesButNotOtherCountriesOrAmbiguousIds() {
        fun team(id: String, name: String) = Side(id, name, name, emptyList(), null, false, "https://example.test/$id.png")
        val a = team("101", "Toulouse FC")
        val b = team("102", "Paris Saint-Germain")
        val title = "Футбол. Франция. Тулуза – ПСЖ"
        val matcher = SportsCountryArtwork(mapOf("soccer/fra.1" to LeagueArtwork(listOf(a, b))))
        assertEquals("101", matcher.match(title, null, null)?.first?.id)
        assertNull(matcher.match("Франция. Тулуза – ПСЖ", null, null))
        assertNull(matcher.match("Футбол. Италия. Тулуза – ПСЖ", null, null))
        val ambiguous = SportsCountryArtwork(mapOf("soccer/fra.1" to LeagueArtwork(listOf(a, b, a.copy(id = "999", logoUrl = null)))))
        assertNull(ambiguous.match(title, null, null))
    }

    @Test fun guideOnlyCompetitionsAreNotScoreboardRoutes() {
        val examples = listOf(
            "УПЛ. Епіцентр – Оболонь. 12 тур. 2025/26" to "ukraine-premier",
            "Футбол. Первая лига. Нефтехимик – Ротор. 19 тур" to "first-league-unspecified",
            "Piłka nożna: Betclic 1. Liga – mecz: Ruch Chorzów – Puszcza Niepołomice" to "poland-first",
            "Energa Trefl Sopot – Zastal Zielona Góra. Koszykówka mężczyzn: PGE Basket Liga" to "poland-basket",
            "ZAKSA Kędzierzyn-Koźle – PGE Projekt Warszawa. Siatkówka mężczyzn: TAURON Liga" to "poland-volley",
            "Гандбол. Чемпионат Европы. Женщины. Словения – Черногория" to "ehf-women-euro",
            "Eisbären Berlin – HC Dynamo Pardubice. Hokej: Liga Mistrzów" to "hockey-champions",
            "Хоккей с мячом. Суперлига. Енисей – Ак Барс-Ракета" to "bandy-superleague",
            "Футзал. Кубок России. Сибиряк – Норильск" to "futsal-russia-cup"
        )
        for ((title, key) in examples) {
            val label = SportsGuideCompetitions.find(title, null, null)
            assertEquals(title, key, label?.key)
            assertNull(title, Leagues.byId(key))
            assertNull(title, SportsArtwork.guideLeague(title, null, null, emptyList()))
        }
        assertNull(SportsGuideCompetitions.find("Хоккей. УПЛ. Team A – Team B", null, null))
        assertNull(SportsGuideCompetitions.find("УПЛ. Team A – Team B", null, "Basketball"))
        assertNull(SportsGuideCompetitions.find("Первая лига", null, null))
        assertNull(SportsGuideCompetitions.find("TAURON Liga", null, null))
        assertEquals("Russian First League", SportsGuideCompetitions.find("Футбол. Первая лига России", null, null)?.en)
    }

    @Test fun newReportCompetitionsStaySeparateFromSeniorFootballAndOtherSports() {
        val cases = listOf(
            "FC Bayern Munich – SK Slavia Praha – UEFA Youth League 2026/2027" to "uefa-youth-league",
            "Al Hussein – Al Seeb – AFC Champions League Two 2026/2027" to "afc-champions-two",
            "Al Shorta – East Bengal – AFC Champions League 2" to "afc-champions-two",
            "Le Mans Sarthe Basket – Bertram Derthona Tortona. Koszykówka mężczyzn: EuroCup" to "basketball-eurocup",
            "Basketbols. ULEB Eirokauss. Siauliai – Frankfurt" to "basketball-eurocup",
            "Basquetebol: Barça – Força Lleida. Liga ACB" to "basketball-acb",
            "Basquetebol: Ovarense – Esgueira. Liga Portuguesa" to "basketball-portugal",
            "Волейбол. Клубный чемпионат мира. Женщины" to "volley-club-world-women",
            "Aluron CMC Warta Zawiercie – Guaguas Las Palmas. Siatkówka mężczyzn: Liga Mistrzów" to "volley-champions-men",
            "Волейбол. ЛЧ. Женщины. Team A – Team B" to "volley-champions-women",
            "Pallavolo: SuperLega Credem Banca 2026-2027" to "volley-italy-superlega",
            "Piłka ręczna kobiet: Mistrzostwa Europy 2026 – mecz: Polska – Ukraina" to "ehf-women-euro"
        )
        for ((title, key) in cases) {
            assertEquals(title, key, SportsGuideCompetitions.find(title, null, null)?.key)
            assertNull(title, Leagues.byId(key))
        }
        for ((title, _) in cases.take(3)) {
            assertNull(title, SportsArtwork.guideLeague(title, null, "Football", listOf("KHL TV")))
            assertNull(title, SportsArtwork.league(title, "Football"))
        }
        assertEquals("soccer/afc.champions", SportsArtwork.league("Al Hilal – Al Ain. AFC Champions League Elite", null))
        assertEquals("soccer/uefa.champions", SportsArtwork.league("Bayern – Slavia. UEFA Champions League", null))
        assertNull(SportsGuideCompetitions.find("EuroCup", null, null))
        assertNull(SportsGuideCompetitions.find("UEFA Youth League Highlights", null, null))
        assertNull(SportsGuideCompetitions.find("AFC Champions League Two", null, "Basketball"))
    }

    @Test fun reportBackedArtworkPairsResolveOnlyExactScopedProviderIdentities() {
        fun team(id: String, name: String, logo: String? = "https://example.test/team.png") =
            Side(id, name, name, emptyList(), "4", true, logo)
        val lyon = team("167", "Lyon", null)
        val lyonTv = team("matchtv:6386722c-cef6-556b-add5-03671ccdea92", "Лион")
        val lille = team("987", "Lillestrom")
        val lilleTv = team("matchtv:7f1ffb54-7579-511d-ac26-573f270c3c63", "Лиллестрем")
        val league = "soccer/uefa.europa"
        val title = "Olympique Lyon – Lillestrom SK. Piłka nożna: Liga Europy UEFA"
        val teams = listOf(lyon, lyonTv, lille, lilleTv)
        val found = SportsArtwork.diagnosticMatcher(league, teams)(title)
        assertEquals("MATCHED", found.reason)
        assertEquals("167", found.art?.first?.id)
        assertEquals("987", found.art?.second?.id)
        assertEquals(lyonTv.logoUrl, found.art?.first?.logoUrl)
        assertNull(found.art?.first?.score)
        assertFalse(found.art!!.first.winner)
        assertEquals(4, SportsArtworkIdentity.collapse("soccer/fra.w.1", teams).size)
        assertEquals(4, SportsArtworkIdentity.collapse("hockey/nhl", teams).size)
        assertEquals(3, SportsArtworkIdentity.collapse(league,
            listOf(lyon, lyonTv.copy(name = "Different club"), lille)).size)
        assertEquals(3, SportsArtworkIdentity.collapse(league,
            listOf(lyon, lyonTv.copy(id = "matchtv:other"), lille)).size)
        assertEquals("AMBIGUOUS", SportsArtwork.diagnosticMatcher(league,
            teams + lyon.copy(id = "999"))(title).reason)
        val atalanta = team("105", "Atalanta")
        val atalantaTv = team("matchtv:ef38b7ee-6c93-5d45-bcf8-f9bef9694c4c", "Аталанта")
        val ajax = team("777", "Ajax Amsterdam")
        assertEquals("105", SportsArtwork.guide("Ajax Amsterdam – Atalanta BC", conference,
            listOf(ajax, atalanta, atalantaTv))?.second?.id)
        assertEquals(2, SportsArtworkIdentity.collapse("soccer/ita.1", listOf(atalanta, atalantaTv, ajax)).size)
    }

    @Test fun ambiguousDynamoDoesNotReceiveTheWrongCrest() {
        val teams = listOf(
            Side("1", "Динамо Москва", "Динамо Москва", listOf("Динамо"), null, false, "https://example.test/m.png"),
            Side("2", "Динамо Минск", "Динамо Минск", listOf("Динамо"), null, false, "https://example.test/minsk.png"),
            Side("3", "СКА", "СКА", listOf("СКА"), null, false, "https://example.test/ska.png"))
        assertNull(SportsArtwork.guide("КХЛ. Динамо — СКА", Leagues.KHL, teams))
        assertEquals("2", SportsArtwork.guide("КХЛ. Динамо Минск — СКА", Leagues.KHL, teams)?.first?.id)
        assertNull(SportsArtwork.league("Футбол. Неизвестный чемпионат", null))
        assertEquals("soccer/ger.2", SportsArtwork.league("2. Bundesliga", null))
    }

    @Test fun championatMhlAbbreviationMatchesGuideButNotOtherDynamo() {
        val foxes = Side("championat:283464", "Стальные Лисы", "Стальные Лисы", emptyList(), null, false,
            "https://img.championat.com/s/60x60/team/logo/1535626775434301999.png")
        val moscow = Side("championat:283428", "МХК Динамо М", "МХК Динамо М", emptyList(), null, false,
            "https://img.championat.com/s/60x60/team/logo/1788437699501740803.png")
        val petersburg = Side("championat:283430", "МХК Динамо СПб", "МХК Динамо СПб", emptyList(), null, false,
            "https://img.championat.com/s/60x60/team/logo/15355405011543099097.png")
        val teams = listOf(foxes, moscow, petersburg)
        val title = "Чемпионат МХЛ. Стальные Лисы – МХК Динамо (Москва)"
        val league = SportsArtwork.guideLeague(title, null, "КХЛ", listOf("KHL Prime FHD", "KHL Prime HD"))
        assertEquals(Leagues.MHL, league)
        val art = SportsArtwork.guide(title, Leagues.MHL, teams)!!
        assertEquals(foxes.id, art.first.id)
        assertEquals(moscow.id, art.second.id)
        assertEquals(moscow.logoUrl, art.second.logoUrl)
        assertNull(art.second.score)
        assertNull(art.previousGameId)
        assertNull(SportsArtwork.guide(title, Leagues.MHL, listOf(foxes, petersburg)))
        assertNull(SportsArtwork.guide("МХЛ. Стальные Лисы — МХК Динамо", Leagues.MHL, teams))
        assertEquals(petersburg.id, SportsArtwork.guide("МХЛ. Стальные Лисы — МХК Динамо (Санкт-Петербург)", Leagues.MHL, teams)?.second?.id)
        // The earlier TV slot is not the future fixture. Artwork is independent of score linking.
        val future = app.tiviate.core.sports.Game("championat:hockey:1345886", Leagues.MHL,
            1796736600000L, null, false, app.tiviate.core.sports.GameState.PRE, null,
            "Стальные Лисы - МХК Динамо М", foxes, moscow, emptyList())
        assertNull(SportsArtwork.pastMatch(art, listOf(future), future.startMs - 12 * 3_600_000L).previousGameId)
    }

    @Test fun screenshotGuideFormatsResolveWithoutExtraNetworkOrScores() {
        fun team(id: String, name: String) = Side(id, name, name, emptyList(), null, false, "https://example.test/$id.png")
        fun expect(league: String, title: String, home: String, away: String) {
            assertEquals(title, league, SportsArtwork.guideLeague(title, null, null, emptyList()))
            val art = SportsArtwork.guide(title, league, listOf(team("a", home), team("b", away)))
            assertEquals(title, "a", art?.first?.id)
            assertEquals(title, "b", art?.second?.id)
            assertNull(art?.first?.score)
        }
        expect("basketball/nba", "› Баскетбол. НБА: Чикаго Буллз – Нью-Йорк Никс", "Chicago Bulls", "New York Knicks")
        expect("hockey/nhl", "Hokejs: NHL. Monreālas «Canadiens» – Floridas «Panthers»", "Montreal Canadiens", "Florida Panthers")
        expect("soccer/ger.1", "Футбол. Чемпионат Германии, РБ Лейпциг – Майнц", "RB Leipzig", "Mainz 05")
        expect("soccer/fra.1", "Страсбур – Лорьян. Футбол. Чемпионат Франции", "Strasbourg", "Lorient")
        expect("soccer/sco.1", "Live SPFL (Hibernian v Rangers 07.12), 210min.", "Hibernian", "Rangers")
        expect("soccer/sco.1", "› FC Hibernian – Glasgow Rangers. Scottish Premiership (17. Spieltag)", "Hibernian", "Rangers")
        expect("soccer/eng.1", "Everton – Fulham – English Premier League 2026/2027", "Everton", "Fulham")
        expect("soccer/esp.1", "Barcelona – Celta de Vigo – Spanish LaLiga 2026/2027", "Barcelona", "Celta Vigo")
        expect("soccer/esp.1", "La Liga: Barcelona-Celta Vigo Etapa 15", "Barcelona", "Celta Vigo")
        expect("soccer/esp.1", "Футбол. Испания. 14 тур. Реал Бетис – Райо Вальекано", "Real Betis", "Rayo Vallecano")
        expect("soccer/eng.1", "Футбол. АПЛ, 14 тур, Брентфорд – Манчестер Сити", "Brentford", "Manchester City")
        expect("soccer/uefa.europa", "Royale Union Saint-Gilloise – Lech Poznań. Piłka nożna: Liga Europy UEFA", "Union Saint-Gilloise", "Lech Poznan")
        expect("soccer/uefa.europa", "FC Salzburg – FC Ararat-Armenia. Piłka nożna: Liga Europy UEFA", "Red Bull Salzburg", "Ararat-Armenia")
        expect("soccer/fra.1", "Monaco – Angers – French Ligue 1 2026/2027", "Monaco", "Angers")
        expect("soccer/por.1", "Sporting Lissabon – Maritimo Funchal. Primeira Liga (13. Spieltag)", "Sporting CP", "Maritimo")
        expect("basketball/mens-college-basketball", "NCAA Men's Basketball: Georgia vs. Duke", "Georgia", "Duke")
        val teams = listOf(team("a", "Barcelona"), team("b", "Celta Vigo"), team("c", "Real Madrid"))
        assertNull(SportsArtwork.guide("Barcelona – Celta Vigo – Real Madrid", "soccer/esp.1", teams))
        assertNull(SportsArtwork.guide("Barcelona – Celta Vigo. La Liga Highlights", "soccer/esp.1", teams))
        assertNull(SportsArtwork.guide("Barcelona – Unknown", "soccer/esp.1", teams))
    }

    @Test fun whlEditorialReplayPrefixDoesNotHideTheTeamNames() {
        val title = "Хоккей. ЖХЛ. Яркий матч. Агидель – Сахалин (27.11.2026)"
        val teams = listOf(
            Side("a", "Агидель", "Агидель", emptyList(), null, false, "https://example.test/a.png"),
            Side("b", "Сахалин", "Сахалин", emptyList(), null, false, "https://example.test/b.png"))
        assertEquals(Leagues.WHL, SportsArtwork.guideLeague(title, null, null, listOf("Хоккей ТВ HD")))
        val art = SportsArtwork.guide(title, Leagues.WHL, teams)!!
        assertEquals("a", art.first.id)
        assertEquals("b", art.second.id)
        assertNull(art.first.score)
        val start = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.ROOT).parse("07.12.2026 23:00")!!.time
        assertTrue(SportsArtwork.datedReplay(title, start))
        assertFalse(SportsArtwork.datedReplay(title.replace("27.11.2026", "07.12.2026"), start))
        assertFalse(SportsArtwork.datedReplay("Hokej – Tipsport liga", start))
    }

    @Test fun footballCrestsCanBeReusedAcrossCompetitionsWithoutInventingFixtures() {
        fun team(id: String, name: String) = Side(id, name, name, emptyList(), "5", true, "https://example.test/$id.png")
        val dir = mapOf(
            "soccer/ger.1" to LeagueArtwork(listOf(team("fre", "SC Freiburg"), team("fra", "Eintracht Frankfurt"), team("bre", "Werder Bremen"))),
            "soccer/eng.1" to LeagueArtwork(listOf(team("vil", "Aston Villa"), team("pal", "Crystal Palace"), team("mun", "Manchester United"))),
            "soccer/eng.2" to LeagueArtwork(listOf(team("cov", "Coventry City"))),
            "soccer/tur.1" to LeagueArtwork(listOf(team("gal", "Galatasaray"))),
            "soccer/esp.1" to LeagueArtwork(listOf(team("ray", "Rayo Vallecano")))
        )
        val pool = SportsArtwork.reusableFootballTeams(dir)
        fun check(league: String, title: String, a: String, b: String) {
            assertEquals(title, league, SportsArtwork.guideLeague(title, null, null, emptyList()))
            val art = SportsArtwork.guide(title, league, pool[league].orEmpty())
            assertEquals(title, a, art?.first?.id)
            assertEquals(title, b, art?.second?.id)
            assertNull(art?.first?.score)
            assertNull(art?.previousGameId)
        }
        check("soccer/uefa.europa", "SC Freiburg – Aston Villa FC. Piłka nożna: Liga Europy UEFA, mecz finałowy", "fre", "vil")
        check("soccer/uefa.europa.conf", "Crystal Palace FC – Rayo Vallecano. Piłka nożna: Liga Konferencji UEFA, mecz finałowy", "pal", "ray")
        check("soccer/uefa.champions", "Галатасарай (Турция) – Астон Вилла (Англия). Футбол. Лига чемпионов", "gal", "vil")
        check("soccer/eng.1", "АПЛ: Манчестер Юнайтед – Ковентри", "mun", "cov")
        check("soccer/ger.1", "Бундеслига: Айнтрахт – Вердер", "fra", "bre")
        assertEquals("soccer/caf.champions", SportsArtwork.league("MAS de Fès – Al Hilal SC – CAF Champions League 2026/27 MD2", null))
        assertEquals("soccer/afc.champions", SportsArtwork.league("Al Sadd – Air Force – AFC Champions League Elite 2026/2027", null))
        assertNull(SportsArtwork.guide("Aston Villa – Unknown. Liga Europy UEFA", "soccer/uefa.europa", pool["soccer/uefa.europa"].orEmpty()))
        assertTrue(pool["soccer/esp.1"].orEmpty().none { it.id == "vil" })
        val conflict = dir + ("soccer/eng.2" to LeagueArtwork(listOf(team("other", "Aston Villa"))))
        assertTrue(SportsArtwork.reusableFootballTeams(conflict)["soccer/uefa.europa"].orEmpty().none { it.id == "vil" })
    }

    @Test fun reportExamplesResolveSpecificCompetitionsWithoutCrossSportGuessing() {
        assertEquals("soccer/aut.1", SportsArtwork.league("Fußball: Österreich, Admiral Bundesliga – TSV Egger Glas Hartberg – Grazer AK 1902, 15. Runde", null))
        assertEquals("soccer/ned.1", SportsArtwork.league("Футбол. Эредивизи. 14 тур. Фейеноорд – Аякс", null))
        assertEquals("soccer/sco.1", SportsArtwork.league("Футбол. Шотландская Премьер-Лига. 26 с-н/27. Данди – Селтик", null))
        assertEquals("soccer/eng.2", SportsArtwork.league("Футбол. Англия. Чемпионшип. Престон Норт Энд – Норвич Сити", null))
        assertEquals(Leagues.VTB, SportsArtwork.league("Баскетбол. Единая Лига. Автодор – Зенит", null))
        assertEquals("soccer/afc.champions", SportsArtwork.league("Футбол. АФК Лига Чемпионов Элита. Эстеглал – Нефтчи", null))
        assertNull(SportsArtwork.league("Eisbären Berlin – HC Dynamo Pardubice. Hokej: Liga Mistrzów", null))
        assertNull(SportsArtwork.league("Волейбол. Чемпионат Италии А1. Веро Воллей – Кьери", null))
        assertNull(SportsArtwork.league("2025 STIHL Timbersports: Men's Canadian Championship – Hot Saw", null))
        assertTrue(SportsArtwork.individualOrOtherSport("Formula 1: Abu Dhabi Grand Prix"))
        assertTrue(SportsArtwork.individualOrOtherSport("UFC Fight Night"))
        assertFalse(SportsArtwork.individualOrOtherSport("Футбол. Первая лига. КАМАЗ – Енисей"))
        val teams = listOf(
            Side("mia", "Miami Heat", "Heat", emptyList(), null, false, "https://example.test/m.png"),
            Side("ind", "Indiana Pacers", "Pacers", emptyList(), null, false, "https://example.test/i.png"))
        val art = SportsArtwork.guide("Live NBA Basketball (Miami @ Indiana 07.12), 90min.", "basketball/nba", teams)
        assertEquals("mia", art?.first?.id)
        assertEquals("ind", art?.second?.id)
    }

    @Test fun reportRoundTwoRecognizesExactAliasesAndStructuredMetadata() {
        fun team(id: String, name: String) = Side(id, name, name, emptyList(), null, false, "https://example.test/$id.png")
        fun check(league: String, title: String, a: String, b: String) {
            assertEquals(title, league, SportsArtwork.league(title, null))
            val art = SportsArtwork.guide(title, league, listOf(team("a", a), team("b", b)))
            assertEquals(title, "a", art?.first?.id)
            assertEquals(title, "b", art?.second?.id)
            assertNull(art?.first?.score)
        }
        check("soccer/uefa.champions", "ЛЧ: Реал – ПСВ", "Real Madrid", "PSV Eindhoven")
        check("soccer/esp.1", "Ла лига: Атлетик Бильбао – Реал Мадрид", "Athletic Club", "Real Madrid")
        check("soccer/tur.1", "Beşiktaş A.Ş. – Samsunspor A.Ş. – Turkish Super League 2027", "Beşiktaş", "Samsunspor")
        check("soccer/afc.champions", "Al-Hilal (KSA) – Al-Ain FC (UAE). AFC Champions League Elite (6. Spieltag)", "Al-Hilal", "Al-Ain")
        check(Leagues.VTB, "Баскетбол. Единая Лига. Автодор (Саратов) – Зенит (Санкт-Петербург)", "Автодор", "Зенит")
        check("soccer/aut.1", "Fußball: Österreich, Admiral Bundesliga – SK Puntigamer Sturm Graz – FK Austria Wien, 15. Runde", "Sturm Graz", "Austria Vienna")
        assertEquals("soccer/fifa.world.u17", SportsArtwork.league("2026 FIFA Men's U17 World Cup: Quarterfinal – Spain vs. Argentina", null))
        assertNull(SportsArtwork.league("Хоккей. ЛЧ: Команда А – Команда Б", null))
    }

    @Test fun reportThirdRoundUsesExplicitMultilingualNamesAndKeepsGenericListings() {
        fun team(id: String, name: String) = Side(id, name, name, emptyList(), null, false, "https://example.test/$id.png")
        fun check(league: String, title: String, a: String, b: String) {
            assertEquals(title, league, SportsArtwork.league(title, null))
            val art = SportsArtwork.guide(title, league, listOf(team("a", a), team("b", b)))
            assertEquals(title, "a", art?.first?.id)
            assertEquals(title, "b", art?.second?.id)
            assertNull(art?.first?.score)
        }
        check("soccer/eng.1", "Футбол. Чемпіонат Англії. Прем'єр-ліга. Челсі - Ліверпуль.", "Chelsea", "Liverpool")
        check("soccer/eng.1", "Live Premier League (Arsenal v Bournemouth 13.12), 180min.", "Arsenal", "Bournemouth")
        check("basketball/nbl", "Баскетбол. Австралия. Сидней Кингз – Перт Уайлдкэтс", "Sydney Kings", "Perth Wildcats")
        check("soccer/aut.1", "Fußball: Österreich, Admiral Bundesliga – TSV Egger Glas Hartberg – Grazer AK 1902, 15. Runde", "Hartberg", "Grazer AK")
        assertTrue(SportsArtwork.genericListing("NFL Football ┊ 419"))
        assertTrue(SportsArtwork.genericListing("⋗ NBA Basketball"))
        assertFalse(SportsArtwork.genericListing("NFL Football: Bills vs Packers"))
        assertFalse(app.tiviate.core.match.SportsDetector.isNonMatchProgramme("NFL Football ┊ 419"))
        assertNull(SportsArtwork.league("Fußball Live - Frauen-Bundesliga", null))
        assertEquals("soccer/ger.2", SportsArtwork.league("Бундеслига 2: Санкт-Паули – Хайденхайм", null))
    }

    @Test fun reportFourthRoundKeepsContinentalCompetitionsDistinct() {
        val title = "⋗ Футбол. Лига чемпионов AFC – Элита. Пахтакор (Узбекистан) – Трактор (Иран)"
        val league = "soccer/afc.champions"
        assertEquals(league, SportsArtwork.league(title, null))
        assertEquals(league, SportsArtwork.league("Футбол. Лига чемпионов АФК. Аль Васл (ОАЭ) – Аль Шамаль (Катар)", null))
        assertEquals("soccer/caf.champions", SportsArtwork.league("Футбол. Лига чемпионов CAF. MC Alger – Zamalek", null))
        assertEquals("soccer/uefa.champions", SportsArtwork.league("Футбол. Лига чемпионов. Реал – ПСВ", null))
        fun team(id: String, name: String) = Side(id, name, name, emptyList(), null, false, "https://example.test/$id.png")
        val art = SportsArtwork.guide(title, league, listOf(team("a", "Pakhtakor Tashkent"), team("b", "Tractor FC")))
        assertEquals("a", art?.first?.id)
        assertEquals("b", art?.second?.id)
        val other = SportsArtwork.guide("Футбол. АФК Лига Чемпионов Элита. Аль Васл (ОАЭ) – Аль Шамаль (КСА)",
            league, listOf(team("a", "Al Wasl"), team("b", "Al Shamal")))
        assertEquals("a", other?.first?.id)
        assertEquals("b", other?.second?.id)
        assertTrue(SportsArtwork.genericListing("⋗ UEFA Champions League 2026 ┊ 102"))
        assertTrue(SportsArtwork.genericListing("NFL Live"))
        assertFalse(SportsArtwork.genericListing("Champions League: Real Madrid – PSV"))
        assertFalse(app.tiviate.core.match.SportsDetector.isNonMatchProgramme("UEFA Champions League Classics"))
        assertTrue(app.tiviate.core.match.SportsDetector.isNonMatchProgramme("Микрофон на судьях МХЛ"))
    }

    @Test fun vhlDatedRepeatsUseCrestsWithoutMatchingBandy() {
        fun team(id: String, name: String) = Side(id, name, name, emptyList(), null, false, "https://example.test/$id.png")
        val games = listOf(
            Triple("Хоккей. ВХЛ. Буран – СКА-ВМФ (28.11.2026)", "Буран", "СКА-ВМФ"),
            Triple("Хоккей. ВХЛ. Южный Урал – Магнитка (06.12.2026)", "Южный Урал", "Магнитка"),
            Triple("Хоккей. ВХЛ. АКМ – Омские крылья (07.12.2026)", "АКМ", "Омские Крылья"))
        for ((title, home, away) in games) {
            assertEquals(title, Leagues.VHL, SportsArtwork.guideLeague(title, null, null, listOf("Хоккей ТВ HD")))
            val art = SportsArtwork.guide(title, Leagues.VHL, listOf(team("a", home), team("b", away)))
            assertEquals(title, "a", art?.first?.id)
            assertEquals(title, "b", art?.second?.id)
            assertNull(art?.first?.score)
        }
        val bandy = "Хоккей с мячом. Суперлига. СКА-Нефтяник – Водник. I этап (28.11.2026)"
        assertNull(SportsArtwork.guideLeague(bandy, null, "Хоккей", listOf("KHL FHD")))
        assertNull(SportsArtwork.guide(bandy, Leagues.KHL, listOf(team("a", "СКА"), team("b", "Водник"))))
    }

    @Test fun historicalClubsEnrichGuideWithoutLeakingScores() {
        val a = Side("a", "Барыс", "Барыс", listOf("Барыс"), "2", false, "https://example.test/a.png")
        val b = Side("b", "Спартак", "Спартак", listOf("Спартак"), "5", true, "https://example.test/b.png")
        val now = 1_795_964_400_000L
        val g = app.tiviate.core.sports.Game("old", Leagues.KHL, now - 24 * 3_600_000L, null, false,
            app.tiviate.core.sports.GameState.POST, "Final", "Барыс - Спартак", a, b, emptyList())
        val teams = SportsArtwork.combinedTeams(emptyList(), listOf(g))
        val art = SportsArtwork.guide("Барыс — Спартак", Leagues.KHL, teams)!!
        assertEquals("old", SportsArtwork.pastMatch(art, listOf(g), now).previousGameId)
        assertNull(SportsArtwork.pastMatch(art, listOf(g, g.copy(id = "another")), now).previousGameId)
        assertNull(art.first.score)
        assertFalse(art.second.winner)
        assertEquals(Leagues.KHL, SportsArtwork.guideLeague("Барыс — Спартак", null, null, listOf("KHL FHD")))
        assertTrue(SportsArtwork.replay("Матч", "Повтор"))
        assertFalse(SportsArtwork.replay("Матч", null))
    }

    @Test fun nhlHeadingWithTwoSeparatorsCanMatchTwoUnambiguousClubs() {
        val teams = listOf(
            Side("col", "Colorado Avalanche", "Avalanche", listOf("Colorado Avalanche"), null, false, "https://example.test/col.png"),
            Side("nyi", "New York Islanders", "Islanders", listOf("New York Islanders"), null, false, "https://example.test/nyi.png"))
        val league = "hockey/nhl"
        val title = "Eishockey: NHL – Colorado Avalanche @ New York Islanders"
        assertEquals(league, SportsArtwork.guideLeague(title, null, null, listOf("Sky Sport Austria")))
        val matched = SportsArtwork.guide(title, league, teams)
        assertEquals("col", matched?.first?.id)
        assertEquals("nyi", matched?.second?.id)
        assertNull(SportsArtwork.guide("Colorado Avalanche – New York Islanders @ Colorado Avalanche", league, teams))
    }

    @Test fun directoryCanLimitColdStartToOneRequest() = runBlocking {
        val original = SportsEndpoints.espn
        val server = MockWebServer()
        server.start()
        try {
            SportsEndpoints.espn = server.url("/espn").toString().trimEnd('/')
            server.enqueue(MockResponse().setBody(directoryJson))
            server.enqueue(MockResponse().setBody(directoryJson))
            val http = OkHttpClient()
            val directory = SportsArtworkDirectory(http, KhlScores(http), clock = { 1_795_964_400_000L })
            val ids = listOf(conference, "hockey/nhl")
            val first = directory.load(ids, maxRequests = 1)
            assertEquals(setOf(conference), first.keys)
            assertEquals(1, server.requestCount)
            assertEquals(ids.toSet(), directory.load(ids, maxRequests = 1).keys)
            assertEquals(2, server.requestCount)
        } finally {
            SportsEndpoints.espn = original
            server.shutdown()
        }
    }

    @Test fun prefersDarkArtworkWhenSupplied() {
        val json = directoryJson.replace("""{"href":"https://example.test/fio.png"}""",
            """{"href":"https://example.test/fio.png"},{"href":"https://example.test/dark.png","rel":["full","dark"]}""")
        assertEquals("https://example.test/dark.png", SportsArtwork.espnDirectory(json).teams.first().logoUrl)
    }

    @Test fun directoryIsCachedAndRequestsOnlyLeagueNotGuideTitle() = runBlocking {
        val original = SportsEndpoints.espn
        val server = MockWebServer()
        server.start()
        try {
            SportsEndpoints.espn = server.url("/espn").toString().trimEnd('/')
            server.enqueue(MockResponse().setBody(directoryJson))
            val http = OkHttpClient()
            val directory = SportsArtworkDirectory(http, KhlScores(http), clock = { 1_795_964_400_000L })
            assertEquals(2, directory.load(listOf(conference))[conference]?.teams?.size)
            assertEquals(2, directory.load(listOf(conference))[conference]?.teams?.size)
            assertEquals(1, server.requestCount)
            val url = server.takeRequest().requestUrl!!
            assertEquals("/espn/$conference/teams", url.encodedPath)
            assertEquals(setOf("limit"), url.queryParameterNames)
        } finally {
            SportsEndpoints.espn = original
            server.shutdown()
        }
    }
}
