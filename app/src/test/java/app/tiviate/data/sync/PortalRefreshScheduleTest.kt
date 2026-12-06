package app.tiviate.data.sync

import org.junit.Assert.*
import org.junit.Test
import app.tiviate.data.sync.PortalRefreshSchedule.Mode

class PortalRefreshScheduleTest {
    @Test fun initialFullThenDailyProbeAndWeeklyFull() {
        val s = PortalRefreshSchedule()
        val now = 10 * PortalRefreshSchedule.DAY
        assertEquals(Mode.FULL, s.mode(1, now))
        s.started(1, now)
        s.succeeded(1, now, true)
        assertEquals(Mode.SKIP, s.mode(1, now + 1000))
        assertEquals(Mode.QUICK, s.mode(1, now + PortalRefreshSchedule.DAY))
        s.succeeded(1, now + PortalRefreshSchedule.DAY, false)
        assertEquals(now, s.state(1).full)
        assertEquals(Mode.FULL, s.mode(1, now + PortalRefreshSchedule.FULL_INTERVAL))
    }

    @Test fun summaryModeNeverRequiresFullBaselineOrWeeklyReconciliation() {
        val s = PortalRefreshSchedule()
        val now = 10 * PortalRefreshSchedule.DAY
        assertEquals(Mode.QUICK, s.mode(1, now, summaryOnly = true))
        s.started(1, now)
        assertEquals(Mode.SKIP, s.mode(1, now + 1000, summaryOnly = true))
        s.succeeded(1, now, full = false)
        assertEquals(0L, s.state(1).full)
        assertEquals(Mode.QUICK, s.mode(1, now + PortalRefreshSchedule.FULL_INTERVAL, summaryOnly = true))
        assertEquals(Mode.QUICK, s.mode(1, now + 1, manual = true, summaryOnly = true))
        assertEquals(Mode.FULL, s.mode(1, now + 1, forceFull = true, summaryOnly = true))
        assertEquals(Mode.FULL, s.mode(2, now))
    }

    @Test fun cooldownAndManualOverridesArePerSource() {
        val s = PortalRefreshSchedule()
        val now = 10 * PortalRefreshSchedule.DAY
        s.started(1, now)
        assertEquals(Mode.SKIP, s.mode(1, now + 1000))
        assertEquals(Mode.FULL, s.mode(2, now + 1000))
        assertEquals(Mode.FULL, s.mode(1, now + 1000, manual = true))
        s.succeeded(1, now + 1000, true)
        assertEquals(Mode.QUICK, s.mode(1, now + 2000, manual = true))
        assertEquals(Mode.FULL, s.mode(1, now + 2000, forceFull = true))
        s.clear(1)
        assertEquals(Mode.FULL, s.mode(1, now + 3000))
    }
}
