package dev.grs.a55

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelemetryMathTest {
    @Test fun parsesCpuListRanges() {
        assertEquals(setOf(0, 1, 2, 4, 5), TelemetryMath.parseCpuList("0-2,4-5"))
    }

    @Test fun ignoresMalformedCpuListEntries() {
        assertEquals(setOf(0, 2), TelemetryMath.parseCpuList("0,bad,2"))
    }

    @Test fun computesBusyPercentFromCounterDelta() {
        assertEquals(75.0, TelemetryMath.deltaPercent(200, 50, 100, 25)!!, 0.001)
    }

    @Test fun firstSampleHasNoDelta() {
        assertNull(TelemetryMath.deltaPercent(100, 20, null, null))
    }

    @Test fun rejectsCounterReset() {
        assertNull(TelemetryMath.deltaPercent(10, 4, 100, 40))
    }

    @Test fun parsesFractionalGpuLoad() {
        assertEquals(50.0, TelemetryMath.parseLoad("0.5")!!, 0.001)
    }

    @Test fun parsesBusyOverTotalGpuLoad() {
        assertEquals(40.0, TelemetryMath.parseLoad("40 100")!!, 0.001)
    }

    @Test fun clampsSinglePercentageGpuLoad() {
        assertEquals(100.0, TelemetryMath.parseLoad("145")!!, 0.001)
    }
}
