package app.tiviate.ui

import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import org.junit.Assert.*
import org.junit.Test

class SportsDisplayNamesTest {
    private fun side(name: String, short: String = name) = Side("id", name, short, emptyList(), null, false)

    @Test fun languageChangesOnlyLabels() {
        val s = side("Manchester City", "Man City")
        assertEquals("Манчестер Сити", SportsDisplayNames.team("soccer/eng.1", s, language = "ru"))
        assertEquals("Manchester City", SportsDisplayNames.team("soccer/eng.1", s, language = "de"))
        assertEquals("id", s.id)
        assertEquals("Manchester City", s.name)
        assertEquals("Man City", s.short)
        assertEquals("Ak Bars", SportsDisplayNames.team("hockey/khl", side("Ак Барс"), language = "en"))
        assertEquals("Трактор", SportsDisplayNames.team("hockey/khl", side("Traktor"), language = "ru"))
        assertEquals("Tractor", SportsDisplayNames.team("soccer/afc.champions", side("Трактор"), language = "en"))
        assertEquals("MHK Dynamo Moscow", SportsDisplayNames.team("hockey/matchtv.mhl", side("МХК Динамо М"), language = "en"))
        assertEquals("МХК Динамо Санкт-Петербург", SportsDisplayNames.team("hockey/matchtv.mhl", side("MHK Dynamo St Petersburg"), language = "ru"))
    }

    @Test fun countriesAndFallbackAreScoped() {
        assertEquals("Германия", SportsDisplayNames.team("soccer/fifa.world", side("Deutschland"), language = "ru"))
        assertEquals("Germany", SportsDisplayNames.team("soccer/fifa.world", side("Германия"), language = "en"))
        assertEquals("Germany U21", SportsDisplayNames.team("soccer/fifa.world", side("Germany U21"), language = "ru"))
        assertEquals("Germany", SportsDisplayNames.team("hockey/nhl", side("Germany"), language = "ru"))
        assertEquals("Unknown club", SportsDisplayNames.team("soccer/eng.1", side("Unknown club"), language = "ru"))
        assertEquals("Динамо", SportsDisplayNames.team("hockey/khl", side("Динамо"), language = "en"))
    }

    @Test fun generatedNamesUseOnlyTheEspnFootballNamespace() {
        val braga = side("SC Braga").copy(id = "2994")
        assertEquals("Брага", SportsDisplayNames.team("soccer/por.1", braga, language = "ru"))
        assertEquals("Braga", SportsDisplayNames.team("soccer/por.1", braga, language = "de"))
        assertEquals("SC Braga", SportsDisplayNames.team("hockey/nhl", braga, language = "ru"))
        assertEquals("SC Braga", SportsDisplayNames.team("soccer/por.1", braga.copy(id = "matchtv:2994"), language = "ru"))
        assertEquals("SC Braga", SportsDisplayNames.team("soccer/matchtv.pol.1", braga, language = "ru"))
    }

    @Test fun competitionNamesAreKeyedByLeagueId() {
        val league = Leagues.byId("soccer/uefa.champions")!!
        assertEquals("Лига чемпионов УЕФА", SportsDisplayNames.league(league, "ru"))
        assertEquals("UEFA Champions League", SportsDisplayNames.league(league, "en"))
    }
}
