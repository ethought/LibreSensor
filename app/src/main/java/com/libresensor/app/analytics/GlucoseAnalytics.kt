package com.libresensor.app.analytics

import com.libresensor.app.protocol.Reading
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.sqrt

data class TargetRange(
    val lowMgdl: Int = 70,
    val highMgdl: Int = 180,
    val veryLowMgdl: Int = 54,
    val veryHighMgdl: Int = 250
)

data class TimeInRange(
    val veryLowPct: Double,
    val lowPct: Double,
    val inRangePct: Double,
    val highPct: Double,
    val veryHighPct: Double,
    val count: Int
)

data class AgpHourBucket(
    val hour: Int,
    val p10: Double,
    val p25: Double,
    val p50: Double,
    val p75: Double,
    val p90: Double,
    val count: Int
)

data class GlucoseSummary(
    val readingCount: Int,
    val spanDays: Double,
    val meanMgdl: Double,
    val sdMgdl: Double,
    val cvPct: Double,
    val minMgdl: Int,
    val maxMgdl: Int,
    val gmiPct: Double,
    val gmiMmolMol: Double,
    val estimatedA1cPct: Double,
    val estimatedA1cMmolMol: Double,
    val tir: TimeInRange,
    val agpBuckets: List<AgpHourBucket>,
    val activeWearPct: Double
)

/**
 * Clinical CGM analytics engine.
 *
 * Implements:
 *  - GMI (Glucose Management Indicator, Bergenstal et al. 2018):
 *      GMI (%) = 3.31 + 0.02392 * mean_mgdl
 *  - Estimated HbA1c (ADAG, Nathan et al. 2008):
 *      eA1c (%) = (mean_mgdl + 46.7) / 28.7
 *  - IFCC conversion:
 *      mmol/mol = (A1c% - 2.15) * 10.929
 *  - International Consensus Time-in-Range (5 zones) & Glycemic Variability (%CV)
 *  - 24-hour Ambulatory Glucose Profile (10th/25th/50th/75th/90th percentiles)
 */
object GlucoseAnalytics {

    fun compute(
        readings: List<Reading>,
        windowMillis: Long,
        range: TargetRange = TargetRange(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): GlucoseSummary? {
        val valid = readings
            .filter { it.quality == "ok" && it.mgdl > 0 }
            .sortedBy { it.measuredAt }
        if (valid.isEmpty()) return null

        val count = valid.size
        val values = valid.map { it.mgdl.toDouble() }
        val mean = values.sum() / count
        val variance = values.sumOf { val d = it - mean; d * d } / count
        val sd = sqrt(variance)
        val cv = if (mean > 0.0) (sd / mean) * 100.0 else 0.0
        val minVal = valid.minOf { it.mgdl }
        val maxVal = valid.maxOf { it.mgdl }

        val gmiPct = 3.31 + 0.02392 * mean
        val gmiMmolMol = (gmiPct - 2.15) * 10.929
        val eA1cPct = (mean + 46.7) / 28.7
        val eA1cMmolMol = (eA1cPct - 2.15) * 10.929

        var veryLow = 0
        var low = 0
        var inRange = 0
        var high = 0
        var veryHigh = 0

        for (r in valid) {
            when {
                r.mgdl < range.veryLowMgdl -> veryLow++
                r.mgdl < range.lowMgdl -> low++
                r.mgdl <= range.highMgdl -> inRange++
                r.mgdl <= range.veryHighMgdl -> high++
                else -> veryHigh++
            }
        }

        val dCount = count.toDouble()
        val tir = TimeInRange(
            veryLowPct = veryLow * 100.0 / dCount,
            lowPct = low * 100.0 / dCount,
            inRangePct = inRange * 100.0 / dCount,
            highPct = high * 100.0 / dCount,
            veryHighPct = veryHigh * 100.0 / dCount,
            count = count
        )

        val spanMs = (valid.last().measuredAt - valid.first().measuredAt).coerceAtLeast(0L)
        val spanDays = spanMs / 86_400_000.0

        // Estimate active sensor coverage based on distinct 15-minute buckets.
        val distinct15MinBuckets = valid.map { it.measuredAt / 900_000L }.toSet().size
        val effectiveWindowMs = minOf(windowMillis, maxOf(spanMs, 900_000L))
        val expectedBuckets = (effectiveWindowMs / 900_000.0).coerceAtLeast(1.0)
        val activeWearPct = ((distinct15MinBuckets / expectedBuckets) * 100.0).coerceIn(0.0, 100.0)

        val byHour = Array(24) { ArrayList<Double>() }
        val cal = Calendar.getInstance(timeZone)
        for (r in valid) {
            cal.timeInMillis = r.measuredAt
            val hour = cal.get(Calendar.HOUR_OF_DAY).coerceIn(0, 23)
            byHour[hour].add(r.mgdl.toDouble())
        }

        val agpBuckets = (0 until 24).mapNotNull { hour ->
            val list = byHour[hour]
            if (list.isEmpty()) return@mapNotNull null
            list.sort()
            AgpHourBucket(
                hour = hour,
                p10 = percentile(list, 0.10),
                p25 = percentile(list, 0.25),
                p50 = percentile(list, 0.50),
                p75 = percentile(list, 0.75),
                p90 = percentile(list, 0.90),
                count = list.size
            )
        }

        return GlucoseSummary(
            readingCount = count,
            spanDays = spanDays,
            meanMgdl = mean,
            sdMgdl = sd,
            cvPct = cv,
            minMgdl = minVal,
            maxMgdl = maxVal,
            gmiPct = gmiPct,
            gmiMmolMol = gmiMmolMol,
            estimatedA1cPct = eA1cPct,
            estimatedA1cMmolMol = eA1cMmolMol,
            tir = tir,
            agpBuckets = agpBuckets,
            activeWearPct = activeWearPct
        )
    }

    internal fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val index = p.coerceIn(0.0, 1.0) * (sorted.size - 1)
        val lower = index.toInt()
        val upper = (lower + 1).coerceAtMost(sorted.size - 1)
        val weight = index - lower
        return sorted[lower] * (1.0 - weight) + sorted[upper] * weight
    }
}
