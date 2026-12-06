package app.tiviate.player

import app.tiviate.data.vportal.VPortalClient
import java.io.IOException

internal object VPortalRecovery {
    /** Never automatically retry a long Retry-After or a redirect/authentication refusal. */
    fun classify(error: Exception?): Pair<PlaybackIssue, Boolean> {
        if (error is VPortalClient.Failure) {
            val status = error.status
            val issue = when {
                status == 401 || status == 403 -> PlaybackIssue.ACCESS_DENIED
                status == 429 -> PlaybackIssue.ACCOUNT_BUSY
                status == 408 || status == null && error.retryable || status != null && status >= 500 -> PlaybackIssue.NO_CONNECTION
                else -> PlaybackIssue.CHANNEL_UNAVAILABLE
            }
            // The common reconnect schedule cannot honor a server Retry-After; do not retry early.
            return issue to (error.retryable && !error.stopScan && error.retryAfter == 0L)
        }
        if (error is app.tiviate.data.sync.SyncException) return PlaybackIssue.CHANNEL_UNAVAILABLE to false
        return if (error is IOException) PlaybackIssue.NO_CONNECTION to true
        else PlaybackIssue.CHANNEL_UNAVAILABLE to false
    }
}
