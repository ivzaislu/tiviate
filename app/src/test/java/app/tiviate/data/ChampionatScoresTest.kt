package app.tiviate.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

@RunWith(AndroidJUnit4::class)
class ChampionatScoresTest {
    private val day = "20261207"
    // Reduced from the captured daily endpoint, with unrelated fields omitted.
    private val body = """{"nav":{"prev":{"date":"2026-12-06"},"next":{"date":"2026-12-08"}},"matches":{"football":{"label":"football","tournaments":{"football-7144":{"id":7144,"name":"Испания — Ла Лига. 15-й тур","name_tournament":"Испания — Ла Лига","img":"https://img.championat.com/s/40x40/tournir/1784644283342181452.png","matches":[{"id":1322876,"type":"stat","date":"2026-12-07","time":"23:00","pub_date":1796673600,"flags":{"live":1,"is_played":0},"status":{"label":"half","name":"Перерыв"},"teams":[{"id":280944,"name":"Севилья","icon":"https://img.championat.com/s/60x60/team/logo/14679059422838130.png"},{"id":280970,"name":"Малага","icon":"https://img.championat.com/i/nopic/shield.png"}],"score":{"totalHome":2,"totalAway":1},"coeffs":{"ignored":"value"}}]}}}}}"""

    @Test fun dailyCalendarUsesIdsAndRealScoresWithoutPlaceholderImages() {
        val data = ChampionatJson.parse(body, day)
        val game = data.games.single()
        assertEquals("championat:football:1322876", game.id)
        assertEquals("soccer/esp.1", game.league)
        assertEquals(1796673600000L, game.startMs)
        assertEquals(GameState.LIVE, game.state)
        assertEquals("2", game.home?.score)
        assertEquals("championat:280944", game.home?.id)
        assertNull(game.away?.logoUrl)
        assertTrue(game.networks.isEmpty())
        assertNotNull(data.logos[game.league])
    }

    @Test fun wrongDayAndUnknownCompetitionAreNotAccepted() {
        assertTrue(runCatching { ChampionatJson.parse(body, "20261208") }.isFailure)
        assertTrue(ChampionatJson.parse(body.replace("Испания — Ла Лига", "Неизвестный турнир"), day).games.isEmpty())
        assertTrue(ChampionatJson.parse(body.replace("1796673600", "1796587200"), day).games.isEmpty())
        assertEquals(Leagues.VHL, ChampionatJson.league("hockey", "Olimpbet Чемпионат России ВХЛ"))
        assertTrue(SportsScores.providerLeagueEnabled(AppSettings(sportsChampionat = true), Leagues.VHL))
        assertFalse(SportsScores.providerLeagueEnabled(AppSettings(), Leagues.VHL))
    }

    @Test fun futureDoesNotShowScore() {
        val future = ChampionatJson.parse(body.replace("\"live\":1", "\"live\":0").replace("\"half\"", "\"dns\""), day).games.single()
        assertEquals(GameState.PRE, future.state)
        assertNull(future.home?.score)
        assertNull(future.away?.score)
    }

    @Test fun moscowMidnightKeepsYesterdayLiveAndUsesBothDays() = runBlocking {
        val original = SportsEndpoints.championat
        val server = MockWebServer()
        server.start()
        try {
            SportsEndpoints.championat = server.url("/").toString().trimEnd('/')
            // 22:30 CET on Dec 7, 00:30 Moscow on Dec 8.
            var now = 1796673600000L + 90 * 60_000L
            val scores = ChampionatScores(OkHttpClient(), { now })
            server.enqueue(MockResponse().setBody(body))
            server.enqueue(MockResponse().setBody("""{"nav":{"prev":{"date":"2026-12-07"},"next":{"date":"2026-12-09"}},"matches":{}}"""))
            server.enqueue(MockResponse().setBody(body))
            assertTrue(scores.refresh(listOf(day), true, day))
            assertEquals("/2026-12-07", server.takeRequest().path)
            assertNull(scores.games("soccer/esp.1", day, true))
            val local = java.util.TimeZone.getTimeZone("Europe/Berlin")
            val from = SportsCalendar.start(now, 0, local)
            val to = SportsCalendar.start(now, 1, local)
            assertEquals(GameState.LIVE, scores.cachedWindow(from, to, true, true).single().state)
            assertEquals(1, server.requestCount)
            now += 5_000L
            assertTrue(scores.refresh(listOf(day), true, day))
            assertEquals("/2026-12-08", server.takeRequest().path)
            assertEquals(GameState.LIVE, scores.games("soccer/esp.1", day, true)?.single()?.state)
            now += 60_000L
            assertTrue(scores.refresh(listOf(day), true, day))
            assertEquals("/2026-12-07", server.takeRequest().path)
            assertEquals(GameState.LIVE, scores.games("soccer/esp.1", day, true)?.single()?.state)
        } finally {
            SportsEndpoints.championat = original
            server.shutdown()
        }
    }

    @Test fun learnedClubDirectorySurvivesExpiryOfDailyGamesAndRestart() = runBlocking {
        val original = SportsEndpoints.championat
        val server = MockWebServer()
        val folder = java.nio.file.Files.createTempDirectory("champclubs").toFile()
        server.start()
        try {
            SportsEndpoints.championat = server.url("/").toString().trimEnd('/')
            var now = 1796673600000L
            val disk = SportsPublicCache(folder) { now }
            val first = ChampionatScores(OkHttpClient(), { now }, disk)
            server.enqueue(MockResponse().setBody(body))
            assertTrue(first.refresh(listOf(day), true, day))
            assertEquals(2, first.artwork(listOf("soccer/esp.1"))["soccer/esp.1"]?.teams?.size)
            now += 8 * 86_400_000L
            val restarted = ChampionatScores(OkHttpClient(), { now }, disk)
            val art = restarted.artwork(listOf("soccer/esp.1"))["soccer/esp.1"]!!
            assertEquals(2, art.teams.size)
            assertTrue(art.teams.all { it.score == null && !it.winner })
            assertEquals(1, server.requestCount)
        } finally {
            SportsEndpoints.championat = original
            server.shutdown()
            folder.deleteRecursively()
        }
    }

    @Test fun rateLimitPausesAllDates() = runBlocking {
        val original = SportsEndpoints.championat
        val server = MockWebServer()
        server.start()
        try {
            SportsEndpoints.championat = server.url("/").toString().trimEnd('/')
            var now = 1796673600000L
            val scores = ChampionatScores(OkHttpClient(), { now })
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "7200"))
            assertTrue(scores.refresh(listOf(day), true))
            now += 60_000L
            assertFalse(scores.refresh(listOf("20261208"), true))
            assertEquals(1, server.requestCount)
        } finally {
            SportsEndpoints.championat = original
            server.shutdown()
        }
    }
}
