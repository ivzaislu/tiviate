package app.tiviate.data.sync

import org.junit.Assert.*
import org.junit.Test

class CatalogueBatchPolicyTest {
    @Test fun firstPageIsImmediateButEmptyPagesNeverWrite() {
        assertTrue(CatalogueBatchPolicy.shouldFlush(0, 14, 0))
        assertFalse(CatalogueBatchPolicy.shouldFlush(0, 0, 10_000_000_000L))
    }

    @Test fun smallPagesDoNotInvalidateRoomEverySecond() {
        for (seconds in 1L..4L) {
            assertFalse(CatalogueBatchPolicy.shouldFlush(14, 56, seconds * 1_000_000_000L))
        }
        assertTrue(CatalogueBatchPolicy.shouldFlush(14, 56, 5_000_000_000L))
    }

    @Test fun fastPortalsStillHaveBoundedBuffers() {
        assertFalse(CatalogueBatchPolicy.shouldFlush(14, 499, 0))
        assertTrue(CatalogueBatchPolicy.shouldFlush(14, 500, 0))
    }
}
