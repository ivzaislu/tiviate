package app.tiviate.core.sports

import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class EspnAggregateTest {
    private val now = 1_795_964_400_000L
    private fun event(id: String, slug: String?, uid: String = "s:600~l:700~e:$id"): String {
        val link = slug?.let { ""","links":[{"href":"https://www.espn.com/soccer/team-stats/_/gameId/$id/league/$it"}]""" }.orEmpty()
        return """{"id":"$id","uid":"$uid","date":"2026-11-29T14:00Z","name":"Fulham at Everton",
            "status":{"type":{"state":"post","description":"Full Time"}},"competitions":[
            {"id":"$id","date":"2026-11-29T14:00Z","status":{"type":{"state":"post","description":"Full Time"}},
            "competitors":[{"homeAway":"home","score":"2","team":{"id":"368","displayName":"Everton","logo":"https://a.espncdn.com/i/teamlogos/soccer/500/368.png"}},
            {"homeAway":"away","score":"2","team":{"id":"370","displayName":"Fulham"}}]}]$link}"""
    }
    private fun body(vararg events: String) = Buffer().writeUtf8("""{"leagues":[{"calendar":[]}],"events":[${events.joinToString(",")}]}""")
    @Test fun explicitCompetitionLinksSplitAggregateAndKeepLogos() {
        val r = EspnJson.aggregate(body(event("a","eng.1"), event("b","esp.1"), event("c",null)), "soccer", now)
        assertEquals(3,r.events)
        assertEquals(1,r.unmapped)
        assertEquals(setOf("soccer/eng.1","soccer/esp.1"),r.games.map { it.league }.toSet())
        assertEquals("2",r.games.first().home?.score)
        assertNotNull(r.games.first().home?.logoUrl)
    }
    @Test fun numericIdentityMustBeIndependentlyKnownAndAgreeWithLink() {
        val mapping = mapOf("700" to "soccer/eng.1")
        val r = EspnJson.aggregate(body(event("a",null),event("b","esp.1")), "soccer",now,mapping)
        assertEquals(listOf("a"),r.games.map { it.id })
        assertEquals(1,r.unmapped)
        assertNull(EspnJson.leagueIdentity(Buffer().writeUtf8("""{"leagues":[{"id":"700","slug":"esp.1"}]}"""),"soccer/eng.1"))
        assertEquals("700",EspnJson.leagueIdentity(Buffer().writeUtf8("""{"leagues":[{"id":"700","slug":"eng.1"}]}"""),"soccer/eng.1"))
    }
    @Test fun missingEventArrayIsFailureNotEmptyDay() {
        assertTrue(runCatching { EspnJson.aggregate(Buffer().writeUtf8("""{"error":"unavailable"}"""),"soccer",now) }.isFailure)
    }
}
