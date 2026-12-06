package app.tiviate.player

import app.tiviate.data.vportal.VPortalClient
import org.junit.Assert.*
import org.junit.Test

class VPortalRecoveryTest {
    @Test fun resolverFailuresSpendCommonRetryBudget() {
        val delays = mutableListOf<Long>()
        var gaveUp = false
        val recovery = Reconnector(StallWatchdog(), { ms, _ -> delays += ms }, { _, _ -> gaveUp = true })
        val failure = VPortalClient.Failure(true, message = "network")
        val (issue, retry) = VPortalRecovery.classify(failure)
        assertTrue(retry)
        assertEquals(PlaybackIssue.NO_CONNECTION, issue)
        repeat(6) { recovery.onStarted(); recovery.onIssue(issue, "resolution failed") }
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L), delays)
        assertTrue(gaveUp)
    }

    @Test fun accessRefusalAndRetryAfterDoNotTriggerAutomaticRequests() {
        assertEquals(PlaybackIssue.ACCESS_DENIED to false, VPortalRecovery.classify(VPortalClient.Failure(false, message = "denied", status = 403)))
        assertEquals(PlaybackIssue.ACCOUNT_BUSY to false, VPortalRecovery.classify(VPortalClient.Failure(true, 15000L, "busy", status = 429)))
    }
}
