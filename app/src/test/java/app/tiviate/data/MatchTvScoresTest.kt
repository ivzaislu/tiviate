package app.tiviate.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MatchTvScoresTest {
    @Test fun parsesRussianTeamsIconsAndStatesWithoutBettingOrVideoLinks() {
        val date = "20261206"
        val body = body(date, listOf(event("HOCKEY", "khl", "Барыс", "Спартак", "END"),
            event("HOCKEY", "vhl", "Дизель", "СКА-ВМФ", "BREAK"),
            event("SOCCER", "rpl", "Зенит", "Балтика", "FUTURE"),
            event("HOCKEY", "mhl", "МХК А", "МХК Б", "POSTPONED")))
        val result = MatchTvJson.parse(body, date)
        assertEquals(3, result.games.size)
        val khl = result.games.first { it.league == Leagues.KHL }
        assertEquals("2", khl.home?.score)
        assertEquals("5", khl.away?.score)
        assertEquals("Барыс", khl.home?.name)
        assertEquals(GameState.POST, khl.state)
        assertTrue(khl.home!!.logoUrl!!.endsWith(".svg"))
        assertTrue(khl.networks.isEmpty())
        assertEquals(GameState.LIVE, result.games.first { it.league == Leagues.VHL }.state)
        assertNull(result.games.first { it.league == Leagues.RPL }.home?.score)
        assertTrue(result.logos.containsKey(Leagues.KHL))
    }
    @Test fun rejectsWrongDateAndUnknownTournament() {
        assertTrue(runCatching { MatchTvJson.parse(body("20261206", listOf(event("HOCKEY", "khl", "Барыс", "Спартак"))), "20261207") }.isFailure)
        assertNull(MatchTvJson.league("HOCKEY", "Хоккей с мячом. 2026-27"))
        assertEquals(Leagues.MHL, MatchTvJson.league("HOCKEY", "OLIMPBET Чемпионат МХЛ. 2026-27. Декабрь"))
        assertEquals("soccer/ger.2", MatchTvJson.league("SOCCER", "Вторая Бундеслига 2026-27. Тур 14"))
    }
    @Test fun whlClubsSurviveDailyCacheExpiry() = kotlinx.coroutines.runBlocking {
        val endpoint = SportsEndpoints.matchTv
        val server = okhttp3.mockwebserver.MockWebServer()
        val folder = java.nio.file.Files.createTempDirectory("matchclubs").toFile()
        server.start()
        try {
            SportsEndpoints.matchTv = server.url("/").toString().trimEnd('/')
            var now = 1796673600000L
            val disk = SportsPublicCache(folder) { now }
            val scores = MatchTvScores(okhttp3.OkHttpClient(), { now }, disk)
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody(body("20261207",
                listOf(event("HOCKEY", "whl", "Агидель", "Сахалин")))))
            scores.refresh(listOf("20261207"), maxRequests = 1, open = true)
            assertEquals(2, scores.artwork(listOf(Leagues.WHL))[Leagues.WHL]?.teams?.size)
            now += 8 * 86_400_000L
            val restored = MatchTvScores(okhttp3.OkHttpClient(), { now }, disk)
            val clubs = restored.artwork(listOf(Leagues.WHL))[Leagues.WHL]!!
            assertEquals(setOf("Агидель", "Сахалин"), clubs.teams.map { it.name }.toSet())
            assertTrue(clubs.teams.all { it.score == null && !it.winner })
            assertEquals(1, server.requestCount)
        } finally {
            SportsEndpoints.matchTv = endpoint
            server.shutdown()
            folder.deleteRecursively()
        }
    }

    @Test fun mergesOnlyUniqueClubAliasesAndRetainsProviderId() {
        val a = Side("1941", "Spartak Moscow", "Spartak", listOf("Spartak Moscow"), null, false)
        val b = Side("matchtv:sp", "Спартак", "Спартак", listOf("Спартак"), null, false, "https://s-cdn.sportbox.ru/sp.svg")
        val merged = SportsArtwork.mergeTeams(Leagues.RPL, listOf(a), listOf(b)).single()
        assertEquals(a.id, merged.id)
        assertTrue("Спартак" in merged.names)
        assertEquals(b.logoUrl, merged.logoUrl)
        assertTrue(SportsScores.followsSide(FollowedTeam(Leagues.RPL, "1941", "Spartak Moscow"), Leagues.RPL, b))
        assertFalse(SportsScores.followsSide(FollowedTeam(Leagues.RPL, "1941", "Spartak Moscow"), Leagues.KHL, b))
    }

    companion object {
        fun event(sport: String, key: String, home: String, away: String, state: String = "END"): JSONObject {
            fun side(id: String, name: String, score: String) = JSONObject().put("id", id).put("name", name)
                .put("icon", "https://s-cdn.sportbox.ru/$id.svg").put("score", JSONObject().put("total", score))
                .put("isWinner", score == "5")
            return JSONObject().put("sport", sport).put("id", key).put("type", "TEAM_VS_TEAM")
                .put("eventState", state).put("isTimeKnown", true).put("homeParticipant", side("$key-home", home, "2"))
                .put("guestParticipant", side("$key-away", away, "5")).put("broadcastLink", "https://example.test/video")
        }
        fun body(date: String, events: List<JSONObject>): String {
            val groups = events.groupBy { it.getString("sport") }.map { (sport, rows) ->
                JSONObject().put("id", sport).put("championships", JSONArray(rows.map { row ->
                    val name = when (row.getString("id")) {
                        "khl" -> "Фонбет Чемпионат КХЛ. 2026-27. Декабрь"
                        "vhl" -> "ВХЛ. 2026-27. Декабрь"
                        "whl" -> "ЖХЛ. 2026-27. Декабрь"
                        "mhl" -> "OLIMPBET Чемпионат МХЛ. 2026-27. Декабрь"
                        else -> "Мир РПЛ 2026-27"
                    }
                    val iso = "${date.substring(0,4)}-${date.substring(4,6)}-${date.substring(6,8)}T18:00:00+03:00"
                    JSONObject().put("name", name).put("icon", "https://s-cdn.sportbox.ru/league.svg")
                        .put("events", JSONArray(listOf(row.put("startTime", iso))))
                }))
            }
            return JSONObject().put("rubrics", JSONArray(groups.ifEmpty { listOf(JSONObject().put("id", "SOCCER").put("championships", JSONArray())) })).toString()
        }
    }
}
