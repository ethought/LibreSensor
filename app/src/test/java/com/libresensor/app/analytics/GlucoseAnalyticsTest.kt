package com.libresensor.app.analytics

import com.libresensor.app.protocol.Reading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.TimeZone

class GlucoseAnalyticsTest {

    private fun reading(
        mgdl: Int,
        offsetMin: Int,
        quality: String = "ok"
    ): Reading = Reading(
        sensorSerial = "0000000000000000",
        recordId = offsetMin,
        measuredAt = 1_700_000_000_000L + offsetMin * 60_000L,
        mgdl = mgdl,
        trendRate = 0.0,
        trendArrow = 3,
        quality = quality,
        isHistory = false,
        wearMinutes = offsetMin + 60,
        sensorStartEpoch = 1_700_000_000_000L,
        raw = ""
    )

    @Test
    fun excludesWarmupAndErrorReadings() {
        val readings = listOf(
            reading(95, 1, quality = "warmup"),
            reading(0, 2, quality = "error"),
            reading(100, 3, quality = "test")
        )
        assertNull(GlucoseAnalytics.compute(readings, 86_400_000L))
    }

    @Test
    fun computesClinicalGmiAndEstimatedA1c() {
        // Mean = 126 mg/dL (7.0 mmol/L):
        // GMI = 3.31 + 0.02392 * 126 = 6.32392%
        // ADAG eA1c = (126 + 46.7) / 28.7 = 6.01742%
        val readings = listOf(
            reading(110, 0),
            reading(126, 15),
            reading(142, 30)
        )
        val summary = GlucoseAnalytics.compute(
            readings,
            windowMillis = 86_400_000L,
            timeZone = TimeZone.getTimeZone("UTC")
        )
        assertNotNull(summary)
        summary!!
        assertEquals(126.0, summary.meanMgdl, 0.01)
        assertEquals(6.32, summary.gmiPct, 0.02)
        assertEquals(6.02, summary.estimatedA1cPct, 0.02)
        assertEquals(100.0, summary.tir.inRangePct, 0.01)
        assertEquals(110, summary.minMgdl)
        assertEquals(142, summary.maxMgdl)
    }

    @Test
    fun computesFiveZoneTimeInRange() {
        val readings = listOf(
            reading(50, 0),   // very low
            reading(65, 15),  // low
            reading(100, 30), // in range
            reading(120, 45), // in range
            reading(200, 60), // high
            reading(270, 75)  // very high
        )
        val summary = GlucoseAnalytics.compute(readings, 86_400_000L)!!
        assertEquals(16.67, summary.tir.veryLowPct, 0.1)
        assertEquals(16.67, summary.tir.lowPct, 0.1)
        assertEquals(33.33, summary.tir.inRangePct, 0.1)
        assertEquals(16.67, summary.tir.highPct, 0.1)
        assertEquals(16.67, summary.tir.veryHighPct, 0.1)
    }

    @Test
    fun formatsMmolAndMgdlUnits() {
        assertEquals("7.0", GlucoseUnits.formatValue(126, GlucoseUnit.MMOL))
        assertEquals("126", GlucoseUnits.formatValue(126, GlucoseUnit.MGDL))
        assertEquals(GlucoseUnit.MMOL, GlucoseUnits.defaultForLocale("AU"))
        assertEquals(GlucoseUnit.MGDL, GlucoseUnits.defaultForLocale("US"))
    }
}
