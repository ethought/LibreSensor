package com.libresensor.app.analytics

import java.util.Locale
import kotlin.math.roundToInt

enum class GlucoseUnit {
    MMOL,
    MGDL
}

object GlucoseUnits {

    const val MGDL_PER_MMOL = 18.0182

    fun defaultForLocale(country: String = Locale.getDefault().country): GlucoseUnit {
        return if (country.equals("US", ignoreCase = true)) {
            GlucoseUnit.MGDL
        } else {
            GlucoseUnit.MMOL
        }
    }

    fun mgdlToMmol(mgdl: Double): Double = mgdl / MGDL_PER_MMOL

    fun mmolToMgdl(mmol: Double): Int = (mmol * MGDL_PER_MMOL).roundToInt()

    fun formatValue(mgdl: Int, unit: GlucoseUnit): String = formatValue(mgdl.toDouble(), unit)

    fun formatValue(mgdl: Double, unit: GlucoseUnit): String = when (unit) {
        GlucoseUnit.MMOL -> String.format(Locale.US, "%.1f", mgdlToMmol(mgdl))
        GlucoseUnit.MGDL -> String.format(Locale.US, "%.0f", mgdl)
    }

    fun formatRate(mgdlPerMin: Double, unit: GlucoseUnit): String = when (unit) {
        GlucoseUnit.MMOL -> {
            val mmolRate = mgdlToMmol(mgdlPerMin)
            String.format(Locale.US, "%+.2f mmol/L/min", mmolRate)
        }
        GlucoseUnit.MGDL -> String.format(Locale.US, "%+.1f mg/dL/min", mgdlPerMin)
    }

    fun unitLabel(unit: GlucoseUnit): String = when (unit) {
        GlucoseUnit.MMOL -> "mmol/L"
        GlucoseUnit.MGDL -> "mg/dL"
    }

    fun trendArrowSymbol(arrow: Int): String = when (arrow) {
        5 -> "↑"
        4 -> "↗"
        3 -> "→"
        2 -> "↘"
        1 -> "↓"
        else -> "→"
    }

    fun trendDescription(arrow: Int): String = when (arrow) {
        5 -> "Rising rapidly"
        4 -> "Rising"
        3 -> "Steady"
        2 -> "Falling"
        1 -> "Falling rapidly"
        else -> "Steady"
    }
}
