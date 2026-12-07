package app.tiviate.data

import app.tiviate.core.sports.Side
import org.junit.Assert.*
import org.junit.Test

class SportsReportTest {
    private fun team(id: String, name: String, logo: String? = "https://example.test/crest.png") =
        Side(id, name, name, emptyList(), null, false, logo)

    @Test fun diagnosticsUseTheSameMatcherAndDistinguishMissingData() {
        val league = "soccer/eng.1"
        val a = team("a", "Arsenal")
        val b = team("b", "Everton")
        val title = "Arsenal – Everton"
        assertEquals("NO_DIRECTORY", SportsArtwork.diagnosticMatcher(league, emptyList())(title).reason)
        assertEquals("NO_TEAM", SportsArtwork.diagnosticMatcher(league, listOf(a))(title).reason)
        assertEquals("AMBIGUOUS", SportsArtwork.diagnosticMatcher(league, listOf(a, a.copy(id = "other"), b))(title).reason)
        assertEquals("NO_LOGO", SportsArtwork.diagnosticMatcher(league, listOf(a.copy(logoUrl = null), b.copy(logoUrl = null)))(title).reason)
        assertEquals("NON_MATCH", SportsArtwork.diagnosticMatcher(league, listOf(a, b))("Premier League Review Show").reason)
        val matched = SportsArtwork.diagnosticMatcher(league, listOf(a, b))(title)
        assertEquals("MATCHED", matched.reason)
        assertEquals(SportsArtwork.guide(title, league, listOf(a, b)), matched.art)
    }

    @Test fun reportTitleRedactsLinksAndCommonSecrets() {
        val clean = SportsReport.clean("Match https://alice:secret@example.net/live/alice/secret token=abc123 user=alice mail@example.net")
        assertFalse(clean.contains("example.net"))
        assertFalse(clean.contains("abc123"))
        assertFalse(clean.contains("secret@example"))
        assertFalse(clean.contains("user=alice"))
        assertTrue(clean.contains("Match"))
    }
}
