package app.tiviate.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KhlScoresTest {
    private val server = MockWebServer()
    private val original = SportsEndpoints.khl
    private val now = 1_795_964_400_000L

    @Before fun setUp() {
        server.start()
        SportsEndpoints.khl = server.url("/khl").toString().trimEnd('/')
    }

    @After fun tearDown() {
        SportsEndpoints.khl = original
        server.shutdown()
    }

    private fun event(state: String = "in_progress", score: String = "2:1", start: Long = now) =
        JSONObject("""{"id":42,"khl_id":123,"type_id":24,"stage_id":370,"start_at":$start,"game_state_key":"$state",
            "team_a":{"id":1,"khl_id":100,"name":"СКА","location":"Санкт-Петербург","image":"https://example.test/ska.png"},
            "team_b":{"id":2,"khl_id":200,"name":"ЦСКА","location":"Москва"},"score":"$score"}""")

    @Test fun tlsDiagnosticsDistinguishTrustAndExpiryWithoutLeakingMessages() {
        fun handshake(cause: Throwable) = javax.net.ssl.SSLHandshakeException("https://private.example/secret").apply {
            initCause(cause)
        }
        val trust = SportsDiagnostics.tlsDetails(handshake(java.security.cert.CertPathValidatorException(
            "Trust anchor for certification path not found. token=secret")))
        assertTrue(trust.contains("tls=no-trust-anchor"))
        assertTrue(trust.contains("CertPathValidatorException"))
        assertFalse(trust.contains("secret"))
        assertFalse(trust.contains("private.example"))
        val expired = SportsDiagnostics.tlsDetails(handshake(java.security.cert.CertificateExpiredException("private")))
        assertTrue(expired.contains("tls=certificate-expired"))
        assertFalse(expired.contains("private"))
        assertTrue(SportsDiagnostics.tlsDetails(javax.net.ssl.SSLHandshakeException("unknown")).contains("tls=handshake-or-other-tls"))
        assertEquals("", SportsDiagnostics.tlsDetails(java.io.IOException("private")))
    }

    @Test fun stageAndBoundedDayAreRequestedOnceAndScoresAreRead() {
        server.enqueue(MockResponse().setBody("""{"current_stage_id":370}"""))
        server.enqueue(MockResponse().setBody("""[{"event":${event()}}]"""))
        server.enqueue(MockResponse().setBody("""[{"event":${event("finished","3:2")}}]"""))
        val client = KhlScores(OkHttpClient())
        val first = client.fetch("20261129", now).single()
        assertEquals(Leagues.KHL, first.league)
        assertEquals("khl:123", first.id)
        assertEquals(GameState.LIVE, first.state)
        assertEquals("2", first.home!!.score)
        assertEquals("https://example.test/ska.png", first.home?.logoUrl)
        assertEquals("1", first.away!!.score)
        val second = client.fetch("20261129", now + 60_000).single()
        assertEquals(first.id, second.id)
        assertEquals(GameState.POST, second.state)
        assertTrue(second.home!!.winner)
        assertEquals(3, server.requestCount)
        assertEquals("/khl/data.json", server.takeRequest().requestUrl!!.encodedPath)
        val request = server.takeRequest().requestUrl!!
        assertEquals("370", request.queryParameter("stage_id"))
        assertEquals("1", request.queryParameter("page"))
        assertNotNull(request.queryParameter("q[start_at_gt_time_from_unixtime]"))
        assertNotNull(request.queryParameter("q[start_at_lt_time_from_unixtime]"))
    }

    @Test fun teamDirectoryUsesCurrentStageAndReturnsCrestsWithoutFetchingMatches() {
        server.enqueue(MockResponse().setBody("""{"current_stage_id":370}"""))
        server.enqueue(MockResponse().setBody("""[{"team":{"id":1,"khl_id":100,"name":"Салават Юлаев","image":"//example.test/salavat.png"}},
            {"team":{"id":2,"khl_id":200,"name":"Северсталь","image":"https://example.test/severstal.png"}}]"""))
        val teams = KhlScores(OkHttpClient()).teams(now)
        assertEquals(2, teams.size)
        assertEquals("khl:club:100", teams.first().id)
        assertEquals("https://example.test/salavat.png", teams.first().logoUrl)
        val match = SportsArtwork.guide("КХЛ. Салават Юлаев — Северсталь", Leagues.KHL, teams)!!
        assertEquals("Северсталь", match.second.name)
        assertNull(match.first.score)
        server.takeRequest()
        val request = server.takeRequest().requestUrl!!
        assertEquals("/khl/teams_v2.json", request.encodedPath)
        assertEquals("370", request.queryParameter("stage_id"))
        assertEquals(2, server.requestCount)
    }

    @Test fun scheduledGamesDoNotInventScoresAndUnknownStatesFail() {
        val pre = KhlScores.parseGame(event("not_yet_started","0:0"), now)
        assertEquals(GameState.PRE, pre.state)
        assertNull(pre.home!!.score)
        assertNull(pre.away!!.score)
        assertTrue(runCatching { KhlScores.parseGame(event("unknown"), now) }.isFailure)
    }

    @Test fun ignoredDateFilterIsNotAValidEmptyDay() {
        server.enqueue(MockResponse().setBody("""{"current_stage_id":370}"""))
        server.enqueue(MockResponse().setBody("""[{"event":${event(start = now - 7 * 86_400_000L)}}]"""))
        assertTrue(runCatching { KhlScores(OkHttpClient()).fetch("20261129", now) }.isFailure)
    }
}
