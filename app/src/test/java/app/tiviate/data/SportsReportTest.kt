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
        val conflict = SportsArtwork.diagnosticMatcher(league, listOf(a, a.copy(id = "other"), b))
        val ambiguous = conflict(title)
        assertEquals("AMBIGUOUS", ambiguous.reason)
        assertEquals(setOf("Arsenal [a]", "Arsenal [other]"), ambiguous.conflicts.toSet())
        assertTrue(conflict("Unknown – Everton").conflicts.isEmpty())
        val missing = SportsArtwork.diagnosticMatcher(league, listOf(a.copy(logoUrl = null), b.copy(logoUrl = null)))(title)
        assertEquals("NO_LOGO", missing.reason)
        assertEquals(setOf("Arsenal [a]", "Everton [b]"), missing.missingCrests.toSet())
        val partial = SportsArtwork.diagnosticMatcher(league, listOf(a, b.copy(logoUrl = null)))(title)
        assertEquals("MATCHED", partial.reason)
        assertEquals(listOf("Everton [b]"), partial.missingCrests)
        assertTrue(conflict("Unknown – Everton").missingCrests.isEmpty())
        assertEquals("NON_MATCH", SportsArtwork.diagnosticMatcher(league, listOf(a, b))("Premier League Review Show").reason)
        val matched = SportsArtwork.diagnosticMatcher(league, listOf(a, b))(title)
        assertEquals("MATCHED", matched.reason)
        assertEquals(SportsArtwork.guide(title, league, listOf(a, b)), matched.art)
    }

    @Test fun localRelayAllowsOnlyPrivateLiteralHttpAddresses() {
        for (host in listOf("192.168.0.118", "10.0.0.2", "172.16.0.2", "172.31.0.2")) {
            assertNotNull(host, SportsReportDelivery.relayUrl("http://"+host+":8765/sports-report"))
        }
        for (host in listOf("8.8.8.8", "192.169.0.1", "172.15.0.1", "172.32.0.1",
            "127.0.0.1", "localhost", "private.example", "[::1]", "169.254.0.1")) {
            assertNull(host, SportsReportDelivery.relayUrl("http://"+host+":8765/sports-report"))
        }
        assertNotNull(SportsReportDelivery.relayUrl("https://mail.example/sports-report"))
        assertNull(SportsReportDelivery.relayUrl("http://user:pass@192.168.0.118:8765/sports-report"))
        assertNull(SportsReportDelivery.relayUrl("http://192.168.0.118:8765/sports-report?x=1"))
    }

    @Test fun permanentRelayUsesApiKeyAndUtf8Text() {
        val key = "test-key-not-a-secret"
        val text = "Tiviate sports matching diagnostics v1\nХоккей"
        val request = SportsReportDelivery.relayRequest(SportsReportDelivery.DEFAULT_RELAY, key, text)
        assertEquals("POST", request.method)
        assertEquals("/report", request.url.encodedPath)
        assertEquals(key, request.header("X-API-Key"))
        assertNull(request.header("Authorization"))
        val buffer = okio.Buffer()
        request.body!!.writeTo(buffer)
        assertEquals(text, buffer.readUtf8())
        assertEquals("text/plain; charset=utf-8", request.body!!.contentType().toString())
        val old = SportsReportDelivery.relayRequest("http://192.168.0.118:8765/sports-report", "a".repeat(64), text)
        assertEquals("Bearer " + "a".repeat(64), old.header("Authorization"))
        assertNull(old.header("X-API-Key"))
    }

    @Test fun permanentRelayChecksByteLimitBeforeSending() {
        val endpoint = SportsReportDelivery.DEFAULT_RELAY
        val body = "я".repeat(512 * 1024)
        assertEquals(1024L * 1024L, SportsReportDelivery.relayRequest(endpoint, "key", body).body!!.contentLength())
        try {
            SportsReportDelivery.relayRequest(endpoint, "key", body + "a")
            fail("Expected size limit")
        } catch (e: SportsReportDelivery.DeliveryFailure) {
            assertEquals(413, e.statusCode)
        }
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
