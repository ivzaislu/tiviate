package app.tiviate.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.core.sports.GameState
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NhlScoresTest {
    private val date = "20261207"
    private val body = """{"currentDate":"2026-12-07","games":[{"id":2026020400,"gameDate":"2026-12-07","startTimeUTC":"2026-12-08T00:00:00Z","gameState":"LIVE","gameScheduleState":"OK","periodDescriptor":{"number":2,"periodType":"REG"},"clock":{"timeRemaining":"08:42","inIntermission":false},"homeTeam":{"id":2,"placeName":{"default":"New York"},"commonName":{"default":"Islanders"},"abbrev":"NYI","score":1,"logo":"https://example.test/nyi.svg"},"awayTeam":{"id":21,"placeName":{"default":"Colorado"},"commonName":{"default":"Avalanche"},"abbrev":"COL","score":2,"logo":"https://example.test/col.svg"}}]}"""

    @Test fun liveGameUsesSourceIdsUtcAndClock() {
        val game = NhlJson.games(body, date).single()
        assertEquals("nhl:2026020400", game.id)
        assertEquals(GameState.LIVE, game.state)
        assertEquals("P2 08:42", game.status)
        assertEquals("2", game.away?.score)
        assertEquals("Colorado Avalanche", game.away?.name)
        assertEquals("nhl:COL", game.away?.id)
        assertEquals("https://example.test/col.svg", game.away?.logoUrl)
        assertEquals(date, SportsCalendar.date(game.startMs, java.util.TimeZone.getTimeZone("America/New_York")))
    }
    @Test fun validEmptyDayIsDifferentFromMissingOrWrongDay() {
        assertTrue(NhlJson.games("""{"currentDate":"2026-12-07","games":[]}""", date).isEmpty())
        assertTrue(runCatching { NhlJson.games("""{"currentDate":"2026-12-07"}""", date) }.isFailure)
        assertTrue(runCatching { NhlJson.games(body, "20261208") }.isFailure)
    }
    @Test fun futureDoesNotExposeScoresAndPostponedIsNotPlayable() {
        val future = NhlJson.games(body.replace("LIVE", "FUT"), date).single()
        assertEquals(GameState.PRE, future.state)
        assertNull(future.home?.score)
        val postponed = NhlJson.games(body.replace("OK", "PPD"), date).single()
        assertFalse(postponed.timeValid)
    }
    @Test fun standingsAndGameShareClubIdentity() {
        val first = org.json.JSONObject().put("teamAbbrev", org.json.JSONObject().put("default", "COL"))
            .put("teamName", org.json.JSONObject().put("default", "Colorado Avalanche"))
            .put("teamCommonName", org.json.JSONObject().put("default", "Avalanche"))
            .put("teamLogo", "https://example.test/col.svg")
        val rows = org.json.JSONArray().put(first)
        for (i in 0 until 19) rows.put(org.json.JSONObject()
            .put("teamAbbrev", org.json.JSONObject().put("default", "A" + ('A' + i)))
            .put("teamName", org.json.JSONObject().put("default", "Test club $i")))
        val directory = NhlJson.directory(org.json.JSONObject().put("standings", rows).toString())
        assertEquals(NhlJson.games(body, date).single().away?.id, directory.teams.first().id)
        assertTrue(SportsScores.followsSide(FollowedTeam(NhlJson.LEAGUE, "espn-id", "Colorado Avalanche"),
            NhlJson.LEAGUE, directory.teams.first()))
    }

    @Test fun boundedRequestsAndFailuresPermitFallback() = runBlocking {
        val original = SportsEndpoints.nhl
        val server = MockWebServer()
        server.start()
        try {
            SportsEndpoints.nhl = server.url("/").toString().trimEnd('/')
            server.enqueue(MockResponse().setBody(body))
            server.enqueue(MockResponse().setResponseCode(503))
            val now = 1_796_691_600_000L
            val provider = NhlScores(OkHttpClient(), { now })
            assertTrue(provider.days(listOf(date), true, true).isEmpty())
            assertEquals(0, server.requestCount)
            val first = provider.days(listOf(date, "20261208"), false, true, maxRequests = 1)
            assertEquals(setOf(date), first.keys)
            assertEquals("/score/2026-12-07", server.takeRequest().path)
            assertEquals(setOf(date), provider.days(listOf(date, "20261208"), false, true).keys)
            assertEquals(2, server.requestCount)
            assertEquals(setOf(date), provider.days(listOf(date, "20261208"), false, true).keys)
            assertEquals(2, server.requestCount)
        } finally {
            SportsEndpoints.nhl = original
            server.shutdown()
        }
    }
}
