package com.libresensor.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.libresensor.app.analytics.AgpHourBucket
import com.libresensor.app.analytics.GlucoseUnit
import com.libresensor.app.analytics.GlucoseUnits
import com.libresensor.app.analytics.TargetRange
import kotlin.math.ceil
import kotlin.math.max

/**
 * 24-hour Ambulatory Glucose Profile (AGP) modal-day chart displaying
 * 10th-90th percentile outer band, 25th-75th IQR ribbon, and 50th median line.
 */
class AgpChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var buckets: List<AgpHourBucket> = emptyList()
    private var unit: GlucoseUnit = GlucoseUnits.defaultForLocale()
    private var range: TargetRange = TargetRange()

    private val density = resources.displayMetrics.density
    private val padLeft = 44f * density
    private val padRight = 14f * density
    private val padTop = 14f * density
    private val padBottom = 26f * density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1A94A3B8")
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
    }

    private val targetBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1410B981")
        style = Paint.Style.FILL
    }

    private val targetLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5510B981")
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 5f * density), 0f)
    }

    private val outerBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2438BDF8")
        style = Paint.Style.FILL
    }

    private val iqrBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4D0EA5A4")
        style = Paint.Style.FILL
    }

    private val medianPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2DD4BF")
        strokeWidth = 2.6f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2DD4BF")
        style = Paint.Style.FILL
    }

    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 10.5f * density
        textAlign = Paint.Align.RIGHT
    }

    private val xAxisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 10.5f * density
        textAlign = Paint.Align.CENTER
    }

    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 12.5f * density
        textAlign = Paint.Align.CENTER
    }

    fun setData(buckets: List<AgpHourBucket>, unit: GlucoseUnit, range: TargetRange) {
        this.buckets = buckets.sortedBy { it.hour }
        this.unit = unit
        this.range = range
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= padLeft + padRight || h <= padTop + padBottom) return

        val plotLeft = padLeft
        val plotRight = w - padRight
        val plotTop = padTop
        val plotBottom = h - padBottom
        val plotW = plotRight - plotLeft
        val plotH = plotBottom - plotTop

        val minMgdl = 40f
        val maxData = buckets.maxOfOrNull { it.p90 }?.toFloat() ?: 180f
        val rawMax = max(range.highMgdl + 40f, maxData + 20f)
        val maxMgdl = if (unit == GlucoseUnit.MMOL) {
            (ceil(GlucoseUnits.mgdlToMmol(rawMax.toDouble()) / 2.0) * 2.0 * GlucoseUnits.MGDL_PER_MMOL).toFloat()
                .coerceAtLeast((12.0 * GlucoseUnits.MGDL_PER_MMOL).toFloat())
        } else {
            (ceil(rawMax / 50.0) * 50.0).toFloat().coerceAtLeast(220f)
        }

        fun yFor(mgdl: Double): Float {
            val clamped = mgdl.toFloat().coerceIn(minMgdl, maxMgdl)
            val ratio = (clamped - minMgdl) / (maxMgdl - minMgdl)
            return plotBottom - ratio * plotH
        }

        fun xForHour(hour: Int): Float {
            val ratio = (hour + 0.5f) / 24f
            return plotLeft + ratio * plotW
        }

        // Target band
        val yHigh = yFor(range.highMgdl.toDouble())
        val yLow = yFor(range.lowMgdl.toDouble())
        canvas.drawRect(plotLeft, yHigh, plotRight, yLow, targetBandPaint)
        canvas.drawLine(plotLeft, yHigh, plotRight, yHigh, targetLinePaint)
        canvas.drawLine(plotLeft, yLow, plotRight, yLow, targetLinePaint)

        // Y ticks
        val yTicks = if (unit == GlucoseUnit.MMOL) {
            listOf(4.0, 8.0, 12.0, 16.0).map { it * GlucoseUnits.MGDL_PER_MMOL }.filter { it <= maxMgdl + 1 }
        } else {
            listOf(70.0, 140.0, 210.0, 280.0).filter { it <= maxMgdl + 1 }
        }
        val fm = axisTextPaint.fontMetrics
        val centerOff = -(fm.ascent + fm.descent) / 2f
        for (mg in yTicks) {
            val y = yFor(mg)
            canvas.drawLine(plotLeft, y, plotRight, y, gridPaint)
            canvas.drawText(GlucoseUnits.formatValue(mg, unit), plotLeft - 8f * density, y + centerOff, axisTextPaint)
        }

        // X ticks (00, 06, 12, 18, 24)
        val hours = listOf(0 to "00:00", 6 to "06:00", 12 to "12:00", 18 to "18:00", 24 to "24:00")
        for ((hr, label) in hours) {
            val x = plotLeft + (hr / 24f) * plotW
            if (hr in 6..18) {
                canvas.drawLine(x, plotTop, x, plotBottom, gridPaint)
            }
            canvas.drawText(label, x, plotBottom + 16f * density, xAxisTextPaint)
        }

        if (buckets.isEmpty()) {
            canvas.drawText(
                "AGP builds automatically as readings accumulate",
                plotLeft + plotW / 2f,
                plotTop + plotH / 2f,
                emptyPaint
            )
            return
        }

        if (buckets.size == 1) {
            val b = buckets[0]
            val x = xForHour(b.hour)
            canvas.drawCircle(x, yFor(b.p50), 4.5f * density, dotPaint)
            return
        }

        // Draw 10th-90th band & 25th-75th band & 50th median line
        drawBand(canvas, buckets, ::xForHour, ::yFor, { it.p90 }, { it.p10 }, outerBandPaint)
        drawBand(canvas, buckets, ::xForHour, ::yFor, { it.p75 }, { it.p25 }, iqrBandPaint)

        val medianPath = Path()
        buckets.forEachIndexed { idx, b ->
            val x = xForHour(b.hour)
            val y = yFor(b.p50)
            if (idx == 0) medianPath.moveTo(x, y) else medianPath.lineTo(x, y)
        }
        canvas.drawPath(medianPath, medianPaint)
    }

    private fun drawBand(
        canvas: Canvas,
        list: List<AgpHourBucket>,
        xOf: (Int) -> Float,
        yOf: (Double) -> Float,
        topOf: (AgpHourBucket) -> Double,
        bottomOf: (AgpHourBucket) -> Double,
        paint: Paint
    ) {
        val path = Path()
        list.forEachIndexed { i, b ->
            val x = xOf(b.hour)
            val y = yOf(topOf(b))
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        for (i in list.lastIndex downTo 0) {
            val b = list[i]
            path.lineTo(xOf(b.hour), yOf(bottomOf(b)))
        }
        path.close()
        canvas.drawPath(path, paint)
    }
}
