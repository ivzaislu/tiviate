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
