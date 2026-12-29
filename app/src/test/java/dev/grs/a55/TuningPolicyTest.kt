package dev.grs.a55

import org.junit.Assert.assertEquals
import org.junit.Test

class TuningPolicyTest {
    @Test fun idleReturnsCapturedBaseline() {
        assertEquals(450000L, TuningPolicy.targetFloor(450000, 1300000, 10.0))
    }

    @Test fun mediumLoadRaisesMinimumFloor() {
        assertEquals(705000L, TuningPolicy.targetFloor(450000, 1300000, 55.0))
    }

    @Test fun highLoadRaisesFloorMoreAggressively() {
        assertEquals(960000L, TuningPolicy.targetFloor(450000, 1300000, 90.0))
    }

    @Test fun missingLoadNeverRaisesFloor() {
        assertEquals(450000L, TuningPolicy.targetFloor(450000, 1300000, null))
    }

    @Test fun invalidRangeReturnsBaseline() {
        assertEquals(450000L, TuningPolicy.targetFloor(450000, 400000, 99.0))
    }

    @Test fun floorNeverExceedsMaximum() {
        assertEquals(1300000L, TuningPolicy.targetFloor(450000, 1300000, 100.0))
    }
}
