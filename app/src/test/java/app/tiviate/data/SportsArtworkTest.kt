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

    @Test fun directoryIsCachedAndRequestsOnlyLeagueNotGuideTitle() = runBlocking {
        val original = SportsEndpoints.espn
        val server = MockWebServer()
        server.start()
        try {
            SportsEndpoints.espn = server.url("/espn").toString().trimEnd('/')
            server.enqueue(MockResponse().setBody(directoryJson))
            val http = OkHttpClient()
            val directory = SportsArtworkDirectory(http, KhlScores(http)) { 1_795_964_400_000L }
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
