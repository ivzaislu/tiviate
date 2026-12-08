package app.tiviate.data

import app.tiviate.core.sports.Side
import org.junit.Assert.*
import org.junit.Test

class SportsMetadataAliasesTest {
    private fun team(id: String, name: String) =
        Side(id, name, name, emptyList(), null, false, "https://example.test/$id.png")

    @Test fun nationalAliasesAreScopedAndKeepCategories() {
        val world = "soccer/fifa.world"
        assertTrue(SportsMetadataAliases.teamNames(world, "Germany").contains("Deutschland"))
        assertTrue(SportsMetadataAliases.teamNames(world, "Germany").contains("Німеччина"))
        assertTrue(SportsMetadataAliases.teamNames("soccer/fifa.wworldq.uefa", "Germany").contains("Niemcy"))
        assertTrue(SportsMetadataAliases.teamNames("hockey/nhl", "Germany").isEmpty())
        assertTrue(SportsMetadataAliases.teamNames("soccer/ger.1", "Germany").isEmpty())
        assertTrue(SportsMetadataAliases.teamNames(world, "Germany U21").isEmpty())
        assertFalse(SportsMetadataAliases.teamNames(world, "DR Congo").contains("Congo"))
        assertFalse(SportsMetadataAliases.teamNames(world, "Guinea").contains("Equatorial Guinea"))
    }

    @Test fun clubAliasesAreScopedAndDoNotGuessAmbiguousNames() {
        assertTrue(SportsMetadataAliases.teamNames("soccer/uefa.champions", "Manchester United").contains("MUFC"))
        assertTrue(SportsMetadataAliases.teamNames("hockey/nhl", "Manchester United").isEmpty())
        assertTrue(SportsMetadataAliases.teamNames("soccer/afc.champions", "Al Hilal").isEmpty())
        assertTrue(SportsMetadataAliases.teamNames("soccer/ksa.1", "Al Hilal").contains("الهلال"))
        assertTrue(SportsMetadataAliases.teamNames("soccer/uefa.champions", "Real").isEmpty())
    }

    @Test fun multilingualLeagueAndExactArtworkMatch() {
        assertEquals("soccer/uefa.champions", SportsArtwork.league("Ligue des champions UEFA", null))
        assertEquals("soccer/caf.champions", SportsArtwork.league("Ligue des champions CAF", null))
        assertEquals("soccer/eng.league_cup", SportsArtwork.league("EFL Cup", null))
        assertNull(SportsArtwork.league("Primera Division", null))
        val match = SportsArtwork.guide("Deutschland – España", "soccer/fifa.world",
            listOf(team("de", "Germany"), team("es", "Spain")))
        assertEquals("de", match?.first?.id)
        assertEquals("es", match?.second?.id)
        assertNull(match?.first?.score)
        assertNull(match?.previousGameId)
        assertNull(SportsArtwork.guide("Deutschland U21 – España", "soccer/fifa.world",
            listOf(team("de", "Germany"), team("es", "Spain"))))
        val caf = SportsArtwork.guide("الزمالك – Wydad Casablanca", "soccer/caf.champions",
            listOf(team("z", "Zamalek SC"), team("w", "Wydad Athletic Club")))
        assertEquals("z", caf?.first?.id)
        assertEquals("w", caf?.second?.id)
    }
}
